#pragma once
#include "polygon_fill.h"

// Intersect each row with the boundary using the same half-open interval
// [minY,maxY) for both signs of the pattern offset.
template<class Pattern,class Emit,class Skip>
void cadHatchPattern(const std::vector<Edge2>& edges,const Pattern& d,Emit output,Skip skip,
                     size_t* workLeft=nullptr){
 auto charge=[&](size_t work){
  if(!workLeft)return true;
  if(work>*workLeft){*workLeft=0;skip("HATCH_pattern_budget");return false;}
  *workLeft-=work;
  return true;
 };
 if(!charge(edges.size()))return;
 const double c=cos(d.angle),s=sin(d.angle);
 const double off=-s*d.offset.x+c*d.offset.y,along=c*d.offset.x+s*d.offset.y;
 if(!std::isfinite(off)||std::abs(off)<1e-12){skip("HATCH_pattern_spacing");return;}
 if(edges.empty())return;
 std::vector<Edge2> rotated;
 rotated.reserve(edges.size());
 double minY=1e100,maxY=-1e100;
 for(auto e:edges){
  Edge2 q{c*(e.x-d.pt0.x)+s*(e.y-d.pt0.y),-s*(e.x-d.pt0.x)+c*(e.y-d.pt0.y),
          c*(e.u-d.pt0.x)+s*(e.v-d.pt0.y),-s*(e.u-d.pt0.x)+c*(e.v-d.pt0.y)};
  if(!std::isfinite(q.y)||!std::isfinite(q.v)||!std::isfinite(q.x)||!std::isfinite(q.u)){
   skip("HATCH_pattern_spacing");return;
  }
  rotated.push_back(q);
  minY=std::min({minY,q.y,q.v});
  maxY=std::max({maxY,q.y,q.v});
 }
 const double from=std::ceil(std::min(minY/off,maxY/off)),to=std::floor(std::max(minY/off,maxY/off));
 if(!std::isfinite(from)||!std::isfinite(to)||to-from>100000||from < -0x1p53 || to >= 0x1p53){
  skip("HATCH_pattern_density");return;
 }
 if(from>to)return;
 const bool dashed=d.num_dashes && d.dashes;
 double period=0;
 if(dashed){
  for(unsigned z=0;z<d.num_dashes;z++)period+=std::abs(d.dashes[z]);
  if(period<1e-12)return;
 }
 // A single positive dash followed by a gap needs one operation per
 // period. Keep the same phase, double addition and clipped endpoints.
 const bool pair=dashed && d.num_dashes==2 && d.dashes[0]>0 && d.dashes[1]<0;
 auto emit=[&](double a,double b,double y){
  output(d.pt0.x+c*a-s*y,d.pt0.y+s*a+c*y,d.pt0.x+c*b-s*y,d.pt0.y+s*b+c*y);
 };
 // Long runs of sparse rows also benefit on small, separated islands.
 // Use the same scan for the bounded preflight and the visible strokes.
 const bool sweep=(edges.size()>=32 && to-from>=16) ||
                  (edges.size()>=8 && to-from>=256);
 std::vector<size_t> starts,live;
 auto low=[&](size_t i){return std::min(rotated[i].y,rotated[i].v);};
 auto high=[&](size_t i){return std::max(rotated[i].y,rotated[i].v);};
 if(sweep){
  starts.reserve(edges.size());
  for(size_t i=0;i<rotated.size();++i)if(rotated[i].y!=rotated[i].v)starts.push_back(i);
  std::sort(starts.begin(),starts.end(),[&](size_t a,size_t b){
   return off>0 ? low(a)<low(b) : high(a)>high(b);
  });
 }
 size_t cursor=0;
 std::vector<double> xs;
 for(double n=from;n<=to;n++){
  // Each edge enters the sweep once. Charge the active set per row
  // instead of repeatedly charging all edges outside the scanline.
  if(!charge(1+(sweep ? live.size() : edges.size())))return;
  double y=n*off;
  xs.clear();
  auto add=[&](const Edge2& e){xs.push_back(e.x+(e.u-e.x)*(y-e.y)/(e.v-e.y));};
  if(sweep){
   auto past=[&](size_t i){return off>0 ? high(i)<=y : low(i)>y;};
   live.erase(std::remove_if(live.begin(),live.end(),past),live.end());
   const size_t before=live.size();
   const size_t first=cursor;
   while(cursor<starts.size() && (off>0 ? low(starts[cursor])<=y : high(starts[cursor])>y)){
    const size_t i=starts[cursor++];
    if(!past(i))live.push_back(i);
   }
   if(!charge(cursor-first))return;
   if(live.size()!=before)std::sort(live.begin(),live.end());
   for(auto i:live)add(rotated[i]);
  }else{
   for(auto e:rotated)if((e.y<=y&&e.v>y)||(e.v<=y&&e.y>y))add(e);
  }
  std::sort(xs.begin(),xs.end());
  for(size_t j=1;j<xs.size();j+=2){
   const double a=xs[j-1],b=xs[j];
   if(a>=b)continue;
   if(!dashed){if(!charge(1))return;emit(a,b,y);continue;}
   if((b-a)/period>100000||period<std::max(std::abs(a),std::abs(b))*1e-14){
    skip("HATCH_dash_density");continue;
   }
   const double start=n*along+std::floor((a-n*along)/period)*period;
   for(double base=start;base<b;base+=period){
    if(base+period==base){skip("HATCH_dash_density");break;}
    if(!charge(pair?1:d.num_dashes))return;
    if(pair){
     const double end=base+d.dashes[0];
     if(end>a)emit(std::max(a,base),std::min(b,end),y);
     continue;
    }
    double pos=base;
    for(unsigned z=0;z<d.num_dashes;z++){
     const double length=std::abs(d.dashes[z]);
     if(d.dashes[z]>0&&pos+length>a&&pos<b)emit(std::max(a,pos),std::min(b,pos+length),y);
     // A zero dash marks a point without advancing the pattern phase.
     if(length==0&&pos>=a&&pos<b)emit(pos,pos,y);
     pos+=length;
    }
   }
  }
 }
}
