#pragma once
#include "polygon_fill.h"
#include <array>
#include <limits>
#include <stdexcept>
struct ClipPoint {double x,y;};
using ClipPolygon=std::vector<ClipPoint>;
// Optional cumulative generated-vertex budget shared across clipping stages.
// Charge before allocation; callers discard the candidate on exhaustion.
struct ClipWorkBudget {size_t remaining;void take(size_t count){if(count>remaining)throw std::runtime_error("Clip temporary vertex budget exceeded");remaining-=count;}};
inline void clipCharge(ClipWorkBudget* budget,size_t count){if(budget)budget->take(count);}
inline double clipCross(ClipPoint a,ClipPoint b,ClipPoint c){return (b.x-a.x)*(c.y-a.y)-(b.y-a.y)*(c.x-a.x);}
inline ClipPolygon clipHalf(const ClipPolygon& p,ClipPoint a,ClipPoint b,bool inside,ClipWorkBudget* budget=nullptr){
 ClipPolygon out;if(p.empty())return out;auto previous=p.back();double d=clipCross(a,b,previous)*(inside?1:-1);
 for(auto current:p){double e=clipCross(a,b,current)*(inside?1:-1);bool prev=d>=-1e-9,now=e>=-1e-9;
  if(prev!=now){double t=d/(d-e);clipCharge(budget,1);out.push_back({previous.x+(current.x-previous.x)*t,previous.y+(current.y-previous.y)*t});}
  if(now){clipCharge(budget,1);out.push_back(current);}previous=current;d=e;
 }return out;
}
struct CadClip {
 ClipPolygon polygon;bool inverted=false,convex=true;double l=0,b=0,r=0,t=0;
 std::vector<ClipPolygon> regions;
 void prepare(size_t maximumRegionVertices=std::numeric_limits<size_t>::max()){
  regions.clear();convex=true;
  size_t remaining=maximumRegionVertices;
  auto store=[&](ClipPolygon region){if(region.size()>remaining)throw std::runtime_error("Clip preparation vertex budget exceeded");remaining-=region.size();regions.push_back(std::move(region));};
  auto equal=[](ClipPoint a,ClipPoint b){return std::abs(a.x-b.x)<1e-12&&std::abs(a.y-b.y)<1e-12;};
  polygon.erase(std::unique(polygon.begin(),polygon.end(),equal),polygon.end());
  if(polygon.size()>1&&equal(polygon.front(),polygon.back()))polygon.pop_back();
  if(polygon.size()<3){polygon.clear();l=b=r=t=0;return;}
  l=r=polygon[0].x;b=t=polygon[0].y;double area=0;
  for(size_t i=0;i<polygon.size();i++){auto a=polygon[i],v=polygon[(i+1)%polygon.size()];area+=a.x*v.y-v.x*a.y;l=std::min(l,a.x);r=std::max(r,a.x);b=std::min(b,a.y);t=std::max(t,a.y);}
  if(area<0)std::reverse(polygon.begin(),polygon.end());
  for(size_t i=0;i<polygon.size();i++)if(clipCross(polygon[i],polygon[(i+1)%polygon.size()],polygon[(i+2)%polygon.size()])<-1e-9)convex=false;
  if(convex){if(polygon.size()>remaining)throw std::runtime_error("Clip preparation vertex budget exceeded");store(polygon);}else{std::vector<Edge2> edges;for(size_t i=0;i<polygon.size();i++){auto a=polygon[i],v=polygon[(i+1)%polygon.size()];edges.push_back({a.x,a.y,v.x,v.y});}fillPolygon(edges,[&](double x,double y,double u,double v,double a,double b){ClipPolygon q{{x,y},{u,v},{a,b}};double z=clipCross(q[0],q[1],q[2]);if(std::abs(z)<1e-15)return;if(z<0)std::reverse(q.begin(),q.end());store(std::move(q));});}
 }
 bool contains(ClipPoint p)const{
  if(polygon.empty())return inverted;
  bool hit=false;for(size_t i=0,j=polygon.size()-1;i<polygon.size();j=i++){
   auto a=polygon[j],v=polygon[i];double cross=clipCross(a,v,p);
   if(std::abs(cross)<1e-8&&p.x>=std::min(a.x,v.x)-1e-9&&p.x<=std::max(a.x,v.x)+1e-9&&p.y>=std::min(a.y,v.y)-1e-9&&p.y<=std::max(a.y,v.y)+1e-9)return !inverted;
   if((a.y>p.y)!=(v.y>p.y)&&p.x<(v.x-a.x)*(p.y-a.y)/(v.y-a.y)+a.x)hit=!hit;
  }return hit!=inverted;
 }
 std::vector<Edge2> line(Edge2 e,ClipWorkBudget* budget=nullptr)const{
  clipCharge(budget,2);
  if(std::max(e.x,e.u)<l||std::min(e.x,e.u)>r||std::max(e.y,e.v)<b||std::min(e.y,e.v)>t)return inverted?std::vector<Edge2>{e}:std::vector<Edge2>{};
  if(convex&&!inverted&&contains({e.x,e.y})&&contains({e.u,e.v}))return {e};
  std::vector<double> cuts{0,1};double dx=e.u-e.x,dy=e.v-e.y;
  for(size_t i=0;i<polygon.size();i++){auto a=polygon[i],v=polygon[(i+1)%polygon.size()];double ax=v.x-a.x,ay=v.y-a.y,den=dx*ay-dy*ax;if(std::abs(den)<1e-15)continue;double u=((a.x-e.x)*ay-(a.y-e.y)*ax)/den,w=((a.x-e.x)*dy-(a.y-e.y)*dx)/den;if(u>0&&u<1&&w>=0&&w<=1){clipCharge(budget,1);cuts.push_back(u);}}
  std::sort(cuts.begin(),cuts.end());std::vector<Edge2> out;
  for(size_t i=1;i<cuts.size();i++){double a=cuts[i-1],v=cuts[i],mid=(a+v)/2;if(v-a>1e-12&&contains({e.x+mid*dx,e.y+mid*dy})){clipCharge(budget,2);out.push_back({e.x+a*dx,e.y+a*dy,e.x+v*dx,e.y+v*dy});}}return out;
 }
 std::vector<ClipPolygon> fill(const ClipPolygon& p,ClipWorkBudget* budget=nullptr)const{
  if(p.empty())return {};clipCharge(budget,p.size());
  double pl=p[0].x,pr=pl,pb=p[0].y,pt=pb;for(auto v:p){pl=std::min(pl,v.x);pr=std::max(pr,v.x);pb=std::min(pb,v.y);pt=std::max(pt,v.y);}
  if(pr<l||pl>r||pt<b||pb>t)return inverted?std::vector<ClipPolygon>{p}:std::vector<ClipPolygon>{};
  if(convex&&!inverted&&std::all_of(p.begin(),p.end(),[&](auto v){return contains(v);}))return {p};
  if(!inverted){std::vector<ClipPolygon> out;for(auto& region:regions){clipCharge(budget,p.size());auto q=p;for(size_t i=0;i<region.size()&&!q.empty();i++)q=clipHalf(q,region[i],region[(i+1)%region.size()],true,budget);if(q.size()>=3)out.push_back(std::move(q));}return out;}
  std::vector<ClipPolygon> pieces{p};for(auto& region:regions){std::vector<ClipPolygon> next;for(const auto& piece:pieces){clipCharge(budget,piece.size());auto q=piece;for(size_t i=0;i<region.size()&&!q.empty();i++){auto outside=clipHalf(q,region[i],region[(i+1)%region.size()],false,budget);if(outside.size()>=3)next.push_back(std::move(outside));q=clipHalf(q,region[i],region[(i+1)%region.size()],true,budget);}}pieces=std::move(next);}return pieces;
 }
};
