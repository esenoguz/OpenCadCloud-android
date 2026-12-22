#pragma clang fp contract(off)
#include "geometry/nested_spline.h"
#include "geometry/spline_geometry.h"
#include "geometry/cad_transform.h"
#include <cassert>

int main(){
 NestedSpline cache;
 assert(!cache.repeated(0));
 assert(cache.repeated(0));
 assert(!cache.repeated(4096));
 assert(!cache.repeated(0));
 cache.clear();
 assert(!cache.repeated(0));
 int object=1,other=2;
 std::vector<double> knots{0,0,0,1,1,1,2,2,2};
 std::vector<SplinePoint> cp{{0,1,1},{1,2,2},{3,4,1},{5,8,1},{9,3,2},{12,0,1}};
 auto sample=[&](size_t j,int i){
  double a=knots[j],b=knots[j+1];
  return splineAt(i?a+(b-a)*i/32:a,2,knots,cp,int(j));
 };
 auto budget=2*sizeof(NestedSpline::Span);
 assert(!cache.prepare(&object,budget-1,2,cp.size(),knots,sample));
 assert(!cache.find(&object));
 auto mesh=cache.prepare(&object,budget,2,cp.size(),knots,sample);
 assert(mesh && mesh->count==2 && cache.bytes()==budget);
 assert(!cache.prepare(&other,budget,2,cp.size(),knots,sample));
 assert(!cache.find(&other));
 for(auto m:{Mat{},Mat{-2,.5,3,4,2,7},Mat{.5,0,0,-1,1e9,-1e9}}){
  auto hit=cache.find(&object);
  assert(hit==mesh);
  for(int j=0;j<2;j++)for(int i=0;i<=32;i++){
   auto p=sample(j?5:2,i);
   auto q=hit->spans[j][i];
   auto a=transform(m,{p.x,p.y,0}), b=transform(m,{q.x,q.y,0});
   assert(a.x==b.x && a.y==b.y);
  }
 }
 assert(cache.hits==3 && cache.reusedSegments==192);
 cache.clear();
 assert(!cache.bytes() && !cache.find(&object));
 bool threw=false;
 try{cache.prepare(&object,budget,2,cp.size(),knots,[&](size_t j,int i){
  if(i==7)throw std::runtime_error("incomplete");
  return sample(j,i);
 });}catch(const std::runtime_error&){threw=true;}
 assert(threw && !cache.bytes() && !cache.find(&object));
}
