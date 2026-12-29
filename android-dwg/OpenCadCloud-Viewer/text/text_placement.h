#pragma once
#include "geometry/cad_transform.h"
#include <array>
#include <cmath>
#include <cstdint>
// Existing text alignment/fit/oblique/mirror transform, separated from decoder
// lookup so ACadSharp and the current adapter use the same placement rules.
inline Mat cadTextPlacement(Mat parent,const std::array<double,4>& p,double x,double y,double height,double angle,double width,int ha,int va,double fitSpan,double oblique,uint16_t generation){
 double dx=(ha==1||ha==4)?-(p[0]+p[2])/2:ha==2?-p[2]:0;
 double dy=va==1?-p[1]:va==2?-(p[1]+p[3])/2:va==3?-p[3]:0;
 if(ha==4)dy=-(p[1]+p[3])/2;
 double scaleX=height*width,scaleY=height;
 if((ha==3||ha==5)&&fitSpan>0&&p[2]>p[0]){scaleX=fitSpan/(p[2]-p[0]);dx=-p[0];if(ha==3)scaleY=scaleX;}
 double c=cos(angle),s=sin(angle);Mat t{scaleX*c,scaleX*s,-scaleY*s,scaleY*c,x,y};
 if(std::isfinite(oblique)&&std::abs(oblique)<1.5)t=mul(t,Mat{1,0,tan(oblique),1,0,0});
 if(generation&2)t=mul(t,Mat{-1,0,0,1,0,0});if(generation&4)t=mul(t,Mat{1,0,0,-1,0,0});
 t.x+=t.a*dx+t.c*dy;t.y+=t.b*dx+t.d*dy;return mul(parent,t);
}
