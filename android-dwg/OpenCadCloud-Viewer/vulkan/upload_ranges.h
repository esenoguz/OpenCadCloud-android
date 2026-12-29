#pragma once

#include <algorithm>
#include <cstdint>
#include <stdexcept>
#include <vector>

namespace upload_ranges {

// Half-open byte offsets [start, end) in a single vertex buffer.
struct Range {
  uint32_t start, end;
};

// Return the bytes outside all requested ranges, ordered by source offset.
inline std::vector<Range> gaps(uint32_t total, std::vector<Range> needed) {
  for (const auto &range : needed) {
    if (range.start > range.end || range.end > total)
      throw std::invalid_argument("Upload range outside buffer");
  }
  std::sort(needed.begin(), needed.end(),
            [](Range a, Range b) { return a.start < b.start; });

  std::vector<Range> result;
  uint32_t cursor = 0;
  for (const auto &range : needed) {
    // Empty requests must not split a gap. Overlapping or adjacent requests
    // extend the covered prefix without producing another gap.
    if (range.start == range.end)
      continue;
    if (cursor < range.start)
      result.push_back({cursor, range.start});
    cursor = std::max(cursor, range.end);
  }
  if (cursor < total)
    result.push_back({cursor, total});
  return result;
}

} // namespace upload_ranges
