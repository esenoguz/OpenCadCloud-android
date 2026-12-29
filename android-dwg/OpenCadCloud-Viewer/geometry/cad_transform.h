#pragma once
#include "cad_projection.h"
#include "../../OpenCadCloud-core/geometry.h"
// Preserve 3D affine coordinates until the final world-XY projection.
// First six fields retain the existing 2D initializer convention.
struct Mat {double a=1,b=0,c=0,d=1,x=0,y=0,e=0,f=0,g=0,h=0,i=1,z=0;};
inline CadVector transform(Mat m,CadVector p){return {m.a*p.x+m.c*p.y+m.e*p.z+m.x,m.b*p.x+m.d*p.y+m.f*p.z+m.y,m.g*p.x+m.h*p.y+m.i*p.z+m.z};}
inline Mat mul(Mat p,Mat q){
 const auto linear = opencadcloud::core::multiply(
     {p.a,p.b,p.g, p.c,p.d,p.h, p.e,p.f,p.i},
     {q.a,q.b,q.g, q.c,q.d,q.h, q.e,q.f,q.i});
 const auto t = transform(p,{q.x,q.y,q.z});
 return {linear[0],linear[1],linear[3],linear[4],t.x,t.y,
         linear[6],linear[7],linear[2],linear[5],linear[8],t.z};
}
inline Mat basis(CadVector x,CadVector y,CadVector z,CadVector origin={0,0,0}){
 return {x.x,x.y,y.x,y.y,origin.x,origin.y,z.x,z.y,x.z,y.z,z.z,origin.z};
}
