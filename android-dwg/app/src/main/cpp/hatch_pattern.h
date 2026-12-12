#pragma once
#include "polygon_fill.h"
// Existing application pattern clipping/dash algorithm, independent of a DWG
// decoder. Pattern is a plain view with angle, pt0/offset XY and dash array/count.
// The caller owns output budgets and its established unsupported-data policy.
template<class Pattern,class Emit,class Skip>
void cadHatchPattern(const std::vector<Edge2>& edges,const Pattern& d,Emit output,Skip skip){
 double c=cos(d.angle),s=sin(d.angle),off=-s*d.offset.x+c*d.offset.y,along=c*d.offset.x+s*d.offset.y;
   if(!std::isfinite(off)||std::abs(off)<1e-12){skip("HATCH_pattern_spacing");return;}
   std::vector<Edge2> rotated;double minY=1e100,maxY=-1e100;
   for(auto e:edges){Edge2 q{c*(e.x-d.pt0.x)+s*(e.y-d.pt0.y),-s*(e.x-d.pt0.x)+c*(e.y-d.pt0.y),c*(e.u-d.pt0.x)+s*(e.v-d.pt0.y),-s*(e.u-d.pt0.x)+c*(e.v-d.pt0.y)};rotated.push_back(q);minY=std::min({minY,q.y,q.v});maxY=std::max({maxY,q.y,q.v});}
   double from=std::ceil(std::min(minY/off,maxY/off)),to=std::floor(std::max(minY/off,maxY/off));if(to-from>100000){skip("HATCH_pattern_density");return;}
   auto emit=[&](double a,double b,double y){output(d.pt0.x+c*a-s*y,d.pt0.y+s*a+c*y,d.pt0.x+c*b-s*y,d.pt0.y+s*b+c*y);};
   for(double n=from;n<=to;n++){double y=n*off;std::vector<double> xs;for(auto e:rotated)if((e.y<=y&&e.v>y)||(e.v<=y&&e.y>y))xs.push_back(e.x+(e.u-e.x)*(y-e.y)/(e.v-e.y));std::sort(xs.begin(),xs.end());
    for(size_t j=1;j<xs.size();j+=2){double a=xs[j-1],b=xs[j];if(!d.num_dashes||!d.dashes){emit(a,b,y);continue;}double period=0;for(unsigned z=0;z<d.num_dashes;z++)period+=std::abs(d.dashes[z]);if(period<1e-12)continue;if((b-a)/period>100000||period<std::max(std::abs(a),std::abs(b))*1e-14){skip("HATCH_dash_density");continue;}double start=n*along+std::floor((a-n*along)/period)*period;
     for(double base=start;base<b;base+=period){double cursor=base;for(unsigned z=0;z<d.num_dashes;z++){double length=std::abs(d.dashes[z]);if(d.dashes[z]>0&&cursor+length>a&&cursor<b)emit(std::max(a,cursor),std::min(b,cursor+length),y);cursor+=length;}}
    }
   }

}
