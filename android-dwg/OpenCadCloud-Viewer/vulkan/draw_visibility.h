#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <vector>
#include <limits>

namespace draw_visibility {

// Adjacent records stay in painter order. At most 16 extra bytes per 32
// records, without duplicating their commands or mapping GPU metadata.
constexpr uint32_t groupSize = 32;
using Bounds = std::array<float, 4>;

// A single-sample fill can only touch a pixel if its projected bounds
// contain a sample center on both axes. Do not use this for strokes,
// stencil pairs, nonstandard sample locations or screen-space markers.
struct SampleAxis {
  double scale, offset, guard;

  SampleAxis(float zoom, float pan, uint32_t size, uint32_t subpixelBits) {
    const double half = size * 0.5;
    scale = zoom * half;
    offset = (1.0 + pan) * half - 0.5;  // pixel centers now lie at integers
    // Allow a rasterizer subpixel and accumulated float rounding in normalized
    // model, camera and viewport transforms. At high zoom the test turns off.
    const double magnitude = 1.0 + std::abs(pan) + 2.0 * std::abs(zoom);
    guard = std::ldexp(1.0, -int(std::min(subpixelBits, 16u))) +
            32.0 * std::numeric_limits<float>::epsilon() * magnitude * half;
  }

  bool misses(float low, float high) const {
    if (!(scale > 0 && guard < 0.5 && low >= -2 && high <= 2 && low <= high))
      return false;
    if ((double(high) - low) * scale >= 1.0) return false;
    return std::ceil(low * scale + offset - guard) > high * scale + offset + guard;
  }
};

struct View {
  float sx, sy, px, py, xGuard, yGuard;

  bool outside(const float *b) const {
    // Compare every edge. Short-circuit branches are unpredictable when
    // placement bounds alternate across opposite sides of the viewport.
    bool rejected = b[2] * sx + px < -xGuard;
    rejected |= b[0] * sx + px > xGuard;
    rejected |= b[3] * sy + py < -yGuard;
    rejected |= b[1] * sy + py > yGuard;
    return rejected;
  }

  bool inside(const Bounds &b) const {
    return b[0] * sx + px >= -xGuard && b[2] * sx + px <= xGuard &&
           b[1] * sy + py >= -yGuard && b[3] * sy + py <= yGuard;
  }
};

template <class Draw>
std::vector<Bounds> groupBounds(const std::vector<Draw> &draws) {
  std::vector<Bounds> result;
  result.reserve((draws.size() + groupSize - 1) / groupSize);
  for (size_t first = 0; first < draws.size(); first += groupSize) {
    Bounds box{INFINITY, INFINITY, -INFINITY, -INFINITY};
    const auto end = std::min(first + groupSize, draws.size());
    for (size_t i = first; i < end; ++i) {
      const auto *b = draws[i].bounds;
      if (!(b[0] <= b[2] && b[1] <= b[3])) {
        // Keep the original per-record test for invalid or unordered bounds.
        box = {-INFINITY, -INFINITY, INFINITY, INFINITY};
        break;
      }
      box[0] = std::min(box[0], b[0]);
      box[1] = std::min(box[1], b[1]);
      box[2] = std::max(box[2], b[2]);
      box[3] = std::max(box[3], b[3]);
    }
    result.push_back(box);
  }
  return result;
}

// Only skip or accept a full group when its envelope proves the decision
// for each record. Do not extend a run across a pipeline or image boundary.
template <class Draw, class Emit>
void visit(const std::vector<Draw> &draws, const std::vector<Bounds> &groups,
           uint32_t begin, uint32_t end, const View &view, Emit emit) {
  while (begin < end) {
    const auto group = begin / groupSize;
    const auto stop = std::min(end, (group + 1) * groupSize);
    if (stop - begin == groupSize) {
      const auto &box = groups[group];
      if (view.outside(box.data())) {
        begin = stop;
        continue;
      }
      if (view.inside(box)) {
        for (; begin < stop; ++begin)
          emit(begin);
        continue;
      }
    }
    for (; begin < stop; ++begin)
      if (!view.outside(draws[begin].bounds))
        emit(begin);
  }
}

} // namespace draw_visibility
