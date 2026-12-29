#include "geometry/clip_depth.h"
#include <cassert>
#include <cmath>

int main() {
  ClipDepth slab;
  slab.low = -5;
  slab.high = 5;
  assert(slab.place({}, {0,0,1}, {}));
  CadVector a{0,0,-10}, b{100,0,10};
  assert(slab.trim(a,b));
  assert(a.x == 25 && b.x == 75);
  assert(slab.contains(a) && slab.contains(b));
  a = {0,0,6};
  b = {1,0,7};
  assert(!slab.trim(a,b));
  std::vector<CadVector> face{{0,0,-10}, {100,0,10}, {100,10,10}, {0,10,-10}};
  slab.trim(face);
  assert(face.size() == 4);
  for (auto p : face)
    assert((p.x == 25 || p.x == 75) && slab.contains(p));

  Mat tilted = basis({1,0,0}, {0,0,1}, {0,-2,0}, {1,2,3});
  assert(slab.place(tilted, {0,0,1}, {0,0,4}));
  assert(slab.contains(transform(tilted, {1,2,9})));
  assert(!slab.contains(transform(tilted, {1,2,10})));
  assert(!slab.place({}, {}, {}));
  assert(!slab.place(Mat{0,0,0,0}, {0,0,1}, {}));
}
