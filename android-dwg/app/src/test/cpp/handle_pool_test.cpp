#include "reader/dwg_arena.h"
#include "reader/lazy_records.h"
#include <cassert>
#include <cstdint>
#include <vector>

// The allocator is linked alone in this test.
extern "C" void cg_lazy_reset() {}

int main() {
  using Ref = Dwg_Object_Ref;
  for (int pass = 0; pass < 2; ++pass) {
    cg_arena_limit(64u << 20);
    cg_arena_ram_first(pass);
    assert(cg_arena_begin("pool"));
    std::vector<Ref*> refs;
    for (unsigned i = 0; i < 1800000; ++i) {
      auto *ref = static_cast<Ref*>(cg_new_handle(sizeof(Ref)));
      assert(ref && uintptr_t(ref) % alignof(Ref) == 0 && cg_arena_owns(ref));
      assert(!ref->absolute_ref && !ref->obj && !ref->handleref.code);
      ref->absolute_ref = i + 1;
      refs.push_back(ref);
    }
    cg_arena_cool();
    for (size_t i = 0; i < refs.size(); ++i) {
      assert(refs[i]->absolute_ref == i + 1);
      if (i % 13 == 0) cg_free(refs[i]);
      else if (i % 23 == 1) {
        auto *copy = static_cast<Ref*>(cg_realloc(refs[i], sizeof(Ref)*2));
        assert(copy && copy->absolute_ref == i + 1);
        cg_free(copy);
      }
    }
    for (int i = 0; i < 100000; ++i) {
      auto *ref = static_cast<Ref*>(cg_new_handle(sizeof(Ref)));
      assert(ref && !ref->absolute_ref && !ref->obj);
      ref->absolute_ref = i + 100;
    }
    cg_arena_end();
    assert(!cg_arena_bytes());
  }
}
