#include "vulkan/upload_ranges.h"
#include <cassert>
#include <utility>

using upload_ranges::Range;

static void check(uint32_t total, std::vector<Range> needed, const std::vector<Range> &expected) {
  const auto actual = upload_ranges::gaps(total, std::move(needed));
  assert(actual.size() == expected.size());
  for (size_t i = 0; i < expected.size(); ++i) {
    assert(actual[i].start == expected[i].start);
    assert(actual[i].end == expected[i].end);
  }
}

static void reject(uint32_t total, std::vector<Range> needed) {
  try {
    upload_ranges::gaps(total, std::move(needed));
    assert(false && "Expected invalid upload range");
  } catch (const std::invalid_argument &) {
  }
}

int main() {
  check(0, {}, {});
  check(0, {{0, 0}}, {});
  check(32, {}, {{0, 32}});
  check(32, {{0, 0}, {13, 13}, {32, 32}}, {{0, 32}});
  check(32, {{0, 32}}, {});
  check(32, {{16, 32}, {0, 16}}, {});
  check(32, {{16, 24}, {4, 9}, {26, 30}}, {{0, 4}, {9, 16}, {24, 26}, {30, 32}});
  check(32, {{18, 20}, {3, 9}, {10, 18}, {3, 15}, {7, 8}, {10, 18}}, {{0, 3}, {20, 32}});
  check(UINT32_MAX, {{1, UINT32_MAX - 1}}, {{0, 1}, {UINT32_MAX - 1, UINT32_MAX}});
  reject(0, {{0, 1}});
  reject(32, {{4, 3}});
  reject(32, {{0, 32}, {25, 33}});
  reject(32, {{33, 33}});
}
