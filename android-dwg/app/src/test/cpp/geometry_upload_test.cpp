#include "retained/geometry_upload.h"
#include <cassert>
#include <vector>
int main() {
  std::vector<char> src((19<<20)+17), dest(src.size()+2, 42);
  for (size_t i=0;i<src.size();++i) src[i] = char((i*31)^(i>>19));
  GeometryUpload upload;
  size_t prefix = 65535;
  upload.add(dest.data()+1, src.data(), prefix);
  upload.add(dest.data()+1+prefix, src.data()+prefix, src.size()-prefix);
  bool active = upload.start();
  upload.finish();
  assert(!memcmp(dest.data()+1,src.data(),src.size()));
  assert(dest.front()==42 && dest.back()==42);
  assert(active);
  // Exercise both workers with a non-aligned final chunk and guard words.
  const size_t vertices = 6 * 1024 * 1024 + 3;
  std::vector<uint32_t> grid(vertices*3), result(vertices*2+2, 42);
  for(size_t i=0;i<vertices;i++){
    grid[3*i]=0x3f800000;
    grid[3*i+1]=0xbf800000;
    grid[3*i+2]=uint32_t(i);
  }
  const size_t half=vertices/2;
  std::vector<preview_grid::Range> ranges{
      {grid.data(),half*12,2}, {grid.data()+half*3,(vertices-half)*12,0}};
  std::vector<uint8_t> valid(3);
  preview_grid::check(ranges,valid);
  assert(valid[0] && !valid[1] && valid[2]);
  grid[3*half+1]=0x7fc00000;
  preview_grid::check(ranges,valid);
  assert(!valid[0] && valid[2]);
  grid[3*half+1]=0xbf800000;
  GeometryUpload mixed;
  mixed.add(reinterpret_cast<char*>(result.data()+1),grid.data(),vertices*12,true);
  mixed.add(dest.data()+1,src.data(),src.size());
  assert(mixed.start());
  mixed.finish();
  for(size_t i=0;i<vertices;i++){
    assert(result[1+i*2]==0xf0001000 && result[2+i*2]==i);
  }
  assert(result.front()==42 && result.back()==42);
  assert(!memcmp(dest.data()+1,src.data(),src.size()));
  GeometryUpload small;
  small.add(dest.data()+1,src.data()+1024,65536);
  assert(!small.start());
  small.finish();
  assert(!memcmp(dest.data()+1,src.data()+1024,65536));
  for(int i=0;i<5;i++){
    GeometryUpload interrupted;
    interrupted.add(dest.data()+1,src.data(),src.size());
    interrupted.start();
  }
}
