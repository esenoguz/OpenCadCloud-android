// Standalone ARM64 reader test. Link lazy_records.cpp with section GC.
#include "reader/source_archive_view.h"
#include <cassert>
#include <cstring>
#include <cstdlib>

bool cg_lazy_unknown_slice(Dwg_Object*,Bit_Chain&,std::vector<unsigned char>&);
extern "C" void cg_archive_reset() {}
extern "C" size_t bit_position(Bit_Chain* dat) { return dat->byte * 8 + dat->bit; }
bool cg_archive_read(Bit_Chain&,std::vector<unsigned char>&) { return true; }
extern "C" BITCODE_TF bit_read_bits(Bit_Chain* dat, size_t bits) {
  assert(bits == 8);
  auto* p = static_cast<BITCODE_TF>(malloc(1));
  *p = dat->chain[dat->byte];
  return p;
}

int main() {
  unsigned char data[] = {10,20,30,40,50};
  Bit_Chain chain{};
  chain.chain = data;
  chain.size = sizeof(data);
  cg_lazy_register_stream(data,sizeof(data));
  Dwg_Object obj{};
  obj.fixedtype = DWG_TYPE_UNKNOWN_OBJ;
  obj.num_unknown_bits = 8;
  const unsigned ids[] = {0,63,64,4000000,65};
  for (unsigned i=0;i<5;i++) {
    obj.index = ids[i];
    chain.byte = i;
    assert(cg_lazy_defer_unknown(&chain,&obj,8));
    assert(!cg_lazy_defer_unknown(&chain,&obj,8));
  }
  std::vector<unsigned char> scratch;
  Bit_Chain view{};
  for (unsigned id : {1u,66u,32000u,4000001u,8000000u}) {
    obj.index = id;
    assert(!cg_lazy_unknown_slice(&obj,view,scratch));
  }
  for (int i=4;i>=0;i--) {
    obj.index = ids[i];
    assert(cg_lazy_unknown_slice(&obj,view,scratch) && view.byte == unsigned(i));
    assert(!cg_lazy_materialize_unknown(&obj));
    assert(obj.unknown_bits && *obj.unknown_bits == data[i]);
    free(obj.unknown_bits);
    obj.unknown_bits = nullptr;
    assert(!cg_lazy_unknown_slice(&obj,view,scratch));
  }
  cg_lazy_reset();
  assert(!cg_lazy_unknown_count() && !cg_lazy_unknown_slice(&obj,view,scratch));
}
