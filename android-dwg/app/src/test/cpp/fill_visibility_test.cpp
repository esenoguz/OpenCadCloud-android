#include "vulkan/fill_visibility.h"
#include <cassert>
#include <random>

using namespace fill_visibility;

struct Vertex {
  float x, y;
  uint32_t ink;
};
static_assert(sizeof(Vertex) == 12);

struct Command {
  uint32_t vertexCount, instanceCount, firstVertex, firstInstance;
};

static void checkBounds() {
  std::mt19937 rng(241226);
  std::uniform_real_distribution<float> value(-1.f, 1.f);
  std::vector<Vertex> vertices(blockVertices);
  for (uint32_t n = 3; n <= blockVertices; n += 3) {
    for (auto &v : vertices) v = {value(rng), value(rng), 0xffffffffu};
    auto *data = reinterpret_cast<const uint8_t *>(vertices.data());
    const auto b = localBounds(data, n);
    // The scalar tail and the four-lane ARM path must give exact local extrema.
    for (uint32_t k = 0; k < n; ++k) {
      assert(b[0] <= vertices[k].x && vertices[k].x <= b[2]);
      assert(b[1] <= vertices[k].y && vertices[k].y <= b[3]);
    }
    for (int t = 0; t < 200; ++t) {
      float m[] = {value(rng), value(rng), value(rng), value(rng), value(rng), value(rng)};
      const auto w = transformed(b, m);
      for (uint32_t k = 0; k < n; ++k) {
        const auto &v = vertices[k];
        const float x = v.x * m[0] + v.y * m[2] + m[4];
        const float y = v.x * m[1] + v.y * m[3] + m[5];
        assert(w[0] <= x && x <= w[2] && w[1] <= y && y <= w[3]);
      }
    }
  }
}

static void checkInstances() {
  Index index;
  assert(!index.reserve(10));
  assert(index.reserve(maxBlocks));
  // Pixel centers in a 100x100 viewport occur at +/-0.01, +/-0.03, ...
  const draw_visibility::View view{1, 1, 0, 0, 1.04f, 1.04f};
  const draw_visibility::SampleAxis samples(1, 0, 100, 8);
  const Coverage coverage{view, samples, samples};
  constexpr uint32_t count = blockVertices * 2 + 3;
  std::vector<Vertex> vertices(count, {0.f, 0.f, 0xffffffffu});
  for (uint32_t k = count - 3; k < count; ++k)
    vertices[k] = {.01f, .01f, 0xffffffffu};
  auto *data = reinterpret_cast<const uint8_t *>(vertices.data());
  float models[4][8] = {
      {1, 0, 0, 1, 1.5f, 0}, // outside viewport
      {1, 0, 0, 1, 0, 0},    // only the three-vertex tail touches a center
      {1, 0, 0, 1, .01f, .01f}, // all but the tail
      {-1, 0, 0, -1, 0, 0}, // reflected tail
  };
  const auto base = index.add(data, count, models[0], 4);
  assert(base == 0);
  auto run = [&](uint32_t slots) {
    std::vector<Command> out;
    index.emit(base, Command{count, 4, 123, 17}, coverage, slots,
               [&](Command cmd) { out.push_back(cmd); });
    assert(out.size() <= slots);
    return out;
  };
  const auto one = run(1);
  assert(one.size() == 1 && one[0].firstInstance == 18 && one[0].instanceCount == 3);
  assert(one[0].firstVertex == 123 && one[0].vertexCount == count);
  const auto two = run(2);
  assert(two.size() == 2 && two[0].firstInstance == 18 && two[0].instanceCount == 1);
  assert(two[0].firstVertex == 123 + count - 3 && two[0].vertexCount == 3);
  assert(two[1].firstInstance == 19 && two[1].instanceCount == 2);
  assert(two[1].firstVertex == 123 && two[1].vertexCount == count);
  const auto full = run(4);
  assert(full.size() == 3 && full[1].firstInstance == 19 && full[1].vertexCount == count - 3);
  assert(full[2].firstInstance == 20 && full[2].vertexCount == 3);
  assert(full[2].firstVertex == 123 + count - 3);
  assert(index.add(data, count, models[0], UINT32_MAX) == noIndex);
  assert(index.add(data, 97, models[0], 1) == noIndex);
  models[0][6] = 1;
  assert(index.add(data, count, models[0], 1) == noIndex);
  models[0][6] = 0;
  vertices[5].y = NAN;
  assert(index.add(data, count, models[0], 1) == noIndex);
  vertices[5].y = 0;
  vertices.back().x = 4;
  assert(index.add(data, count, models[0], 1) == noIndex);
  vertices.back().x = 0;
  // Rollback leaves the next valid range intact.
  const auto next = index.add(data, count, models[1], 1);
  assert(next == 12);
  // A short repeated mesh has just one box for each placement.
  const auto tiny = index.add(data, 24, models[0], 4);
  std::vector<Command> visible;
  index.emit(tiny, Command{24, 4, 70, 40}, coverage, 4,
             [&](Command cmd) { visible.push_back(cmd); });
  assert(visible.size() == 1 && visible[0].firstInstance == 42);
  assert(visible[0].firstVertex == 70 && visible[0].vertexCount == 24);
  // A single indirect slot still permits removing a hidden suffix.
  visible.clear();
  index.emit(tiny, Command{24, 4, 70, 40}, coverage, 1,
             [&](Command cmd) { visible.push_back(cmd); });
  assert(visible.size() == 1 && visible[0].firstInstance == 42);
  assert(visible[0].instanceCount == 1 && visible[0].vertexCount == 24);
  // Restore a fully hidden tail before rebuilding this instance.
  std::fill(vertices.begin(), vertices.end(), Vertex{0, 0, 0xffffffffu});
  const auto empty = index.add(data, count, models[1], 1);
  bool emitted = false;
  index.emit(empty, Command{count, 1, 0, 4}, coverage, 1, [&](Command) { emitted = true; });
  assert(!emitted);
}

static void checkPresentationHint() {
  struct Record {
    uint32_t level, triangles, stride, count, instances;
  };
  std::vector<Record> records{{0, 1, 12, UINT32_MAX, UINT32_MAX},
                              {1, 0, 12, UINT32_MAX, 2},
                              {2, 1, 12, UINT32_MAX, 2},
                              {1, 1, 16, UINT32_MAX, 2},
                              {1, 1, 12, 4095, 4096}};
  assert(!densePreview(records));
  records.push_back({1, 1, 12, 4098, 1});
  assert(densePreview(records));
  records = {{1, 1, 12, UINT32_MAX, UINT32_MAX}};
  assert(densePreview(records));
}

int main() {
  checkPresentationHint();
  checkBounds();
  checkInstances();
}
