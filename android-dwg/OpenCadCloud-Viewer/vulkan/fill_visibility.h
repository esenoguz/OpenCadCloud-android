#pragma once

#include "draw_visibility.h"
#include "../scene/shared_fill.h"
#include <cassert>
#include <cstring>
#include <new>
#if defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace fill_visibility {
using draw_visibility::Bounds;

// Keep whole triangles. A short tail is still a complete set of primitives.
constexpr uint32_t blockVertices = 96;
constexpr uint32_t maxBlocks = (4 * 1024 * 1024) / sizeof(Bounds);
constexpr uint32_t noIndex = UINT32_MAX;

// Avoid replacing queued frames when a dense preview already runs below
// refresh. Count the expanded workload once at swapchain creation, before
// camera-dependent culling. This is a scheduling hint, never a draw limit.
template<class Draw>
bool densePreview(const std::vector<Draw> &draws) {
  constexpr uint64_t threshold = 16ull * 1024 * 1024;
  uint64_t remaining = threshold;
  for (const auto &d : draws) {
    if (d.level != 1 || d.triangles != 1 || d.stride != 12) continue;
    const auto cost = uint64_t(d.count) * d.instances;
    if (cost >= remaining) return true;
    remaining -= cost;
  }
  return false;
}

inline uint32_t blocksFor(uint32_t count) {
  return count / blockVertices + (count % blockVertices != 0);
}

// Input is the unmodified 12-byte XY/ink stream. The ink bits can be any
// value, including NaNs when interpreted as floats. Never reduce that lane.
inline Bounds localBounds(const uint8_t *src, uint32_t count) {
  Bounds b{INFINITY, INFINITY, -INFINITY, -INFINITY};
  uint32_t i = 0;
#if defined(__aarch64__)
  // Deinterleave four vertices per load during upload on ARM64.
  if (count >= 4 && reinterpret_cast<uintptr_t>(src) % alignof(float) == 0) {
    auto left = vdupq_n_f32(INFINITY), bottom = left;
    auto right = vdupq_n_f32(-INFINITY), top = right;
    for (; i + 4 <= count; i += 4) {
      const auto xyz = vld3q_f32(reinterpret_cast<const float *>(src + 12 * i));
      left = vminq_f32(left, xyz.val[0]);
      bottom = vminq_f32(bottom, xyz.val[1]);
      right = vmaxq_f32(right, xyz.val[0]);
      top = vmaxq_f32(top, xyz.val[1]);
    }
    b = {vminvq_f32(left), vminvq_f32(bottom), vmaxvq_f32(right), vmaxvq_f32(top)};
  }
#endif
  for (; i < count; ++i) {
    float xy[2];
    std::memcpy(xy, src + 12 * i, sizeof(xy));
    if (!std::isfinite(xy[0]) || !std::isfinite(xy[1])) return {NAN, NAN, NAN, NAN};
    b[0] = std::min(b[0], xy[0]);
    b[1] = std::min(b[1], xy[1]);
    b[2] = std::max(b[2], xy[0]);
    b[3] = std::max(b[3], xy[1]);
  }
  return b;
}

// The two independent intervals enclose all four transformed corners,
// including reflected and sheared placements.
inline Bounds transformed(const Bounds &b, const float *m) {
  const float x0 = b[0] * m[0], x1 = b[2] * m[0];
  const float y0 = b[1] * m[2], y1 = b[3] * m[2];
  const float u0 = b[0] * m[1], u1 = b[2] * m[1];
  const float v0 = b[1] * m[3], v1 = b[3] * m[3];
  return {std::min(x0, x1) + std::min(y0, y1) + m[4],
          std::min(u0, u1) + std::min(v0, v1) + m[5],
          std::max(x0, x1) + std::max(y0, y1) + m[4],
          std::max(u0, u1) + std::max(v0, v1) + m[5]};
}

struct Coverage {
  const draw_visibility::View &view;
  const draw_visibility::SampleAxis &x, &y;

