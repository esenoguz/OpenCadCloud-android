#pragma once
#include <vector>
#include <algorithm>
#include <cmath>
#include <map>
#include <set>
struct Edge2 {double x,y,u,v;};
// Tessellate disconnected glyphs independently. Shared scanlines across a whole
// paragraph otherwise create millions of unnecessary sliver triangles.
template<class Emit> void fillText(const std::vector<Edge2>& edges,Emit emit);
// Horizontal slab tessellation with even/odd islands. Never bridges holes.
template<class Emit> void fillPolygon(const std::vector<Edge2>& edges,Emit emit){
 std::vector<double> ys;
 ys.reserve(2*edges.size());
 for(auto e:edges){ys.push_back(e.y);ys.push_back(e.v);}
 std::sort(ys.begin(),ys.end());
 ys.erase(std::unique(ys.begin(),ys.end()),ys.end());
 auto xAt=[](Edge2 e,double y){return e.x+(e.u-e.x)*(y-e.y)/(e.v-e.y);};
 using Key=std::pair<size_t,size_t>;
 struct Slab { Key key; double low,high; };
 std::vector<Slab> active,next;
 auto flush=[&](const Slab& slab){
  auto l=edges[slab.key.first],r=edges[slab.key.second];
  double low=slab.low,high=slab.high;
  double a=xAt(l,low),b=xAt(r,low),c=xAt(l,high),d=xAt(r,high);
  emit(a,low,b,low,c,high);
  emit(b,low,d,high,c,high);
 };
 std::vector<size_t> crossings;
 #if CG_RENDER_LAB
 // Keep a flat list of live edges. Most glyph and hatch slabs contain
 // just two crossings. Restore index order before sorting equal x values.
 std::vector<size_t> starts,live;
 starts.reserve(edges.size());
 for(size_t j=0;j<edges.size();++j)if(edges[j].y!=edges[j].v)starts.push_back(j);
 auto first=[&](size_t j){return std::min(edges[j].y,edges[j].v);};
 auto last=[&](size_t j){return std::max(edges[j].y,edges[j].v);};
 std::sort(starts.begin(),starts.end(),[&](size_t a,size_t b){return first(a)<first(b);});
 size_t si=0;
 #endif
 for(size_t i=1;i<ys.size();i++){
  double low=ys[i-1],high=ys[i],mid=(low+high)/2;
  if(high-low<1e-12)continue;
  crossings.clear();
  #if CG_RENDER_LAB
  live.erase(std::remove_if(live.begin(),live.end(),[&](size_t j){return last(j)<=mid;}),live.end());
  const size_t before=live.size();
  while(si<starts.size() && first(starts[si])<mid){
   const auto j=starts[si++];
   if(mid<last(j))live.push_back(j);
  }
  if(live.size()!=before)std::sort(live.begin(),live.end());
  crossings.assign(live.begin(),live.end());
  #else
  for(size_t j=0;j<edges.size();j++){auto e=edges[j];if(mid>std::min(e.y,e.v)&&mid<std::max(e.y,e.v))crossings.push_back(j);}
  #endif
  std::sort(crossings.begin(),crossings.end(),[&](auto a,auto b){return xAt(edges[a],mid)<xAt(edges[b],mid);});
  // Each crossing occurs once. Merge adjacent slabs in key order so the
  // original painter order is independent of the sweep's insertion order.
  next.clear();
  for(size_t j=1;j<crossings.size();j+=2)
   next.push_back({{crossings[j-1],crossings[j]},low,high});
  std::sort(next.begin(),next.end(),[](const Slab& a,const Slab& b){return a.key<b.key;});
  size_t k=0;
  for(auto& slab:next){
   while(k<active.size() && active[k].key<slab.key)flush(active[k++]);
   if(k<active.size() && active[k].key==slab.key)slab.low=active[k++].low;
  }
  while(k<active.size())flush(active[k++]);
  active.swap(next);
 }
 for(const auto& slab:active)flush(slab);
}

template<class Emit> void fillText(const std::vector<Edge2>& edges,Emit emit){
 struct Contour {std::vector<Edge2> edges;double l,r,b,t;};
 std::vector<Contour> contours;
 for(auto e:edges){
  if(contours.empty()||contours.back().edges.back().u!=e.x||contours.back().edges.back().v!=e.y)
   contours.push_back({{},e.x,e.x,e.y,e.y});
  auto& c=contours.back();c.edges.push_back(e);c.l=std::min({c.l,e.x,e.u});c.r=std::max({c.r,e.x,e.u});c.b=std::min({c.b,e.y,e.v});c.t=std::max({c.t,e.y,e.v});
 }
 std::vector<size_t> parent(contours.size());for(size_t i=0;i<parent.size();i++)parent[i]=i;
 auto root=[&](size_t i){while(parent[i]!=i){parent[i]=parent[parent[i]];i=parent[i];}return i;};
 // Sweep disjoint glyph contours instead of comparing every letter pair.
 std::vector<size_t> sorted(contours.size()),active;
 for(size_t i=0;i<sorted.size();i++)sorted[i]=i;
 std::stable_sort(sorted.begin(),sorted.end(),[&](size_t a,size_t b){return contours[a].l<contours[b].l;});
 for(auto i:sorted){auto& a=contours[i];
  active.erase(std::remove_if(active.begin(),active.end(),[&](size_t j){return contours[j].r<a.l;}),active.end());
  for(auto j:active){auto& b=contours[j];if(a.b<=b.t&&b.b<=a.t)parent[root(i)]=root(j);}
  active.push_back(i);
 }
 std::vector<std::vector<Edge2>> groups(contours.size());
 for(size_t i=0;i<contours.size();i++){auto& g=groups[root(i)];g.insert(g.end(),contours[i].edges.begin(),contours[i].edges.end());}
 for(auto& g:groups)if(!g.empty())fillPolygon(g,emit);
}
