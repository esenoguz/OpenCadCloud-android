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
 std::vector<double> ys;for(auto e:edges){ys.push_back(e.y);ys.push_back(e.v);}
 std::sort(ys.begin(),ys.end());ys.erase(std::unique(ys.begin(),ys.end()),ys.end());
 auto xAt=[](Edge2 e,double y){return e.x+(e.u-e.x)*(y-e.y)/(e.v-e.y);};
 std::map<std::pair<size_t,size_t>,std::pair<double,double>> active;
 auto flush=[&](auto key,auto range){auto l=edges[key.first],r=edges[key.second];double low=range.first,high=range.second,a=xAt(l,low),b=xAt(r,low),c=xAt(l,high),d=xAt(r,high);emit(a,low,b,low,c,high);emit(b,low,d,high,c,high);};
 #if CG_RENDER_LAB
 // Maintain precisely the same index-ordered crossing candidates without
 // rescanning every edge for every slab. Strict midpoint tests remain below.
 std::vector<size_t> starts(edges.size()),ends(edges.size());
 for(size_t j=0;j<edges.size();j++)starts[j]=ends[j]=j;
 std::stable_sort(starts.begin(),starts.end(),[&](size_t a,size_t b){return std::min(edges[a].y,edges[a].v)<std::min(edges[b].y,edges[b].v);});
 std::stable_sort(ends.begin(),ends.end(),[&](size_t a,size_t b){return std::max(edges[a].y,edges[a].v)<std::max(edges[b].y,edges[b].v);});
 size_t si=0,ei=0;std::set<size_t> crossingSet;
 #endif
 for(size_t i=1;i<ys.size();i++){
  double low=ys[i-1],high=ys[i],mid=(low+high)/2;if(high-low<1e-12)continue;
  std::vector<size_t> crossings;
  #if CG_RENDER_LAB
  while(si<starts.size()&&std::min(edges[starts[si]].y,edges[starts[si]].v)<mid)crossingSet.insert(starts[si++]);
  while(ei<ends.size()&&std::max(edges[ends[ei]].y,edges[ends[ei]].v)<=mid)crossingSet.erase(ends[ei++]);
  for(size_t j:crossingSet){auto e=edges[j];if(mid>std::min(e.y,e.v)&&mid<std::max(e.y,e.v))crossings.push_back(j);}
  #else
  for(size_t j=0;j<edges.size();j++){auto e=edges[j];if(mid>std::min(e.y,e.v)&&mid<std::max(e.y,e.v))crossings.push_back(j);}
  #endif
  std::sort(crossings.begin(),crossings.end(),[&](auto a,auto b){return xAt(edges[a],mid)<xAt(edges[b],mid);});
  std::map<std::pair<size_t,size_t>,std::pair<double,double>> next;
  for(size_t j=1;j<crossings.size();j+=2){auto key=std::make_pair(crossings[j-1],crossings[j]);auto found=active.find(key);next[key]={found==active.end()?low:found->second.first,high};if(found!=active.end())active.erase(found);}
  for(auto entry:active)flush(entry.first,entry.second);active=std::move(next);
 }
 for(auto entry:active)flush(entry.first,entry.second);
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
