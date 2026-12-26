// Test the real batch traversal with controllable reference ownership. Native shape validation
// and live DWG readback are exercised independently on the device.
#include <cassert>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <vector>

struct Reference { uint64_t absolute_ref; };
using BITCODE_H = Reference *;
enum { DWG_TYPE_BLOCK_HEADER = 1 };
struct Dwg_Object { int fixedtype; struct { uint64_t value; } handle; };
struct Dwg_Data { unsigned num_object_refs; BITCODE_H *object_ref; };
struct Dwg_Object_BLOCK_CONTROL { unsigned num_entries; BITCODE_H *entries; };
struct DisplayCandidate { uint64_t base; BITCODE_H allowed[32]; unsigned count; int used; };
static Dwg_Object *dwg_ref_object(Dwg_Data *, BITCODE_H ref) {
    static Dwg_Object header{DWG_TYPE_BLOCK_HEADER, {0}};
    header.handle.value = ref->absolute_ref;
    return &header;
}
static bool historical_dimension(Dwg_Data *, Dwg_Object *) { return true; }
static unsigned private_display(Dwg_Data *, Dwg_Object *, BITCODE_H entry, BITCODE_H, BITCODE_H *allowed) {
    allowed[1] = entry;
    return 2;
}
static int compare_displays(const void *a, const void *b) {
    auto x = static_cast<const DisplayCandidate *>(a)->base;
    auto y = static_cast<const DisplayCandidate *>(b)->base;
    return (x > y) - (x < y);
}
static DisplayCandidate *display_for(DisplayCandidate *items, unsigned n, uint64_t id) {
    DisplayCandidate key{};
    key.base = id;
    return static_cast<DisplayCandidate *>(bsearch(&key, items, n, sizeof(key), compare_displays));
}
static void protect_display(DisplayCandidate *items, unsigned n, uint64_t id, BITCODE_H) {
    if (auto *record = display_for(items, n, id)) record->used = 1;
}
static void protect_data_links(Dwg_Data *, DisplayCandidate *, unsigned) {}
#include "../../../../OpenCadCloud-Writer/native/dimension_batches.h"

int main() {
    for (unsigned live : {1023u, 1024u, 1025u}) {
        for (bool reverse : {false, true}) {
            std::vector<Reference> objects(live + 2);
            std::vector<BITCODE_H> entries(live + 2), references(live);
            for (unsigned i = 0; i < objects.size(); ++i) {
                objects[i].absolute_ref = (i + 1) * 8;
                entries[reverse ? objects.size() - 1 - i : i] = &objects[i];
                if (i < live) references[i] = &objects[i];
            }
            Dwg_Data data{live, references.data()};
            Dwg_Object_BLOCK_CONTROL table{live + 2, entries.data()};
            uint64_t removed[MAX_DISPLAY_CLEANUP];
            assert(cleanup_displays(&data, &table, removed) == 2);
            assert(table.num_entries == live);
            assert(removed[0] == objects[live + reverse].absolute_ref);
            assert(removed[1] == objects[live + !reverse].absolute_ref);
            for (unsigned i = 0; i < live; ++i)
                assert(entries[i] == references[reverse ? live - 1 - i : i]);
            assert(cleanup_displays(&data, &table, removed) == 0);
        }
    }
}
