#pragma once
#include "cad_projection.h"
// Preserve 3D affine coordinates until the final world-XY projection.
// First six fields retain the existing 2D initializer convention.
struct Mat {double a=1,b=0,c=0,d=1,x=0,y=0,e=0,f=0,g=0,h=0,i=1,z=0;};
inline CadVector transform(Mat m,CadVector p){return {m.a*p.x+m.c*p.y+m.e*p.z+m.x,m.b*p.x+m.d*p.y+m.f*p.z+m.y,m.g*p.x+m.h*p.y+m.i*p.z+m.z};}
inline Mat mul(Mat p,Mat q){
 Mat m;
 m.a=p.a*q.a+p.c*q.b+p.e*q.g;m.b=p.b*q.a+p.d*q.b+p.f*q.g;
 m.c=p.a*q.c+p.c*q.d+p.e*q.h;m.d=p.b*q.c+p.d*q.d+p.f*q.h;
 m.e=p.a*q.e+p.c*q.f+p.e*q.i;m.f=p.b*q.e+p.d*q.f+p.f*q.i;
 m.g=p.g*q.a+p.h*q.b+p.i*q.g;m.h=p.g*q.c+p.h*q.d+p.i*q.h;m.i=p.g*q.e+p.h*q.f+p.i*q.i;
 auto t=transform(p,{q.x,q.y,q.z});m.x=t.x;m.y=t.y;m.z=t.z;return m;
}
inline Mat basis(CadVector x,CadVector y,CadVector z,CadVector origin={0,0,0}){
 return {x.x,x.y,y.x,y.y,origin.x,origin.y,z.x,z.y,x.z,y.z,z.z,origin.z};
}
