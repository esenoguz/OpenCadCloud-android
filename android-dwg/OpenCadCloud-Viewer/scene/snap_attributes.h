#pragma once
#include <array>
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <ostream>
#include <vector>

// XYZ8/9: contiguous double XY, then one unsigned id per point, then
// (kind/material, raw elevation) records. Curves retain their original layout.
class SnapAttributes {
  using Entry = std::array<uint32_t,3>;
  static_assert(sizeof(Entry)==12);
  std::vector<Entry> table;
  std::vector<uint16_t> ids;
public:
  // The low 25 bits address four-byte units. The high seven encode the
  // two suffix lengths as 9*x + y. Each page begins with one complete XY.
  std::vector<uint32_t> pages;
  static unsigned suffix(uint64_t diff) {
    return diff ? 8u-unsigned(__builtin_clzll(diff))/8 : 0;
  }
  static uint64_t bits(double v) {
    uint64_t b;
    std::memcpy(&b,&v,8);
    return b;
  }
  template<class Points>
  bool plan(const Points& points,double cx,double cy,double scale) {
    pages.reserve((points.size()+31)/32);
    size_t bytes=0;
    for(size_t i=0;i<points.size();i+=32) {
      const auto n=std::min<size_t>(32,points.size()-i);
      const auto x=bits((points[i].x-cx)/scale), y=bits((points[i].y-cy)/scale);
      uint64_t dx=0,dy=0;
      for(size_t j=1;j<n;++j) {
        dx|=x^bits((points[i+j].x-cx)/scale);
        dy|=y^bits((points[i+j].y-cy)/scale);
      }
      const auto a=suffix(dx), b=suffix(dy);
      pages.push_back(uint32_t(bytes/4)|((a*9+b)<<25));
      bytes+=16+(((n-1)*(a+b)+3)&~size_t(3));
    }
    if(bytes+pages.size()*4>=points.size()*16) pages.clear();
    return !pages.empty();
  }
  template<class Points>
  void writePages(std::ostream& out,const Points& points,double cx,double cy,double scale) const {
    out.write(reinterpret_cast<const char*>(pages.data()),pages.size()*4);
    std::array<unsigned char,32768+16> batch;
    size_t used=0;
    for(size_t i=0;i<points.size();i+=32) {
      if(used+512>32768) {
        out.write(reinterpret_cast<const char*>(batch.data()),used);
        used=0;
      }
      const auto code=pages[i/32]>>25;
      const auto n=std::min<size_t>(32,points.size()-i);
      for(size_t j=0;j<n;++j) {
        const auto x=bits((points[i+j].x-cx)/scale),y=bits((points[i+j].y-cy)/scale);
        std::memcpy(batch.data()+used,&x,8);
        used+=j?code/9:8;
        std::memcpy(batch.data()+used,&y,8);
        used+=j?code%9:8;
      }
      while(used%4) batch[used++]=0;
    }
    if(used) out.write(reinterpret_cast<const char*>(batch.data()),used);
  }
  template<class Points> bool prepare(const Points& points) {
    const auto n=points.size();
    if(n<64) return false;
    size_t capacity=128;
    while(capacity<2*n && capacity<131072) capacity*=2;
    std::vector<uint32_t> slots(capacity,0);
    ids.resize(n);
    for(size_t i=0;i<n;++i) {
      const auto& p=points[i];
      Entry key{uint32_t(p.kind),0,0};
      std::memcpy(key.data()+1,&p.z,8);
      uint32_t hash=(key[0]*0x9e3779b9u ^ key[1])*0x85ebca6bu ^ key[2];
      hash=(hash^(hash>>16))*0x7feb352du;
      size_t slot=(hash^(hash>>15))&(capacity-1);
      unsigned probes=0;
      while(slots[slot] && table[slots[slot]-1]!=key) {
        if(++probes>64) return false;
        slot=(slot+1)&(capacity-1);
      }
      if(!slots[slot]) {
        if(table.size()==65536) return false;
        table.push_back(key);
        slots[slot]=uint32_t(table.size());
      }
      ids[i]=uint16_t(slots[slot]-1);
    }
    // Include the dictionary count and padding in the comparison.
    return 4+((n*(table.size()<=256?1:2)+3)&~size_t(3))+table.size()*12<n*12;
  }

  template<class Points>
  void write(std::ostream& out,const Points& points,double cx,double cy,double scale) {
    const uint32_t entries=uint32_t(table.size());
    out.write(reinterpret_cast<const char*>(&entries),4);
    if(!pages.empty()) writePages(out,points,cx,cy,scale);
    else {
      std::array<double,2048> xy;
      size_t used=0;
      for(const auto& p:points) {
        xy[used++]=(p.x-cx)/scale;
        xy[used++]=(p.y-cy)/scale;
        if(used==xy.size()) {
          out.write(reinterpret_cast<const char*>(xy.data()),sizeof(xy));
          used=0;
        }
      }
      if(used) out.write(reinterpret_cast<const char*>(xy.data()),used*8);
    }
    auto* bytes=reinterpret_cast<unsigned char*>(ids.data());
    if(entries<=256)
      for(size_t i=0;i<ids.size();++i) bytes[i]=static_cast<unsigned char>(ids[i]);
    const size_t length=ids.size()*(entries<=256?1:2);
    out.write(reinterpret_cast<const char*>(bytes),length);
    out.write("\0\0\0",(4-length%4)%4);
    out.write(reinterpret_cast<const char*>(table.data()),table.size()*sizeof(Entry));
  }
};
