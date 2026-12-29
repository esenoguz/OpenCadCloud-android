#include "vulkan/stroke_compaction.h"
#include <cassert>

using stroke_compaction::Model;
using draw_visibility::Bounds;

struct Command {
  uint32_t firstInstance, instanceCount;
};

int main() {
  const draw_visibility::View view{1, 1, 0, 0, 1.04f, 1.04f};
  const draw_visibility::SampleAxis axis(1, 0, 101, 8);
  const Bounds outside{1.5f, 1.5f, 1.6f, 1.6f};
  const Bounds empty{-.001f, -.001f, .001f, .001f};
  const Bounds visible{0, 0, .006f, .006f};
  const Bounds boxes[] = {outside, visible, empty, outside, visible,
                          visible, empty, visible, outside};
  std::vector<Model> models(12);
  for (size_t i = 0; i < models.size(); ++i)
    for (size_t j = 0; j < models[i].size(); ++j)
      models[i][j] = float(100 * i + j);
  const auto original = models;
  constexpr uint32_t base = 20;
  constexpr uint32_t capacity = 14;
  std::vector<Model> output(base + capacity + 1);
  const auto untouched = output;
  uint32_t used = 2;
  Command cmd{3, 9};
  assert(stroke_visibility::trim(cmd, boxes, view, axis, axis));
  assert(cmd.firstInstance == 4 && cmd.instanceCount == 7);
  const auto compact = [&](const Bounds *bounds, uint32_t limit) {
    return stroke_compaction::compact(cmd, bounds, 3, view, axis, axis, models,
                                      output.data(), base, limit, used);
  };
  // Exhaustion, no internal gaps and short spans must keep the original draw.
  assert(!compact(boxes, 8));
  assert(!compact(boxes, 1));
  const std::vector<Bounds> solid(9, visible);
  assert(!compact(solid.data(), capacity));
  assert(cmd.firstInstance == 4 && cmd.instanceCount == 7);
  cmd = {4, 5};
  assert(!compact(boxes, capacity));
  assert(cmd.firstInstance == 4 && cmd.instanceCount == 5);
  assert(output == untouched && used == 2);

  // Trimmed start, adjacent holes, and three populated spans.
  cmd = {4, 7};
  assert(compact(boxes, 9));
  assert(cmd.firstInstance == base + 2 && cmd.instanceCount == 4 && used == 6);
  assert(output[base + 2] == models[4]);
  assert(output[base + 3] == models[7]);
  assert(output[base + 4] == models[8]);
  assert(output[base + 5] == models[10]);

  // Enumerate all possible internal masks at the six-instance threshold.
  const auto saved = output;
  for (unsigned mask = 0; mask < 16; ++mask) {
    output = saved;
    used = 6;
    cmd = {3, 6};
    std::array<Bounds, 6> span;
    span.fill(visible);
    for (unsigned j = 0; j < 4; ++j)
      if (mask & (1u << j)) span[j + 1] = empty;
    assert(compact(span.data(), capacity) == (mask != 0));
    auto expected = saved;
    if (mask) {
      uint32_t cursor = 6;
      for (unsigned i = 0; i < span.size(); ++i)
        if (span[i] == visible) expected[base + cursor++] = models[3 + i];
      assert(used == cursor && cmd.firstInstance == base + 6);
      assert(cmd.instanceCount == cursor - 6);
    } else {
      assert(used == 6 && cmd.firstInstance == 3 && cmd.instanceCount == 6);
    }
    assert(output == expected);
  }
  assert(models == original);
}