  bool misses(const Bounds &b) const {
    return view.outside(b.data()) || x.misses(b[0], b[2]) || y.misses(b[1], b[3]);
  }
};

class Index {
  std::vector<Bounds> boxes;

public:
  // Optional CPU data only. Do not compete with mandatory render buffers.
  bool reserve(uint32_t blocks) {
    if (blocks < 1024 * 1024 / blockVertices) return false;
    try {
      boxes.reserve(std::min(blocks, maxBlocks));
    } catch (const std::bad_alloc &) {
      return false;
    }
    return true;
  }

  // The caller has checked the byte ranges, layout and normalized transforms.
  // Scan a repeated mesh once, storing a separate envelope per placement.
  uint32_t add(const uint8_t *src, uint32_t count, const float *models, uint32_t instances, bool compact = false,
               const shared_fill::Reader* shared=nullptr, uint32_t first=0) {
    const uint32_t blocks = blocksFor(count);
    const uint64_t needed = uint64_t(blocks) * instances;
    const uint32_t base = uint32_t(boxes.size());
    if (!src || !models || !instances || blocks == 0 || count % 3 ||
        needed > maxBlocks - base || needed > boxes.capacity() - base)
      return noIndex;
    for (uint32_t i = 0; i < instances; ++i)
      if (models[8 * i + 6] != 0.f) return noIndex;
    boxes.resize(base + needed);
    for (uint32_t j = 0; j < blocks; ++j) {
      const uint32_t start = j * blockVertices;
      const auto n = std::min(count - start, blockVertices);
      alignas(16) uint8_t scratch[blockVertices * 12];
      if (shared) shared->expand(scratch,(first+start)/3,n/3);
      else if (compact) compact_fill::expand(scratch, src + start / 3 * compact_fill::disk, n / 3);
      const Bounds b = localBounds(compact ? scratch : src + 12ull * start, n);
      // Stay inside the existing sample-center error bound. Invalid input
      // cancels the entire draw's index, including any preceding blocks.
      if (!(b[0] >= -2 && b[1] >= -2 && b[2] <= 2 && b[3] <= 2)) {
        boxes.resize(base);
        return noIndex;
      }
      for (uint32_t i = 0; i < instances; ++i)
        boxes[base + i * blocks + j] = transformed(b, models + 8 * i);
    }
    return base;
  }

  // Emit at most one contiguous range per instance. Use only slots already
  // freed inside this run. The last slot always fits the unmodified suffix.
  template<class Command, class Emit>
  void emit(uint32_t base, Command original, const Coverage &coverage,
            uint32_t slots, Emit write) const {
    assert(slots > 0 && base != noIndex);
    const uint32_t blocks = blocksFor(original.vertexCount);
    for (uint32_t i = 0; i < original.instanceCount; ++i) {
      const auto *b = boxes.data() + base + i * blocks;
      uint32_t first = 0, end = blocks;
      while (first < end && coverage.misses(b[first])) ++first;
      if (first == end) continue;
      Command cmd = original;
      cmd.firstInstance += i;
      if (slots == 1 && i + 1 < original.instanceCount) {
        // With one slot left the interior must stay contiguous. Only
        // trim trailing placements whose every block misses the view.
        uint32_t stop = original.instanceCount;
        while (stop > i + 1) {
          const auto *tail = boxes.data() + base + (stop - 1) * blocks;
          uint32_t j = 0;
          while (j < blocks && coverage.misses(tail[j])) ++j;
          if (j != blocks) break;
          --stop;
        }
        cmd.instanceCount = stop - i;
        write(cmd);
        return;
      }
      while (end > first + 1 && coverage.misses(b[end - 1])) --end;
      cmd.instanceCount = 1;
      cmd.firstVertex += first * blockVertices;
      cmd.vertexCount = std::min(end * blockVertices, original.vertexCount) - first * blockVertices;
      write(cmd);
      --slots;
    }
  }
};
} // namespace fill_visibility
