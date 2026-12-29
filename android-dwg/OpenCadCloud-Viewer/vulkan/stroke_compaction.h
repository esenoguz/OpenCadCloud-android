#pragma once

#include "stroke_visibility.h"
#include <array>
#include <cstdint>
#include <cstring>
#include <limits>
#include <vector>

namespace stroke_compaction {
using Model = std::array<float, 8>;
static_assert(sizeof(Model) == 32, "Shader transforms contain two vec4 records");

// Call after trim on direct, single-copy strokes. The bounds still start at
// the original model, while the command now starts at the first survivor.
// The caller owns an idle image slice of the mapped model buffer. All offsets
// and capacities count models. Only sliceBase includes the immutable prefix.
template<class Command>
bool compact(Command &cmd, const draw_visibility::Bounds *boxes, uint32_t firstModel,
             const draw_visibility::View &view, const draw_visibility::SampleAxis &x,
             const draw_visibility::SampleAxis &y, const std::vector<Model> &models,
             void *mapped, uint32_t sliceBase, uint32_t capacity, uint32_t &used) {
  // Short spans rarely repay the extra scan. Reserve for the entire span so
  // exhaustion always leaves the original command and scratch area untouched.
  const uint32_t count = cmd.instanceCount;
  if (count < 6 || used > capacity || count > capacity - used) return false;
  if (!mapped || !boxes || cmd.firstInstance < firstModel ||
      uint64_t(cmd.firstInstance) + count > models.size() || sliceBase < models.size())
    return false;
  const uint64_t end = uint64_t(sliceBase) + used + count;
  if (end > UINT32_MAX || end > std::numeric_limits<size_t>::max() / sizeof(Model))
    return false;

  const auto *trimmed = boxes + (cmd.firstInstance - firstModel);
  const auto skip = [&](uint32_t i) {
    const auto &box = trimmed[i];
    return view.outside(box.data()) || stroke_visibility::misses(box, x, y);
  };
  // Both endpoints passed trim. Avoid copying anything for a gap-free draw.
  const uint32_t last = count - 1;
  uint32_t gap = 1;
  while (gap < last && !skip(gap)) ++gap;
  if (gap == last) return false;

  const uint32_t start = used;
  const auto *source = models.data() + cmd.firstInstance;
  auto *output = static_cast<uint8_t *>(mapped);
  const auto copySpan = [&](uint32_t begin, uint32_t stop) {
    if (begin == stop) return;
    const size_t offset = sizeof(Model) * (sliceBase + used);
    std::memcpy(output + offset, source + begin, sizeof(Model) * (stop - begin));
    used += stop - begin;
  };

  // Preserve painter order without splitting the indirect draw.
  copySpan(0, gap);
  uint32_t begin = gap + 1;
  for (uint32_t i = begin; i < last; ++i) {
    if (!skip(i)) continue;
    copySpan(begin, i);
    begin = i + 1;
  }
  copySpan(begin, count);
  cmd.firstInstance = sliceBase + start;
  cmd.instanceCount = used - start;
  return true;
}
} // namespace stroke_compaction
