#include "reader/arena_length.h"
#include "reader/dwg_arena.h"
#include <cassert>
#include <initializer_list>
#include <unistd.h>

extern "C" void cg_lazy_reset() {}

static_assert(occ::arenaLength(1048592, 4096) == 1052672);
static_assert(occ::arenaLength(1048592, 16384) == 1064960);
static_assert(occ::arenaLength(16384, 16384) == 16384);
static_assert(!occ::arenaLength(SIZE_MAX, 16384));
static_assert(!occ::arenaLength(100, 0));

int main() {
    for (int ram : {0, 1}) {
        assert(cg_arena_begin("./arena"));
        cg_arena_ram_first(ram);
        assert(!cg_calloc(SIZE_MAX, 2));
        assert(!cg_malloc(SIZE_MAX - 128));
        for (size_t n : {1048576, 1048583, 257}) {
            auto* p = static_cast<unsigned char*>(cg_calloc(n, 1));
            assert(p && cg_arena_owns(p));
            assert(cg_arena_bytes() % sysconf(_SC_PAGESIZE) == 0);
            for (size_t i = 0; i < n; ++i) assert(!p[i]);
            memset(p, 255, n);
            if (n == 257) {
                cg_free(p);
                p = static_cast<unsigned char*>(cg_calloc(1, 64));
                assert(p);
                for (size_t i = 0; i < 64; ++i) assert(!p[i]);
            }
        }
        cg_arena_end();
    }
}
