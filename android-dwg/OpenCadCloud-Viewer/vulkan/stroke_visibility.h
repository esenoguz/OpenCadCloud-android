#pragma once

#include "fill_visibility.h"

namespace stroke_visibility {
using draw_visibility::Bounds;
using draw_visibility::SampleAxis;

// Vulkan permits alternatives to the ideal diamond-exit rule. Enable the
// fine test only on the rasterizer and driver checked by GPU readback.
// An unknown driver, including a driver update, keeps the original draws.
inline bool verifiedRasterizer(uint32_t vendor, uint32_t device, uint32_t driver,
                               uint32_t bits) {
  constexpr uint32_t arm = 0x13b5;
  constexpr uint32_t maliG615 = 0xb8a31030;
  constexpr uint32_t testedDriver = 0x0b001000;
  return vendor == arm && device == maliG615 && driver == testedDriver && bits == 8;
}

// Pixel centers are at integer coordinates. The diagonals that bound
// Bresenham diamonds are half-integers in both x+y and x-y. If neither
// interval reaches a boundary, no segment inside the box exits a diamond.
// A conventional square pixel bound is insufficient, even for tiny text.
inline bool insideCell(double low, double high) {
  if (!(low <= high && high - low < 1.0)) return false;
  const double bottom = std::floor(low + .5) - .5;
  return low > bottom && high < bottom + 1.0;
}

inline bool misses(const Bounds &b, const SampleAxis &x, const SampleAxis &y) {
  const double width = (double(b[2]) - b[0]) * x.scale;
  const double height = (double(b[3]) - b[1]) * y.scale;
  const double margin = x.guard + y.guard;
  if (!(width >= 0 && height >= 0 && width + height + 2 * margin < 1.0)) return false;
  const double left = b[0] * x.scale + x.offset;
  const double bottom = b[1] * y.scale + y.offset;
  const double right = b[2] * x.scale + x.offset;
  const double top = b[3] * y.scale + y.offset;
  return insideCell(left + bottom - margin, right + top + margin) &&
         insideCell(left - top - margin, right - bottom + margin);
}

// Direct draws address consecutive models by firstInstance. Trim only
// empty ends, so a disjoint set of survivors never needs extra commands.
template<class Command>
bool trim(Command &cmd, const Bounds *boxes, const draw_visibility::View &view,
          const SampleAxis &x, const SampleAxis &y) {
  const auto skip = [&](uint32_t i) {
    return view.outside(boxes[i].data()) || misses(boxes[i], x, y);
  };
  uint32_t begin = 0, end = cmd.instanceCount;
  while (begin < end && skip(begin)) ++begin;
  if (begin == end) return false;
  while (end > begin + 1 && skip(end - 1)) --end;
  cmd.firstInstance += begin;
  cmd.instanceCount = end - begin;
  return true;
}
} // namespace stroke_visibility
