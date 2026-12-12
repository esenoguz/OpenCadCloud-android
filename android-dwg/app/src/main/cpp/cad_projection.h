#pragma once
#include <cmath>
#include <stdexcept>
struct CadVector {double x,y,z;};
inline CadVector cross(CadVector a,CadVector b){return {a.y*b.z-a.z*b.y,a.z*b.x-a.x*b.z,a.x*b.y-a.y*b.x};}
inline CadVector normalized(CadVector a){double n=std::hypot(std::hypot(a.x,a.y),a.z);if(!std::isfinite(n)||n<1e-15)throw std::runtime_error("Invalid CAD extrusion");return {a.x/n,a.y/n,a.z/n};}
struct CadAxes {CadVector x,y,z;};
// AutoCAD arbitrary-axis convention; project OCS geometry onto world XY.
inline CadAxes cadAxes(CadVector normal){
 auto z=normalized(normal);
 auto x=normalized(cross(std::abs(z.x)<1.0/64&&std::abs(z.y)<1.0/64?CadVector{0,1,0}:CadVector{0,0,1},z));
 return {x,cross(z,x),z};
}
