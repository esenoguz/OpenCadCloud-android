#pragma clang fp contract(off)
#include "geometry/hatch_pattern.h"
#include <cassert>
#include <cstdint>
#include <cstdio>
#include <cstring>

struct XY {double x,y;};
struct Pattern {double angle; XY pt0,offset; unsigned num_dashes; double* dashes;};
static void box(std::vector<Edge2>& e,double x,double y,double w,double h){
 e.insert(e.end(),{{x,y,x+w,y},{x+w,y,x+w,y+h},{x+w,y+h,x,y+h},{x,y+h,x,y}});
}
struct Digest {
 uint64_t hash=14695981039346656037ULL;
 unsigned count=0;
 void operator()(std::initializer_list<double> coords){
  ++count;
  for(double v:coords){
   uint64_t bits;
   std::memcpy(&bits,&v,8);
   hash=(hash^bits)*1099511628211ULL;
  }
 }
};
int main(){
 std::vector<Edge2> e;
 box(e,0,0,100,90);
 box(e,20,20,50,40);
 box(e,30,30,10,10);
 double area=0;
 fillPolygon(e,[&](double a,double b,double c,double d,double f,double g){
  area+=std::abs((c-a)*(g-b)-(d-b)*(f-a))/2;
 });
 assert(area==7100);
 Digest solid,pattern;
 double dashes[]={2,-1,0,.125,-.25};
 for(unsigned k=0;k<120;++k){
  if(k==1)e.clear();
  if(k>=2){
   e.clear();
   for(unsigned j=0;j<k;++j)box(e,j*3,(j*37+k)%50,2,1+(j%9));
   e.push_back({4,1,4,1+1e-14});
   if(k%3==0)e.push_back({2,0,5,0});
   if(k%5==0)std::reverse(e.begin(),e.end());
   if(k%7==0)box(e,0,0,10,10);
   if(k%11==0)box(e,0,0,10,10);
  }
  fillPolygon(e,[&](double a,double b,double c,double d,double f,double g){solid({a,b,c,d,f,g});});
  if(e.empty())continue;
  for(double spacing:{.375,-.375}){
   for(double angle:{0.,.372}){
    Pattern p{angle,{.25,-.75},{.125,spacing},k%2?5u:0u,dashes};
    cadHatchPattern(e,p,[&](double a,double b,double c,double d){pattern({a,b,c,d});},
      [](const char*){assert(false);});
   }
  }
 }
 // Baseline emitted by the original exhaustive clipping implementation.
 assert(solid.count==14412 && solid.hash==2890592134868532229ULL);
#if defined(__ANDROID__) && defined(__aarch64__)
 // Verified with the pre-change D00150357FE6 scanner, including dot markers.
 assert(pattern.count==698017 && pattern.hash==12787884578713756168ULL);
#else
 assert(pattern.count==574816 && pattern.hash==16695784883785925444ULL);
#endif
 // A single stroke/gap cycle must match the general dash loop including
 // holes, phase and negative offsets. Preflight shares one work balance.
 for (double sign : {-1.,1.}) {
  e.clear();
  box(e,-4,-2,40,30);
  box(e,2,1,10,8);
  double pair[]={2.,-1.}, general[]={2.,-.5,-.5};
  Pattern p{.375,{-3.,1.},{-.125,sign*.4},2,pair};
  Digest fast, reference;
  auto fail=[](const char*){assert(false);};
  size_t left=1000000;
  cadHatchPattern(e,p,[&](auto... q){fast({q...});},fail,&left);
  assert(left>0 && left<1000000 && fast.count>0);
  size_t shortBudget=1000000-left-1;
  unsigned refused=0;
  cadHatchPattern(e,p,[](auto...){},[&](const char* reason){
   assert(!std::strcmp(reason,"HATCH_pattern_budget"));++refused;
  },&shortBudget);
  assert(refused==1 && shortBudget==0);
  p.num_dashes=3;
  p.dashes=general;
  cadHatchPattern(e,p,[&](auto... q){reference({q...});},fail);
  assert(fast.count==reference.count && fast.hash==reference.hash);
 }
 // Aligned scanlines include lower edges only, even for descending rows.
 for(double off : {1.,-1.}){
  e.clear();
  for(int j=0;j<10;++j)box(e,0,3*j,4,2);
  Pattern p{0,{0,0},{0,off},0,nullptr};
  unsigned count=0;
  cadHatchPattern(e,p,[&](double a,double y,double b,double v){
   assert(a==0 && b==4 && y==v && int(y)%3!=2);
   assert(y==(off>0 ? int(count/2)*3+int(count%2) : 28-int(count/2)*3-int(count%2)));
   ++count;
  },[](const char*){assert(false);});
  assert(count==20);
 }
 for(double invalid : {0.,1e-11}){
  Pattern p{0,{0,0},{0,invalid},0,nullptr};
  unsigned skips=0;
  cadHatchPattern(e,p,[](auto...){assert(false);},[&](const char* reason){
   assert(std::strcmp(reason,invalid==0 ? "HATCH_pattern_spacing" : "HATCH_pattern_density")==0);
   ++skips;
  });
  assert(skips==1);
 }
 // The row counter could otherwise stall at this magnitude.
 Pattern remote{0.,{0.,-0x1p54},{0.,1.},0,nullptr};
 unsigned rejected=0;
 cadHatchPattern(e,remote,[](auto...){assert(false);},[&](const char*){++rejected;});
 assert(rejected==1);
}
