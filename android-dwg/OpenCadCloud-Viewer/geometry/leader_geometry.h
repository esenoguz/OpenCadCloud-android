#pragma once
#include "cad_projection.h"
#include "polygon_fill.h"
#include <algorithm>
#include <vector>

// Keep a zero-length dogleg at its original point; do not normalize zero vectors.
inline CadVector leaderLanding(CadVector point,CadVector direction,double length){
 if(!std::isfinite(length)||length==0)return point;
 double size=std::hypot(std::hypot(direction.x,direction.y),direction.z);
 if(size<1e-15||!std::isfinite(size))direction={1,0,0},size=1;
 return {point.x+direction.x*length/size,point.y+direction.y*length/size,point.z+direction.z*length/size};
}

// CAD break endpoints lie on a leader segment. Preserve only its visible intervals.
inline std::vector<Edge2> leaderBreaks(Edge2 edge,const std::vector<Edge2>& breaks){
 double dx=edge.u-edge.x,dy=edge.v-edge.y,n=dx*dx+dy*dy;
 if(n<1e-20)return {};
 std::vector<std::pair<double,double>> gaps;
 for(auto gap:breaks){
  auto onLine=[&](double x,double y){return std::abs(dx*(y-edge.y)-dy*(x-edge.x))<=1e-7*std::max(1.0,n);};
  if(!onLine(gap.x,gap.y)||!onLine(gap.u,gap.v))continue;
  double a=((gap.x-edge.x)*dx+(gap.y-edge.y)*dy)/n,b=((gap.u-edge.x)*dx+(gap.v-edge.y)*dy)/n;
  if(a>b)std::swap(a,b);a=std::max(a,0.0);b=std::min(b,1.0);if(b>a)gaps.emplace_back(a,b);
 }
 std::sort(gaps.begin(),gaps.end());std::vector<Edge2> out;double start=0;
 auto add=[&](double a,double b){if(b-a>1e-12)out.push_back({edge.x+dx*a,edge.y+dy*a,edge.x+dx*b,edge.y+dy*b});};
 for(auto gap:gaps){add(start,gap.first);start=std::max(start,gap.second);}add(start,1);return out;
}
