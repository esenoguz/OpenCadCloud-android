#pragma once
#include <cmath>
#include <algorithm>
#include <cstdint>
#include <vector>

namespace motion {
// The first timestamps can arrive several images into a gesture. Seed
// large scenes from potential vertex savings, then use measured GPU cost.
constexpr bool initialReduction(uint64_t saved) {
  return saved >= 1024 * 1024;
}
constexpr bool updateReduction(bool current, unsigned samples, double ms) {
  if (samples >= 3 && ms > 12.0) return true;
  if (samples && ms < 7.5) return false;
  return current;
}
struct Vertex {
  float x, y;
  uint32_t color;
};
static_assert(sizeof(Vertex)==12);

// Reduce only connected, single-colour chains. Testing each intermediate
// point against the finite chord bounds the error of the entire polyline.
inline bool fits(const Vertex *v, int n, double tolerance2, double& worst2) {
  const double x=v[0].x,y=v[0].y;
  const double dx=v[n-1].x-x,dy=v[n-1].y-y;
  const double len=dx*dx+dy*dy;
  if (!(len>0)) return false;
  double prev=0, peak=0;
  for(int k=1;k<n-1;k+=2){
    double u=v[k].x-x,w=v[k].y-y;
    double s=u*dx+w*dy, cross=u*dy-w*dx;
    if(!(s>=prev && s<=len && cross*cross<=tolerance2*len))return false;
    peak=std::max(peak,cross*cross);
    prev=s;
  }
  if(peak>worst2*len)worst2=peak/len;
  return true;
}
inline double simplify(const Vertex *v, int count, double tolerance,
                     std::vector<Vertex>& out) {
  double worst2=0;
  while(count>0){
    int n=2;
    while(n<count && n<32 && v[n-1].x==v[n].x && v[n-1].y==v[n].y &&
          v[n-1].color==v[0].color && v[n].color==v[0].color && v[n+1].color==v[0].color)
      n+=2;
    while(n>2 && !fits(v,n,tolerance*tolerance,worst2))n=(n/4)*2;
    out.push_back(v[0]);
    out.push_back(v[n-1]);
    v+=n;
    count-=n;
  }
  return worst2;
}


// Largest eigenvalue of M^T M bounds squared displacement under any
// rotation, reflection, shear or nonuniform scale. Translation cancels.
inline double stretch2(const float* m){
  const double a=m[0], b=m[1], c=m[2], d=m[3];
  const double u=a*a+b*b,v=c*c+d*d,w=a*c+b*d;
  return .5*(u+v+std::sqrt((u-v)*(u-v)+4*w*w));
}
// Low 20 bits hold the reduced vertex count (<= 3/4 of the 1M pool).
// High 12 bits encode the safe pixels per world unit, rounded down in
// steps of eight. Use the same layout in cull.comp and CPU compaction.
constexpr uint32_t mask=(1u<<20)-1;
inline uint32_t encode(uint32_t count,double worldError2){
  if(!count || count>mask || !(worldError2>=0) || !std::isfinite(worldError2))return 0;
  const auto steps=worldError2==0?4095u:
      uint32_t(std::min(4095.0,0.45/(8*std::sqrt(worldError2))));
  return steps ? (steps<<20)|count : 0;
}
inline bool eligible(uint32_t packed,float pixels){
  return packed && pixels>0 && pixels<=float(packed>>20)*8.f;
}
}
