#pragma once
#include "cad_clip.h"
#include <cstdint>

// A mask only erases primitives emitted before it, never foreground geometry.
struct CadMask { CadClip clip; uint64_t order; uint32_t dependency = 0; };
inline std::vector<Edge2> maskLine(Edge2 edge,uint64_t order,const std::vector<CadMask>& masks){
 std::vector<Edge2> parts{edge};
 for(const auto& mask:masks){
  if(order>=mask.order||std::max(edge.x,edge.u)<mask.clip.l||std::min(edge.x,edge.u)>mask.clip.r||std::max(edge.y,edge.v)<mask.clip.b||std::min(edge.y,edge.v)>mask.clip.t)continue;
  std::vector<Edge2> next;
  for(auto p:parts){auto q=mask.clip.line(p);next.insert(next.end(),q.begin(),q.end());}
  parts=std::move(next);if(parts.empty())break;
 }
 return parts;
}
inline std::vector<ClipPolygon> maskFill(ClipPolygon polygon,uint64_t order,const std::vector<CadMask>& masks){
 if(polygon.empty())return {};
 double l=polygon[0].x,r=l,b=polygon[0].y,t=b;
 for(auto p:polygon){l=std::min(l,p.x);r=std::max(r,p.x);b=std::min(b,p.y);t=std::max(t,p.y);}
 std::vector<ClipPolygon> parts{std::move(polygon)};
 for(const auto& mask:masks){
  if(order>=mask.order||r<mask.clip.l||l>mask.clip.r||t<mask.clip.b||b>mask.clip.t)continue;
  std::vector<ClipPolygon> next;
  for(const auto& p:parts){auto q=mask.clip.fill(p);next.insert(next.end(),q.begin(),q.end());}
  parts=std::move(next);if(parts.empty())break;
 }
 return parts;
}
// Spatial candidates preserve original mask order, including overlapping wipeouts.
class CadMaskIndex {
 const std::vector<CadMask>& masks;
 struct Node {double l,b,r,t;uint64_t order;int begin,end,left=-1,right=-1;};
 std::vector<size_t> ids;std::vector<Node> nodes;
 int build(int begin,int end){
  auto& c=masks[ids[begin]].clip;Node node{c.l,c.b,c.r,c.t,0,begin,end};
  for(int i=begin;i<end;i++){auto& m=masks[ids[i]];node.l=std::min(node.l,m.clip.l);node.r=std::max(node.r,m.clip.r);node.b=std::min(node.b,m.clip.b);node.t=std::max(node.t,m.clip.t);node.order=std::max(node.order,m.order);}
  int index=nodes.size();nodes.push_back(node);
  if(end-begin>8){int mid=(begin+end)/2;bool x=node.r-node.l>=node.t-node.b;
   std::nth_element(ids.begin()+begin,ids.begin()+mid,ids.begin()+end,[&](size_t a,size_t b){auto& p=masks[a].clip;auto& q=masks[b].clip;return x?p.l+p.r<q.l+q.r:p.b+p.t<q.b+q.t;});
   int left=build(begin,mid),right=build(mid,end);nodes[index].left=left;nodes[index].right=right;
  }return index;
 }
 void query(int index,double l,double b,double r,double t,uint64_t order,std::vector<size_t>& found)const{
  auto& n=nodes[index];if(order>=n.order||r<n.l||l>n.r||t<n.b||b>n.t)return;
  if(n.left>=0){query(n.left,l,b,r,t,order,found);query(n.right,l,b,r,t,order,found);return;}
  for(int i=n.begin;i<n.end;i++){auto& m=masks[ids[i]];if(order<m.order&&r>=m.clip.l&&l<=m.clip.r&&t>=m.clip.b&&b<=m.clip.t)found.push_back(ids[i]);}
 }
 bool any(int index,double l,double b,double r,double t,uint64_t order)const{
  auto& n=nodes[index];if(order>=n.order||r<n.l||l>n.r||t<n.b||b>n.t)return false;
  if(n.left>=0)return any(n.left,l,b,r,t,order)||any(n.right,l,b,r,t,order);
  for(int i=n.begin;i<n.end;i++){auto& m=masks[ids[i]];if(order<m.order&&r>=m.clip.l&&l<=m.clip.r&&t>=m.clip.b&&b<=m.clip.t)return true;}return false;
 }
 public:
 // Geometry drawn at or after this order cannot be erased by any mask.
 uint64_t lastOrder() const { return nodes.empty() ? 0 : nodes.front().order; }
 bool intersects(double l,double b,double r,double t,uint64_t order)const{return !nodes.empty()&&any(0,l,b,r,t,order);}
 explicit CadMaskIndex(const std::vector<CadMask>& source):masks(source){for(size_t i=0;i<masks.size();i++)ids.push_back(i);if(!ids.empty())build(0,ids.size());}
 // A caller-owned buffer keeps repeated queries allocation-free after warm-up.
 // Mask order is significant for conditional materials and clipping.
 void candidates(double l,double b,double r,double t,uint64_t order,std::vector<size_t>& found)const{
  found.clear();
  if(!nodes.empty())query(0,l,b,r,t,order,found);
  if(found.size()>1)std::sort(found.begin(),found.end());
 }
 std::vector<size_t> candidates(double l,double b,double r,double t,uint64_t order)const{
  std::vector<size_t> found;
  candidates(l,b,r,t,order,found);
  return found;
 }
 std::vector<Edge2> line(Edge2 edge,uint64_t order,ClipWorkBudget* budget=nullptr)const{
  return lineFor(edge,candidates(std::min(edge.x,edge.u),std::min(edge.y,edge.v),std::max(edge.x,edge.u),std::max(edge.y,edge.v),order),budget);
 }
 std::vector<Edge2> lineFor(Edge2 edge,const std::vector<size_t>& found,ClipWorkBudget* budget=nullptr)const{
  std::vector<Edge2> parts{edge};
  for(auto id:found){std::vector<Edge2> next;for(auto p:parts){auto q=masks[id].clip.line(p,budget);next.insert(next.end(),q.begin(),q.end());}parts=std::move(next);if(parts.empty())break;}return parts;
 }
 std::vector<ClipPolygon> fill(ClipPolygon polygon,uint64_t order,ClipWorkBudget* budget=nullptr)const{
  if(polygon.empty())return {};double l=polygon[0].x,r=l,b=polygon[0].y,t=b;for(auto p:polygon){l=std::min(l,p.x);r=std::max(r,p.x);b=std::min(b,p.y);t=std::max(t,p.y);}
  return fillFor(std::move(polygon),candidates(l,b,r,t,order),budget);
 }
 std::vector<ClipPolygon> fillFor(ClipPolygon polygon,const std::vector<size_t>& found,ClipWorkBudget* budget=nullptr)const{
  std::vector<ClipPolygon> parts{std::move(polygon)};
  for(auto id:found){std::vector<ClipPolygon> next;for(auto& p:parts){auto q=masks[id].clip.fill(p,budget);for(auto& piece:q)next.push_back(std::move(piece));}parts=std::move(next);if(parts.empty())break;}return parts;
 }
 bool hides(ClipPoint point,uint64_t order,std::vector<size_t>& scratch)const{
  candidates(point.x,point.y,point.x,point.y,order,scratch);
  for(auto id:scratch)if(!masks[id].clip.contains(point))return true;
  return false;
 }
 bool hides(ClipPoint point,uint64_t order)const{
  std::vector<size_t> scratch;
  return hides(point,order,scratch);
 }
};
