#pragma once
#include <vector>
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <cstddef>

// A segment always has identical ink at both ends. Keep x,y,ink,u,v
// verbatim and restore the last word only at the point of use.
namespace compact_line {
constexpr size_t disk=20, gpu=24;
inline void pack(void* dst,const void* src,size_t pairs) {
  auto* out=static_cast<char*>(dst);
  auto* in=static_cast<const char*>(src);
  for(size_t i=0;i<pairs;++i) std::memcpy(out+i*disk,in+i*gpu,disk);
}
inline void expand(void* dst,const void* src,size_t pairs) {
  auto* out=static_cast<char*>(dst);
  auto* in=static_cast<const char*>(src);
  for(size_t i=0;i<pairs;++i) {
    std::memcpy(out+i*gpu,in+i*disk,disk);
    std::memcpy(out+i*gpu+disk,in+i*disk+8,4);
  }
}

// Each group restarts with a literal (start XY, ink, end XY).
// If the start and ink repeat the previous end and ink, store only the end.
struct Page { uint32_t offset, links, fixedX, fixedY; };
static_assert(sizeof(Page)==16);
struct Writer {
  std::vector<Page> pages;
  uint32_t count=0, bytes=0;
  size_t encode(void* dest,const void* vertices,size_t n) {
    auto* out=static_cast<uint8_t*>(dest);
    auto* in=static_cast<const uint8_t*>(vertices);
    const auto start=out;
    for(size_t i=0;i<n;++i,in+=gpu,++count) {
      if(!(count%32)) pages.push_back({bytes+uint32_t(out-start),0,0,0});
      // Also restart at flush boundaries, which need not be spatially adjacent.
      if(i && count%32 && !std::memcmp(in-12,in,12)) {
        pages.back().links|=1u<<(count%32);
      } else {
        std::memcpy(out,in,12);
        out+=12;
      }
      if(!std::memcmp(in,in+12,4)) {
        pages.back().fixedX|=1u<<(count%32);
        std::memcpy(out,in+16,4);
        out+=4;
      } else if(!std::memcmp(in+4,in+16,4)) {
        pages.back().fixedY|=1u<<(count%32);
        std::memcpy(out,in+12,4);
        out+=4;
      } else {
        std::memcpy(out,in+12,8);
        out+=8;
      }
    }
    bytes+=uint32_t(out-start);
    return size_t(out-start);
  }
};

struct Reader {
  const uint8_t *data=nullptr,*index=nullptr;
  uint32_t count=0;
  size_t bytes=0;
  Page page(size_t i) const {
    Page p;
    std::memcpy(&p,index+i*sizeof(p),sizeof(p));
    return p;
  }
  static size_t skip(Page p,size_t i) {
    const auto mask=uint32_t((uint64_t(1)<<i)-1);
    return i*disk-12*__builtin_popcount(p.links&mask)-4*__builtin_popcount((p.fixedX|p.fixedY)&mask);
  }
  // Pick calls validate only touched pages. Upload validates the entire index once.
  bool open(const void* src,size_t size,size_t first=0,size_t n=0) {
    if(!src || size<4 || size>INT32_MAX) return false;
    data=static_cast<const uint8_t*>(src);
    bytes=size;
    std::memcpy(&count,data+size-4,4);
    if(!count || count>INT32_MAX/gpu || first>count || n>count-first) return false;
    const size_t pages=(count+31)/32;
    if(size<pages*16+4) return false;
    const size_t length=size-pages*16-4;
    index=data+length;
    const size_t last=n?(first+n+31)/32:pages;
    size_t cursor=first<32?0:page(first/32).offset;
    for(size_t i=first/32;i<last;++i) {
      const auto p=page(i);
      const size_t m=std::min<size_t>(32,count-i*32);
      if(p.offset!=cursor || (p.links&1) || (p.fixedX&p.fixedY) || (uint64_t(p.links|p.fixedX|p.fixedY)>>m)) return false;
      cursor+=skip(p,m);
    }
    return cursor<=length && (last==pages?cursor==length:cursor==page(last).offset);
  }
  static size_t literal(uint32_t links,size_t i) {
    return 31-__builtin_clz(~links & uint32_t((uint64_t(2)<<i)-1));
  }
  template<class Use> void inks(size_t first,size_t n,Use use) const {
    while(n) {
      const auto p=page(first/32);
      const size_t start=first%32,m=std::min(n,32-start);
      size_t i=literal(p.links,start);
      auto* s=data+p.offset+skip(p,i);
      while(i<start+m) {
        if(!(p.links&(1u<<i))) {
          if(!use(s)) return;
          s+=12;
        }
        s+=((p.fixedX|p.fixedY)&(1u<<i))?4:8; ++i;
      }
      first+=m; n-=m;
    }
  }
  void decode(void* dest,size_t first,size_t n) const {
    auto* out=static_cast<uint8_t*>(dest);
    while(n) {
      const auto p=page(first/32);
      const size_t start=first%32,m=std::min(n,32-start);
      if(!(p.links|p.fixedX|p.fixedY)) {
        expand(out,data+p.offset+start*disk,m);
        out+=gpu*m;
      } else {
        const size_t begin=start?literal(p.links,start):0;
        auto* s=data+p.offset+(begin?skip(p,begin):0);
        uint32_t x=0,y=0,ink=0;
        for(size_t j=begin;j<start+m;++j) {
          const uint32_t bit=1u<<j;
          if(!(p.links&bit)) {
            std::memcpy(&x,s,4); std::memcpy(&y,s+4,4); std::memcpy(&ink,s+8,4);
            s+=12;
          }
          const auto a=x,b=y;
          if(!(p.fixedX&bit)) { std::memcpy(&x,s,4); s+=4; }
          if(!(p.fixedY&bit)) { std::memcpy(&y,s,4); s+=4; }
          if(j>=start) {
            const uint32_t pair[]{a,b,ink,x,y,ink};
            std::memcpy(out,pair,gpu);
            out+=gpu;
          }
        }
      }
      first+=m; n-=m;
    }
  }
};
}
