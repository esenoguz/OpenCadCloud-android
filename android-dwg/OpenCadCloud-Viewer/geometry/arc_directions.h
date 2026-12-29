#pragma once
#include <cmath>
#include <cstdint>
#include <cstring>
#include <vector>
#include "../../OpenCadCloud-core/geometry.h"

// Only unit directions are shared. Neither the world transform nor any
// entity-specific geometry enters this bounded, per-decode cache.
class ArcDirections {
 public:
  struct Point { double x,y; };
 private:
  struct Entry {
    uint64_t start=0, sweep=0;
    std::vector<Point> points;
  };
  std::vector<Entry> slots;
  static uint64_t bits(double d) {
    uint64_t value;
    std::memcpy(&value,&d,8);
    return value;
  }
 public:
  // The caller consumes the result before looking up the next curve.
  const Point* lookup(double a,double sweep,int n) {
    if(n<8 || n>180)return nullptr;
    if(slots.empty())slots.resize(1024);
    const auto start=bits(a),delta=bits(sweep);
    const uint64_t h=start*0x9e3779b97f4a7c15ULL+delta*0xc4ceb9fe1a85ec53ULL+n;
    auto& slot=slots[(h^(h>>32)^(h>>16))&1023];
    if(slot.start!=start || slot.sweep!=delta || slot.points.size()!=size_t(n)){
      slot.points.resize(n);
      slot.start=start;
      slot.sweep=delta;
      const opencadcloud::core::ArcSamples samples(a, sweep, n, n);
      for(int i=1;i<=n;++i){
        const double t=samples.angle(i);
        slot.points[i-1]={std::cos(t),std::sin(t)};
      }
    }
    return slot.points.data();
  }
};
