#pragma clang fp contract(off)
#include "geometry/arc_directions.h"
#include "geometry/spline_geometry.h"
#include <cassert>

int main() {
  ArcDirections cache;
  assert(!cache.lookup(0.,1.,7) && !cache.lookup(0.,1.,181));
  // Reuse, signed zero, opposite winding and slot collisions.
  for (int k=0;k<4200;++k) {
    double a=k%3 ? k*.000125 : -0.;
    double sweep=k%2 ? 1.2345678901 : -3.141592653589;
    int n=8+k%173;
    auto* points=cache.lookup(a,sweep,n);
    assert(points==cache.lookup(a,sweep,n));
    for(int i=1;i<=n;++i){
      double t=a+sweep*i/n;
      ArcDirections::Point ref{std::cos(t),std::sin(t)};
      assert(!std::memcmp(&ref,points+i-1,sizeof ref));
    }
  }
  std::vector<SplinePoint> cp{{1,2,1},{3,4,.25},{2,5,1},{-1,-2,2},{0,1,1},{2,3,.1},{0,4,1}};
  std::vector<double> knots{0,0,0,0,.1,.1,.8,1,1,1,1};
  for(int j=3;j<int(cp.size());++j) for(int i=0;i<=32;++i){
    const auto t=knots[j]+(knots[j+1]-knots[j])*i/32;
    const auto ref=splineAt(t,3,knots,cp);
    for(int hint : {-100,0,3,j,6,7,500}){
      auto check=splineAt(t,3,knots,cp,hint);
      assert(!std::memcmp(&ref,&check,sizeof ref));
    }
  }
}
