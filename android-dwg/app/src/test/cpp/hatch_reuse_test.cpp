#pragma clang fp contract(off)
#include "geometry/hatch_reuse.h"
#include "geometry/hatch_pattern.h"
#include "geometry/cad_transform.h"
#include <cassert>
#include <cstdint>
#include <cstring>

struct XY {double x,y;};
struct Pattern {double angle; XY pt0,offset; unsigned num_dashes; double* dashes;};
int main(){
 HatchReuse store;
 int key[6]{};
 std::vector<Edge2> outline;
 for(int inset:{0,3,6}){
   double a=inset,b=20-inset;
   outline.insert(outline.end(),{{a,a,b,a},{b,a,b,b},{b,b,a,b},{a,b,a,a}});
 }
 double dashes[]={1,-.25,.1,-.5};
 Pattern hatch{.47,{.5,-.3},{1,-.07},4,dashes};
 for(int solid=0;solid<=1;solid++){
  HatchReuse::Builder capture(store,key+solid,1<<20);
  auto generate=[&](auto face,auto edge){
   if(solid){
    fillPolygon(outline,face);
    for(auto line:outline)edge(line.x,line.y,line.u,line.v);
   }else cadHatchPattern(outline,hatch,edge,[](const char*){assert(false);});
  };
  generate([&](auto... v){capture.face({v...});},[&](auto... v){capture.edge({v...});});
  capture.finish();
  auto mesh=store.find(key+solid);
  assert(mesh);
  for(int i=0;i<32;i++){
   Mat parent{.25,-.9,.9,.25,1e6,-3.1};
   Mat local{(i%2?1.:-1.)*3,.1,0,.7,double(i),i*.37};
   auto m=mul(parent,local);
   const uint32_t ink=0x2000000u | (i*13579u);
   std::vector<double> result;
   auto point=[&](double x,double y){
    result.push_back(m.a*x+m.c*y+m.x);
    result.push_back(m.b*x+m.d*y+m.y);
   };
   auto edge=[&](double x,double y,double u,double v){
    result.push_back(ink);point(x,y);point(u,v);
   };
   auto face=[&](double x,double y,double u,double v,double a,double b){
    edge(x,y,u,v);point(a,b);
   };
   generate(face,edge);
   auto expected=std::move(result);result.clear();
   mesh->replay(face,edge);
   assert(!result.empty() && result.size()==expected.size());
   assert(!memcmp(expected.data(),result.data(),result.size()*sizeof(double)));
  }
 }
 assert(store.hits==2);
 HatchReuse::Builder partial(store,key+2,1<<20);
 partial.edge({0,0,1,1});partial.cancel();partial.finish();
 assert(!store.find(key+2));
 HatchReuse::Builder large(store,key+3,32<<20);
 for(int i=0;i<70000;i++)large.edge({0,0,1,double(i)});
 large.finish();assert(!store.find(key+3));
 HatchReuse::Builder tiny(store,key+4,64);
 tiny.face({0,0,1,0,1,1});tiny.finish();
 assert(!store.find(key+4));
 store.clear();assert(!store.find(key));
}
