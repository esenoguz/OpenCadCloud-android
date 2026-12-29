#include "vulkan/draw_visibility.h"
#include <cassert>
#include <random>

using draw_visibility::View;

struct Draw {
  float bounds[4];
};

static void compare(const std::vector<Draw> &draws, const View &view,
                    uint32_t first, uint32_t end) {
  const auto groups = draw_visibility::groupBounds(draws);
  assert(groups.size() == (draws.size() + 31) / 32);
  std::vector<uint32_t> expected, actual;
  for (uint32_t i = first; i < end; ++i) {
    const auto *b = draws[i].bounds;
    if (b[2] * view.sx + view.px < -view.xGuard || b[0] * view.sx + view.px > view.xGuard ||
        b[3] * view.sy + view.py < -view.yGuard || b[1] * view.sy + view.py > view.yGuard)
      continue;
    expected.push_back(i);
  }
  draw_visibility::visit(draws, groups, first, end, view,
                         [&](uint32_t index) { actual.push_back(index); });
  assert(actual == expected);
}

static void sampleCoverage() {
  using draw_visibility::SampleAxis;
  // In a 100-pixel viewport, zero falls in the gap between pixels 49 and 50.
  const SampleAxis even(1, 0, 100, 8);
  assert(even.misses(-.003f, .003f));
  assert(!even.misses(.01f, .01f));
  assert(!even.misses(.00999f, .01f));
  assert(!even.misses(-.01f, .01f));
  assert(!SampleAxis(1, 0, 101, 8).misses(0, 0));
  assert(!SampleAxis(1, .01f, 100, 8).misses(0, 0));
  assert(!SampleAxis(1e6f, 0, 2800, 8).misses(0, 0));
  assert(!even.misses(.2f, -.2f));
  assert(!even.misses(NAN, .1f));
  assert(!even.misses(-3, -3));

  // Every sample center inside the projected interval must survive.
  std::mt19937 random(4831);
  std::uniform_real_distribution<float> positions(-1, 1);
  for (int i = 0; i < 20000; ++i) {
    const int size = 1 + int(random() % 4096);
    const float zoom = .5f + std::abs(positions(random)) * 10;
    const float pan = positions(random);
    const double sample = (double(random() % size) + .5) * 2 / size - 1;
    const float center = float((sample - pan) / zoom);
    assert(!SampleAxis(zoom, pan, size, 8).misses(center, center));
  }
}

int main() {
  sampleCoverage();
  const View normal{1, 1, 0, 0, 1.002f, 1.004f};
  compare({}, normal, 0, 0);
  std::vector<Draw> draws(421, Draw{{4, 4, 5, 5}});
  for (uint32_t i = 32; i < 96; ++i)
    draws[i] = {{-.1f, -.1f, .1f, .1f}};
  // Inclusive raster guard, very wide screen symbols, and malformed input
  // must preserve the per-record decisions. Runs can start inside a group.
  draws[127] = {{normal.xGuard, 0, 2, 1}};
  draws[128] = {{-3, -.2f, -normal.xGuard, 1}};
  draws[159] = {{-1e20f, -1e20f, 1e20f, 1e20f}};
  draws[162] = {{NAN, -.1f, NAN, 0}};
  draws[195] = {{4, -1, -4, 1}};
  for (uint32_t start = 0; start < 64; ++start) {
    compare(draws, normal, start, start);
    compare(draws, normal, start, start + 2);
    compare(draws, normal, start, uint32_t(draws.size()) - start);
  }

  std::mt19937 random(0x0415);
  std::uniform_real_distribution<float> position(-6, 6);
  std::uniform_real_distribution<float> scale(.01f, 40);
  for (auto &draw : draws) {
    const auto x = position(random), y = position(random);
    draw = {{x, y, x + .2f, y + .1f}};
  }
  for (unsigned i = 0; i < 500; ++i) {
    const View view{scale(random), scale(random), position(random), position(random),
                    normal.xGuard, normal.yGuard};
    compare(draws, view, i % 17, uint32_t(draws.size()) - i % 29);
  }
}
