#pragma clang fp contract(off)
#include "geometry/spline_geometry.h"
#include <cassert>
#include <cstring>
#include <random>

// Dynamic reference with a full knot search for every sample.
static SplinePoint reference(double t,int degree,const std::vector<double>& knots,const std::vector<SplinePoint>& cp){
 const int count=cp.size();
 t=std::clamp(t,knots[degree],knots[count]);
 int span=t>=knots[count]?count-1:int(std::upper_bound(knots.begin()+degree,knots.begin()+count+1,t)-knots.begin())-1;
 SplinePoint d[16];
 for(int j=0;j<=degree;j++){
  auto p=cp[span-degree+j];
  d[j]={p.x*p.w,p.y*p.w,p.w};
 }
 for(int r=1;r<=degree;r++)for(int j=degree;j>=r;j--){
  int i=span-degree+j;
  double denom=knots[i+degree-r+1]-knots[i];
  double a=denom>0?(t-knots[i])/denom:0;
  d[j]={(1-a)*d[j-1].x+a*d[j].x,(1-a)*d[j-1].y+a*d[j].y,(1-a)*d[j-1].w+a*d[j].w};
 }
 auto p=d[degree];return {p.x/p.w,p.y/p.w,1};
}
int main(){
 std::mt19937 rng(20261213);
 unsigned tests=0;
 for(int degree:{1,2,3,4,7,15})for(int trial=0;trial<32;trial++){
  const int count=degree+32;
  std::vector<SplinePoint> cp(count);
  for(auto& point:cp)point={double(rng())-2e9,double(rng())-2e9,trial%2?1.:.1+double(rng()%100)/33.};
  std::vector<double> knots(degree+1,0);
  for(int i=degree+1;i<count;++i)
   knots.push_back(knots.back()+(i%5==0?0.:1.+double(rng()%500)/37.));
  knots.resize(count+degree+1,knots.back()+1);
  for(int j=degree;j<count;j++)for(int step=-1;step<=33;step++){
   double t=knots[j]+(knots[j+1]-knots[j])*step/32;
   const auto a=reference(t,degree,knots,cp);
   const auto b=splineAt(t,degree,knots,cp,j);
   assert(!std::memcmp(&a,&b,sizeof(a)));
   tests++;
  }
 }
 assert(tests==215040);
 bool rejected=false;
 try {splineAt(0,3,std::vector<double>{0,0,0,0,1,1,1,1},std::vector<SplinePoint>(4,{1,1,0}));}
 catch(const std::runtime_error&){rejected=true;}
 assert(rejected);
}
