#pragma once
#include <cstdint>
#include <cstring>
#include <cmath>
#include "../scene/compact_line.h"
#include <thread>
#include <vector>
#include <system_error>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

// LOD 0/1 already use multiples of 1/512 or 1/4096. Only use the
// compact representation after proving every coordinate is on that grid.
namespace preview_grid {
inline bool exact(const void* src, size_t bytes) {
  if (!src || !bytes || bytes%12) return false;
  const auto *p=static_cast<const char*>(src);
  size_t i=0;
#if defined(__aarch64__)
  uint32x4_t valid=vdupq_n_u32(UINT32_MAX);
  for(;i+48<=bytes;i+=48) {
    const auto words=vld3q_u32(reinterpret_cast<const uint32_t*>(p+i));
    for(unsigned j=0;j<2;j++) {
      const auto v=vreinterpretq_f32_u32(words.val[j]);
      const auto grid=vcvtq_n_s32_f32(v,12);
      const auto back=vcvtq_n_f32_s32(vmovl_s16(vqmovn_s32(grid)),12);
      valid=vandq_u32(valid,vceqq_f32(v,back));
    }
  }
  if(!vminvq_u32(valid)) return false;
#endif
  for(;i<bytes;i+=12) {
    float v[2];
    std::memcpy(v,p+i,8);
    for(float coordinate : v) {
      const float scaled=coordinate*4096.f;
      if(!(scaled>=-32768 && scaled<=32767 && scaled==std::trunc(scaled))) return false;
    }
  }
  return true;
}

// Input buffers are pinned by the calling JNI frame. Workers only read their
// ranges and update disjoint, single-use entries in the eligibility table.
struct Range { const void* data; size_t bytes; uint32_t index; const compact_line::Reader* lines=nullptr; size_t first=0; };
inline void pack(void*,const void*,size_t);
inline bool pairedPreview(void* dest,const compact_line::Reader& lines,size_t first,size_t bytes) {
  if (!bytes || bytes%24) return false;
  alignas(16) char scratch[256*24];
  for(size_t i=0;i<bytes;i+=sizeof(scratch)) {
    const size_t n=bytes-i<sizeof(scratch)?bytes-i:sizeof(scratch);
    lines.decode(scratch,first+i/24,n/24);
    if(dest) pack(static_cast<char*>(dest)+i/12*8,scratch,n);
    else if(!exact(scratch,n)) return false;
  }
  return true;
}
inline void check(const std::vector<Range>& ranges, std::vector<uint8_t>& eligible) {
  auto scan = [&](size_t first, size_t end) {
    for (size_t i=first;i<end;++i) {
      const auto& r=ranges[i];
      eligible[r.index]=r.lines ? pairedPreview(nullptr,*r.lines,r.first,r.bytes) : exact(r.data,r.bytes);
    }
  };
  size_t total=0;
  for (auto& r:ranges) total+=r.bytes;
  if (ranges.size()<2 || total<(16u<<20) || std::thread::hardware_concurrency()<4)
    return scan(0,ranges.size());
  size_t split=0, bytes=0;
  while (bytes<total/2) bytes+=ranges[split++].bytes;
  std::thread worker;
  try { worker=std::thread(scan,0,split); }
  catch (const std::system_error&) { return scan(0,ranges.size()); }
  scan(split,ranges.size());
  worker.join();
}
inline void pack(void *dest,const void *src,size_t bytes) {
  const auto *p=static_cast<const char*>(src);
  auto *out=static_cast<char*>(dest);
  size_t i=0;
#if defined(__aarch64__) && __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
  for(;i+48<=bytes;i+=48,out+=32) {
    const auto words=vld3q_u32(reinterpret_cast<const uint32_t*>(p+i));
    const auto x=vcvtq_n_s32_f32(vreinterpretq_f32_u32(words.val[0]),12);
    const auto y=vcvtq_n_s32_f32(vreinterpretq_f32_u32(words.val[1]),12);
    const auto xy=vsliq_n_u32(vreinterpretq_u32_s32(x),vreinterpretq_u32_s32(y),16);
    uint32x4x2_t packed{{xy,words.val[2]}};
    vst2q_u32(reinterpret_cast<uint32_t*>(out),packed);
  }
#endif
  for(;i<bytes;i+=12,out+=8) {
    float v[2];
    std::memcpy(v,p+i,8);
    const int16_t xy[]={int16_t(v[0]*4096.f),int16_t(v[1]*4096.f)};
    std::memcpy(out,xy,4);
    std::memcpy(out+4,p+i+8,4);
  }
}
}
