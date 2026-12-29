#include "scene/fill_spool.h"
#include <cassert>
#include <random>

int main() {
  std::mt19937_64 random(42);
  for (size_t count : {0,1,4095,4096,4097,12289}) {
    FillSpool spool;
    spool.open("occ-fill");
    std::vector<FilledTriangle> source;
    FilledTriangle face{{-0.,1.,1.,2.,3.,0.},42,true,UINT64_MAX};
    for(size_t i=0;i<count;++i) {
      if(i%3==0) std::swap_ranges(face.p,face.p+2,face.p+4);
      if(i%11==0) face.ink=random();
      face.text=i%2;
      if(i%5==0 && i) face.order=random();
      else if(i) ++face.order;
      if(i%7==1) for(auto& coordinate:face.p) {
        const uint64_t bits=random();
        std::memcpy(&coordinate,&bits,8);
      }
      if(i%7==2) {
        face.p[0]=-0.; face.p[2]=0.;
        face.p[4]=double(i)/7; face.p[5]=face.p[4]+0.0000001;
      }
      source.push_back(face);
      spool.push_back(face);
    }
    assert(spool.size()==count);
    assert(!count || spool.bytes() < count*64+4*((count+4095)/4096));
    size_t pos=0;
    spool.consume([&](const FilledTriangle& result){
      const auto& expected=source.at(pos++);
      assert(!std::memcmp(result.p,expected.p,48));
      assert(result.ink==expected.ink && result.text==expected.text && result.order==expected.order);
    });
    assert(pos==count);
  }
  bool failed=false;
  try {
    FillSpool spool;
    spool.open("occ-test/not-a-directory");
  } catch (const std::runtime_error&) {failed=true;}
  assert(failed);
}
