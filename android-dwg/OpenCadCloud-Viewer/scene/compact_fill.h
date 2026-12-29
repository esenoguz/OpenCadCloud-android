#pragma once
#include <cstddef>
#include <cstdint>
#include <cstring>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

// One material per triangle. Copy coordinate bits without float arithmetic.
namespace compact_fill {
constexpr size_t disk = 28, gpu = 36;
inline void pack(void *to, const void *from, size_t triangles) {
  auto *dst = static_cast<uint8_t *>(to);
  auto *src = static_cast<const uint8_t *>(from);
  for (; triangles; --triangles, dst += disk, src += gpu) {
    std::memcpy(dst, src, 12);
    std::memcpy(dst + 12, src + 12, 8);
    std::memcpy(dst + 20, src + 24, 8);
  }
}
inline void expand(void *to, const void *from, size_t triangles) {
  auto *dst = static_cast<uint8_t *>(to);
  auto *src = static_cast<const uint8_t *>(from);
#if defined(__aarch64__)
  // Four 7-word triangles become nine consecutive vector stores. Avoid
  // short interleaved stores to the host-visible Vulkan allocation.
  using Words = uint32x4_t;
  auto load = [](const uint8_t *p) { return vreinterpretq_u32_u8(vld1q_u8(p)); };
  auto write = [](uint8_t *p, Words v) { vst1q_u8(p, vreinterpretq_u8_u32(v)); };
  for (; triangles >= 4; triangles -= 4, dst += gpu*4, src += disk*4) {
    const Words a=load(src), b=load(src+16), c=load(src+32), d=load(src+48);
    const Words e=load(src+64), f=load(src+80), g=load(src+96);
    write(dst, a);
    write(dst+16, __builtin_shufflevector(a,b,4,2,5,6));
    write(dst+32, vsetq_lane_u32(vgetq_lane_u32(a,2), vextq_u32(b,c,2),0));
    write(dst+48, __builtin_shufflevector(c,d,2,3,1,4));
    write(dst+64, __builtin_shufflevector(c,d,5,1,6,7));
    write(dst+80, __builtin_shufflevector(e,e,0,1,2,0));
    write(dst+96, __builtin_shufflevector(e,f,3,4,0,5));
    write(dst+112, vextq_u32(f,g,2));
    write(dst+128, __builtin_shufflevector(f,g,3,6,7,3));
  }
#endif
  for (; triangles; --triangles, dst += gpu, src += disk) {
    std::memcpy(dst, src, 20);
    std::memcpy(dst + 20, src + 8, 4);
    std::memcpy(dst + 24, src + 20, 8);
    std::memcpy(dst + 32, src + 8, 4);
  }
}
}
