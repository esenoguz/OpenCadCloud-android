#include "vulkan/motion_lod.h"
#include <cassert>
#include <initializer_list>

using motion::Vertex;

static void check(std::initializer_list<Vertex> input, size_t expected) {
  std::vector<Vertex> result;
  motion::simplify(input.begin(), int(input.size()), 0.25, result);
  assert(result.size() == expected);
  if (expected == input.size()) {
    size_t i = 0;
    for (auto v : input) {
      const auto &r = result[i++];
      assert(v.x == r.x && v.y == r.y && v.color == r.color);
    }
  } else {
    assert(result.front().x == 0 && result.back().x == 2);
    for (auto v : result) assert(v.y == 0 && v.color == 1);
  }
}

int main() {
  static_assert(!motion::initialReduction(1048575));
  static_assert(motion::initialReduction(1048576));
  static_assert(motion::updateReduction(true,0,0));
  static_assert(!motion::updateReduction(true,1,7.4));
  static_assert(motion::updateReduction(true,1,7.5));
  static_assert(!motion::updateReduction(false,2,15));
  static_assert(!motion::updateReduction(false,3,12));
  static_assert(motion::updateReduction(false,3,12.1));
  const float rotation[]={0,3,-3,0}, mirror[]={-1,0,0,5}, shear[]={1,0,2,1};
  assert(motion::stretch2(rotation)==9);
  assert(motion::stretch2(mirror)==25);
  assert(std::abs(motion::stretch2(shear)-(3+std::sqrt(8.0)))<1e-12);
  for(int i=0;i<360;++i){
    double x=std::cos(i),y=std::sin(i);
    assert((x+2*y)*(x+2*y)+y*y<=motion::stretch2(shear)+1e-12);
  }
  const Vertex chain[]={{0,0,1},{1,.25f,1},{1,.25f,1},{2,0,1}};
  std::vector<Vertex> out;
  const double error2=motion::simplify(chain,4,.25,out);
  assert(error2==.0625 && out.size()==2);
  out.clear();
  assert(motion::simplify(chain,4,.24,out)==0 && out.size()==4);
  assert(!motion::encode(0,0) && !motion::encode(1u<<20,0));
  assert(!motion::encode(2,NAN) && !motion::encode(2,INFINITY));
  assert(!motion::eligible(0,1));
  for(unsigned scale=1;scale<=4000;++scale){
    double error=.45/(scale*8.0+3);
    auto packed=motion::encode(786432,error*error);
    assert((packed&motion::mask)==786432 && (packed>>20)==scale);
    assert(motion::eligible(packed,scale*8.f));
    assert(!motion::eligible(packed,scale*8.f+1));
    assert(!motion::eligible(packed,0));
    assert(!motion::eligible(packed,NAN));
  }
  assert(motion::eligible(motion::encode(2,0),32760));
  assert(!motion::eligible(motion::encode(2,0),32761));
  check({}, 0);
  check({{0,0,1},{1,.25f,1},{1,.25f,1},{2,0,1}}, 2);
  check({{0,0,1},{1,.26f,1},{1,.26f,1},{2,0,1}}, 4);
  check({{0,0,1},{1,0,1},{1,0,2},{2,0,2}}, 4);
  check({{0,0,1},{1,0,1},{1,0,1},{2,0,2}}, 4);
  check({{0,0,1},{1,0,1},{1.1f,0,1},{2,0,1}}, 4);
  check({{0,0,1},{1,0,1},{1,0,1},{0,0,1}}, 4);
  check({{0,0,1},{2,0,1},{2,0,1},{1,0,1}}, 4);
  check({{0,0,1},{0,0,1},{0,0,1},{0,0,1}}, 4);
}
