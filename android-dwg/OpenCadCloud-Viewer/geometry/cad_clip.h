#pragma once
#include "polygon_fill.h"
#include "../../OpenCadCloud-core/geometry.h"
#include <array>
#include <limits>
#include <stdexcept>
struct ClipPoint {double x,y;};
using ClipPolygon=std::vector<ClipPoint>;
// Optional cumulative generated-vertex budget shared across clipping stages.
// Charge before allocation; callers discard the candidate on exhaustion.
struct ClipWorkBudget {size_t remaining;void take(size_t count){if(count>remaining)throw std::runtime_error("Clip temporary vertex budget exceeded");remaining-=count;}};
inline void clipCharge(ClipWorkBudget* budget,size_t count){if(budget)budget->take(count);}
inline double clipCross(ClipPoint a,ClipPoint b,ClipPoint c){
 return opencadcloud::core::signedArea2(a,b,c);
}
inline ClipPolygon clipHalf(const ClipPolygon& p,ClipPoint a,ClipPoint b,bool inside,ClipWorkBudget* budget=nullptr){
    ClipPolygon out;
    auto distance = [&](ClipPoint p) { return clipCross(a, b, p) * (inside ? 1 : -1); };
    opencadcloud::core::clipHalfPlane(p, distance, 1e-9, false, [&](ClipPoint point) {
        clipCharge(budget, 1);
        out.push_back(point);
    });
    return out;
}
struct CadClip {
 ClipPolygon polygon;bool inverted=false,convex=true;double l=0,b=0,r=0,t=0;
 std::vector<ClipPolygon> regions;
 bool rectangle=false;
 bool axisAlignedRectangle()const{
  return l < r && b < t && opencadcloud::core::axisAlignedRectangle(polygon);
 }
 void prepare(size_t maximumRegionVertices=std::numeric_limits<size_t>::max()){
  regions.clear();convex=true;rectangle=false;
  size_t remaining=maximumRegionVertices;
  auto store=[&](ClipPolygon region){if(region.size()>remaining)throw std::runtime_error("Clip preparation vertex budget exceeded");remaining-=region.size();regions.push_back(std::move(region));};
  auto equal=[](ClipPoint a,ClipPoint b){return std::abs(a.x-b.x)<1e-12&&std::abs(a.y-b.y)<1e-12;};
  polygon.erase(std::unique(polygon.begin(),polygon.end(),equal),polygon.end());
  if(polygon.size()>1&&equal(polygon.front(),polygon.back()))polygon.pop_back();
  if(polygon.size()<3){polygon.clear();l=b=r=t=0;return;}
  l=r=polygon[0].x;b=t=polygon[0].y;double area=0;
  for(size_t i=0;i<polygon.size();i++){auto a=polygon[i],v=polygon[(i+1)%polygon.size()];area+=a.x*v.y-v.x*a.y;l=std::min(l,a.x);r=std::max(r,a.x);b=std::min(b,a.y);t=std::max(t,a.y);}
  if(area<0)std::reverse(polygon.begin(),polygon.end());
  rectangle=axisAlignedRectangle();
  for(size_t i=0;i<polygon.size();i++)if(clipCross(polygon[i],polygon[(i+1)%polygon.size()],polygon[(i+2)%polygon.size()])<-1e-9)convex=false;
  if(convex){if(polygon.size()>remaining)throw std::runtime_error("Clip preparation vertex budget exceeded");store(polygon);}else{std::vector<Edge2> edges;for(size_t i=0;i<polygon.size();i++){auto a=polygon[i],v=polygon[(i+1)%polygon.size()];edges.push_back({a.x,a.y,v.x,v.y});}fillPolygon(edges,[&](double x,double y,double u,double v,double a,double b){ClipPolygon q{{x,y},{u,v},{a,b}};double z=clipCross(q[0],q[1],q[2]);if(std::abs(z)<1e-15)return;if(z<0)std::reverse(q.begin(),q.end());store(std::move(q));});}
 }
 bool contains(ClipPoint p)const{
  if(polygon.empty())return inverted;
  // PacketClip fast paths. Keep Android's original edge tests in the
  // tolerance band so nearby snaps and inverted masks agree at boundaries.
  if(p.x<l-1e-9||p.x>r+1e-9||p.y<b-1e-9||p.y>t+1e-9)return inverted;
  if(rectangle&&p.x>=l&&p.x<=r&&p.y>=b&&p.y<=t)return !inverted;
  auto at = [&](size_t i) { return polygon[i]; };
  auto onEdge = [](size_t, double cross) { return std::abs(cross) < 1e-8; };
  return opencadcloud::core::ringContains(p, polygon.size(), at, onEdge, 1e-9) != inverted;
 }
 // Only classify primitives for which the original clipping pass would
 // return an empty result or the input unchanged. Keep edge tolerances.
 enum class Decision { Discard, Keep, Split };
 template<class Points> Decision classify(const Points& p) const {
  if(p.empty()) return Decision::Discard;
  double pl=p[0].x,pr=pl,pb=p[0].y,pt=pb;
  for(const auto& v:p){
   pl=std::min(pl,v.x);pr=std::max(pr,v.x);
   pb=std::min(pb,v.y);pt=std::max(pt,v.y);
  }
  if(pr<l||pl>r||pt<b||pb>t) return inverted ? Decision::Keep : Decision::Discard;
  if(convex&&!inverted&&std::all_of(p.begin(),p.end(),[&](auto v){return contains(v);}))
   return Decision::Keep;
  return Decision::Split;
 }
 Decision classifyLine(Edge2 e) const {
  return classify(std::array<ClipPoint,2>{{{e.x,e.y},{e.u,e.v}}});
 }
 std::vector<Edge2> line(Edge2 e,ClipWorkBudget* budget=nullptr)const{
  clipCharge(budget,2);
  const auto decision=classifyLine(e);
  if(decision==Decision::Discard)return {};
  if(decision==Decision::Keep)return {e};
  const double dx=e.u-e.x,dy=e.v-e.y;
  if(dx==0&&dy==0){
   if(!contains({e.x,e.y}))return {};
   clipCharge(budget,2);
   return {e};
  }
  std::vector<Edge2> out;
  auto at = [&](size_t i) { return polygon[i]; };
  auto parallel = [](size_t, double det) { return std::abs(det) < 1e-15; };
  auto charge = [&] { clipCharge(budget, 1); };
  auto interval = [&](double a, double b) {
   const double mid = (a + b) / 2;
   if (!contains({e.x + mid * dx, e.y + mid * dy})) return;
   clipCharge(budget, 2);
   out.push_back({e.x + a * dx, e.y + a * dy, e.x + b * dx, e.y + b * dy});
  };
  opencadcloud::core::splitSegment(ClipPoint{e.x, e.y}, dx, dy, polygon.size(),
                                     at, parallel, charge, 1e-12, interval);
  return out;
 }
 std::vector<ClipPolygon> fill(const ClipPolygon& p,ClipWorkBudget* budget=nullptr)const{
  if(p.empty())return {};clipCharge(budget,p.size());
  const auto decision=classify(p);
  if(decision==Decision::Discard)return {};
  if(decision==Decision::Keep)return {p};
  if(!inverted){std::vector<ClipPolygon> out;for(auto& region:regions){clipCharge(budget,p.size());auto q=p;for(size_t i=0;i<region.size()&&!q.empty();i++)q=clipHalf(q,region[i],region[(i+1)%region.size()],true,budget);if(q.size()>=3)out.push_back(std::move(q));}return out;}
  std::vector<ClipPolygon> pieces{p};for(auto& region:regions){std::vector<ClipPolygon> next;for(const auto& piece:pieces){clipCharge(budget,piece.size());auto q=piece;for(size_t i=0;i<region.size()&&!q.empty();i++){auto outside=clipHalf(q,region[i],region[(i+1)%region.size()],false,budget);if(outside.size()>=3)next.push_back(std::move(outside));q=clipHalf(q,region[i],region[(i+1)%region.size()],true,budget);}}pieces=std::move(next);}return pieces;
 }
};
