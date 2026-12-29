#pragma once
#include "compact_fill.h"
#include <algorithm>
#include <vector>

namespace shared_fill {
constexpr size_t group=32;
constexpr uint32_t uniform=0x80000000u;
// The high offset bit selects one ink for the whole page. Each trapezoid
// always ends in C.x, C.y, D.x, so its successor can read the edge directly.
struct Page { uint32_t offset, trapezoids, strips, edges; };
static_assert(sizeof(Page)==16);
inline uint32_t word(const uint8_t* p) {
  uint32_t x;
  std::memcpy(&x,p,4);
  return x;
}
inline bool same(const uint8_t* a,const uint8_t* b) { return !std::memcmp(a,b,8); }
struct Writer {
  std::vector<Page> pages;
  uint32_t bytes=0;
  uint64_t inkSaved=0, edgeSaved=0;
  size_t encode(void* dest,const void* vertices,size_t n) {
    auto* out=static_cast<uint8_t*>(dest);
    auto* src=static_cast<const uint8_t*>(vertices);
    const auto start=out;
    while(n) {
      const size_t count=std::min(n,group);
      Page page{bytes+uint32_t(out-start),0,0,0};
      const auto ink=word(src+8);
      bool mono=true;
      for(size_t i=1;i<count;++i) if(word(src+i*36+8)!=ink) { mono=false; break; }
      if(mono) {
        page.offset|=uniform;
        std::memcpy(out,&ink,4);
        out+=4;
      }
      for(size_t i=0;i<count;) {
        if(!mono) { std::memcpy(out,src+8,4); out+=4; }
        if(i+1<count && (mono || word(src+8)==word(src+44))) {
          if(same(src+12,src+36) && same(src+24,src+60) &&
             word(src+4)==word(src+16) && word(src+28)==word(src+52)) {
            page.trapezoids|=1u<<i;
            if(i>=2 && (page.trapezoids&(1u<<(i-2))) &&
               same(src,src-48) && same(src+12,src-24)) {
              page.edges|=1u<<i;
              edgeSaved+=12;
            } else {
              std::memcpy(out,src,8);
              std::memcpy(out+8,src+12,4);
              out+=12;
            }
            std::memcpy(out,src+24,8);
            std::memcpy(out+8,src+48,4);
            src+=72; out+=12; i+=2;
            continue;
          }
          if(same(src,src+36) && same(src+24,src+48)) {
            page.strips|=1u<<i;
            std::memcpy(out,src,8);
            std::memcpy(out+8,src+12,8);
            std::memcpy(out+16,src+24,8);
            std::memcpy(out+24,src+60,8);
            src+=72; out+=32; i+=2;
            continue;
          }
        }
        std::memcpy(out,src,8);
        std::memcpy(out+8,src+12,8);
        std::memcpy(out+16,src+24,8);
        src+=36; out+=24; ++i;
      }
      if(mono) inkSaved+=4*(count-1-__builtin_popcount(page.trapezoids|page.strips));
      pages.push_back(page);
      n-=count;
    }
    bytes+=uint32_t(out-start);
    return size_t(out-start);
  }
};

class Reader {
  const uint8_t *payload=nullptr,*index=nullptr;
  Page get(size_t i) const {
    Page p;
    std::memcpy(&p,index+i*sizeof(p),sizeof(p));
    return p;
  }
  static size_t advance(Page p,size_t count) {
    const auto mask=uint32_t((uint64_t(1)<<count)-1);
    const auto strips=__builtin_popcount(p.strips&mask);
    const size_t records=count-strips-__builtin_popcount(p.trapezoids&mask);
    return records*(p.offset&uniform?24:28)+8*strips-12*__builtin_popcount(p.edges&mask);
  }
public:
  bool open(const uint8_t* data,size_t bytes,size_t triangles) {
    const size_t pages=(triangles+group-1)/group;
    if(!data || !triangles || bytes<pages*sizeof(Page)) return false;
    const size_t length=bytes-pages*sizeof(Page);
    payload=data;
    index=data+length;
    size_t cursor=0;
    for(size_t i=0;i<pages;++i) {
      const auto p=get(i);
      const auto mask=p.trapezoids|p.strips;
      const size_t count=std::min(group,triangles-i*group);
      if((p.offset&~uniform)!=cursor || (p.trapezoids&p.strips) || (mask&(mask>>1)) ||
         (mask>>(count-1)) || (p.edges&~(p.trapezoids&(p.trapezoids<<2)))) return false;
      cursor+=advance(p,count)+((p.offset&uniform)?4:0);
    }
    return cursor==length;
  }
  void expand(void* dest,size_t first,size_t n) const {
    auto* out=static_cast<uint8_t*>(dest);
    while(n) {
      const auto p=get(first/group);
      const size_t begin=first%group,end=std::min(group,begin+n);
      const auto mask=p.trapezoids|p.strips;
      size_t i=begin;
      if(i && (mask&(1u<<(i-1)))) --i;
      auto* src=payload+(p.offset&~uniform);
      const bool mono=p.offset&uniform;
      uint32_t ink=0;
      if(mono) { ink=word(src); src+=4; }
      if(i) src+=advance(p,i);
      while(i<end) {
        const auto bit=1u<<i;
        if(!mono) { ink=word(src); src+=4; }
        const bool trap=p.trapezoids&bit;
        const bool linked=p.edges&bit;
        const auto* low=linked ? src-(mono?12:16) : src;
        const auto a=word(low), y=word(low+4), b=word(low+8), v=trap?y:word(low+12);
        if(!linked) src+=trap?12:16;
        const auto c=word(src), z=word(src+4);
        src+=8;
        if(i>=begin) {
          const uint32_t tri[]{a,y,ink,b,v,ink,c,z,ink};
          std::memcpy(out,tri,36); out+=36;
        }
        ++i;
        if(mask&bit) {
          if(i<end) {
            const auto d=word(src);
            if(trap) {
              const uint32_t tri[]{b,y,ink,d,z,ink,c,z,ink};
              std::memcpy(out,tri,36);
            } else {
              const uint32_t tri[]{a,y,ink,c,z,ink,d,word(src+4),ink};
              std::memcpy(out,tri,36);
            }
            out+=36;
          }
          src+=trap?4:8;
          ++i;
        }
      }
      first+=end-begin;
      n-=end-begin;
    }
  }
};
}
