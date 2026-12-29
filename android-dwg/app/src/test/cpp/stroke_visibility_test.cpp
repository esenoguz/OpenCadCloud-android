#include "vulkan/stroke_visibility.h"
#include <cassert>
#include <random>

using namespace stroke_visibility;

struct Command {
  uint32_t firstInstance, instanceCount;
};

int main() {
  assert(verifiedRasterizer(0x13b5, 0xb8a31030, 0x0b001000, 8));
  assert(!verifiedRasterizer(0x13b5, 0xb8a31030, 0x0b001001, 8));
  assert(!verifiedRasterizer(0x13b5, 0xb8a31030, 0x0b001000, 4));
  assert(!verifiedRasterizer(0x13b5, 123, 0x0b001000, 8));
  assert(insideCell(-.49, .49));
  assert(insideCell(-1.45, -.61));
  assert(!insideCell(.5, .5));
  assert(!insideCell(-.5, -.4));
  assert(!insideCell(.4, .5));
  assert(!insideCell(.47, .51));
  assert(!insideCell(NAN, 0));

  const SampleAxis axis(1, 0, 101, 8);
  const draw_visibility::View view{1, 1, 0, 0, 1.04f, 1.04f};
  const Bounds inside{-.001f, -.001f, .001f, .001f};
  // Both endpoints lie in the same square pixel, but a diagonal is crossed.
  const Bounds crossing{0, 0, .006f, .006f};
  const Bounds outside{1.5f, 1.5f, 1.6f, 1.6f};
  assert(misses(inside, axis, axis));
  assert(!misses(crossing, axis, axis));
  assert(!misses({0, -.006f, .006f, 0}, axis, axis));
  assert(!misses({0, 0, .0099f, 0}, axis, axis));
  const Bounds boxes[] = {outside, inside, crossing, inside, crossing, inside};
  Command draw{53, 6};
  assert(trim(draw, boxes, view, axis, axis));
  assert(draw.firstInstance == 55 && draw.instanceCount == 3);
  draw = {7, 2};
  assert(!trim(draw, boxes, view, axis, axis));

  // A rejected box cannot cross a diamond boundary anywhere in its interior.
  std::mt19937 random(625);
  std::uniform_real_distribution<float> p(-1.f, 1.f), size(0.f, .001f);
  int skipped = 0;
  for (int i = 0; i < 20000; ++i) {
    SampleAxis x(1.1f, p(random), 2800, 8), y(1.75f, p(random), 1760, 8);
    float l = p(random), b = p(random);
    const Bounds box{l, b, l + size(random), b + size(random)};
    if (!misses(box, x, y)) continue;
    ++skipped;
    for (int sign : {-1, 1}) {
      const double cell = std::floor(l * x.scale + x.offset + sign * (b * y.scale + y.offset) + .5);
      for (float u : {box[0], box[2]}) for (float v : {box[1], box[3]}) {
        const double edge = u * x.scale + x.offset + sign * (v * y.scale + y.offset);
        assert(edge > cell - .5 + x.guard + y.guard && edge < cell + .5 - x.guard - y.guard);
      }
    }
  }
  assert(skipped > 100);
}
