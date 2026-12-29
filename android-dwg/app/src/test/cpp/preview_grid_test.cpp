#include "vulkan/preview_grid.h"
#include <cassert>
#include <vector>
struct Source { float x,y; uint32_t ink; };
struct Target { int16_t x,y; uint32_t ink; };
int main(){
  std::vector<Source> v;
  for(int i=-32768;i<=32767;++i) v.push_back({i/4096.f,(-1-i)/4096.f,uint32_t(i)*74231u});
  std::vector<Target> t(v.size());
  for(int k=0;k<4;++k){
    const auto n=v.size()-k;
    assert(preview_grid::exact(v.data(),n*12));
    preview_grid::pack(t.data(),v.data(),n*12);
    for(size_t j=0;j<n;++j) {
      assert(t[j].x/4096.f==v[j].x && t[j].y/4096.f==v[j].y && t[j].ink==v[j].ink);
    }
  }
  for(float bad:{8.f,-8.5f,.1f,INFINITY,NAN}){
    for(unsigned j=0;j<7;++j) {
      auto original=v[j];
      v[j].y=bad;
      assert(!preview_grid::exact(v.data(),7*12));
      v[j]=original;
    }
  }
  assert(!preview_grid::exact(v.data(),13));
  assert(!preview_grid::exact(nullptr,12));
}
