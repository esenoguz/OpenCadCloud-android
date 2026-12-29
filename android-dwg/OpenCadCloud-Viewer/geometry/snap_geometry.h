#pragma once
#include <cmath>
#include <cstddef>
#include "../../OpenCadCloud-core/geometry.h"

// Signed polygon area with exact circular-segment moments for bulged edges.
template<class Point, class Bulge>
bool cadPolylineCenter(size_t count, Point point, Bulge bulges, double& cx, double& cy) {
 if(count<2)return false;
  double ox=point(0).x,oy=point(0).y,area=0,mx=0,my=0;
  for(unsigned i=0;i<count;i++){
   auto a=point(i),b=point((i+1)%count);
   double x=a.x-ox,y=a.y-oy,u=b.x-ox,v=b.y-oy,cross=x*v-u*y;
   area+=cross/2;mx+=(x+u)*cross/6;my+=(y+v)*cross/6;
   double bulge=bulges(i);
   if(std::abs(bulge)>opencadcloud::core::straightBulge&&hypot(u-x,v-y)>1e-12){
    const auto [cx, cy] = opencadcloud::core::bulgeCenter({x,y}, {u,v}, bulge);
    const double r = hypot(x-cx,y-cy);
    const double theta = opencadcloud::core::bulgeSweep(bulge, [](double b) { return atan(b); });
    const double delta = theta - sin(theta);
    if(std::abs(delta)>1e-15){double add=r*r*delta/2,d=4*r*pow(sin(theta/2),3)/(3*delta),mid=atan2(y-cy,x-cx)+theta/2;
     area+=add;mx+=add*(cx+d*cos(mid));my+=add*(cy+d*sin(mid));}
   }
  }
 if(!std::isfinite(area)||std::abs(area)<=1e-18)return false;
 cx=ox+mx/area;cy=oy+my/area;
 return std::isfinite(cx)&&std::isfinite(cy);
}
