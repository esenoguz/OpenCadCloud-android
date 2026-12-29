#include "geometry/polyline_width.h"
#include "scene/direct_sections.h"
#include "vulkan/preview_grid.h"
#include <cassert>
#include "scene/scene_records.h"
#include "scene/curve_records.h"

namespace geo = opencadcloud::core;
using geo::Point;
using polyline_width::Strip;
using polyline_width::widthAt;
using Face = std::array<Point, 3>;

static void expect(Point actual, double x, double y) {
  assert(std::abs(actual.x - x) < 1e-10);
  assert(std::abs(actual.y - y) < 1e-10);
}

static void checkWidths() {
  ScenePolyline path{};
  assert(widthAt(path, 0).start == 0 && widthAt(path, 0).end == 0);
  path.flag = 4;
  path.const_width = 5;
  assert(widthAt(path, 0).start == 5 && widthAt(path, 0).end == 5);
  SceneWidth widths[] = {{0, 2}, {2, 1}, {1, 0}, {0, 0}};
  path.flag |= 32;
  path.num_widths = 4;
  path.widths = widths;
  assert(widthAt(path, 0).start == 0 && widthAt(path, 0).end == 2);
  assert(widthAt(path, 2).start == 1 && widthAt(path, 2).end == 0);
  assert(widthAt(path, 3).start == 0 && widthAt(path, 3).end == 0);
  assert(widthAt(path, 4).start == 5);
}

static void checkOutline() {
  Strip strip;
  std::vector<std::array<Point, 2>> edges;
  auto emit = [&](Point a, Point b) { edges.push_back({a, b}); };
  strip.edge({0, 0}, {10, 0}, 0, {2, 6}, emit);
  strip.finishOutline(false, emit);
  assert(edges.size() == 4);
  expect(edges[0][0], 0, 1);
  expect(edges[0][1], 10, 3);
  expect(edges[1][1], 10, -3);
  expect(edges[2][1], 0, -1);
  expect(edges[3][0], 10, 3);
  edges.clear();
  strip = {};
  strip.edge({0, 0}, {10, 0}, 1, {2, 2}, emit);
  strip.edge({10, 0}, {0, 0}, 1, {2, 2}, emit);
  strip.finishOutline(true, emit);
  assert(edges.size() > 32);
  for (auto edge : edges) {
    // No radial cross sections or triangulation diagonals.
    assert(std::abs(std::hypot(edge[0].x - 5, edge[0].y) -
                    std::hypot(edge[1].x - 5, edge[1].y)) < 1e-10);
  }
}

static void checkPressureAndJoins() {
  Strip strip;
  std::vector<Face> faces;
  auto emit = [&](Point a, Point b, Point c) {
    if (std::abs(geo::signedArea2(a, b, c)) >= 1e-15)
      faces.push_back({a, b, c});
  };
  strip.edge({0, 0}, {10, 0}, 0, {2, 6}, emit);
  assert(faces.size() == 2);
  expect(faces[0][0], 0, 1);
  expect(faces[0][1], 0, -1);
  expect(faces[0][2], 10, -3);
  expect(faces[1][2], 10, 3);
  strip.edge({10, 0}, {10, 10}, 0, {6, 4}, emit);
  assert(faces.size() == 5);
  expect(faces[2][0], 10, 0);
  expect(faces[2][1], 10, -3);
  expect(faces[2][2], 13, 0);
  strip.edge({10, 10}, {20, 10}, 0, {4, 0}, emit);
  assert(faces.size() == 7);
  expect(faces[5][1], 10, 12);
  expect(faces[5][2], 8, 10);
  expect(faces[6][2], 20, 10);

  faces.clear();
  strip = {};
  strip.edge({0, 0}, {10, 0}, 0, {2, 2}, emit);
  strip.edge({10, 0}, {10, 10}, 0, {2, 2}, emit);
  strip.edge({10, 10}, {0, 10}, 0, {2, 2}, emit);
  strip.edge({0, 10}, {0, 0}, 0, {2, 2}, emit);
  strip.close(emit);
  assert(faces.size() == 12);
  expect(faces.back()[1], -1, 0);
  expect(faces.back()[2], 0, -1);

  faces.clear();
  strip = {};
  strip.edge({0, 0}, {10, 0}, 0, {0, 0}, emit);
  strip.edge({0, 0}, {10, 0}, 0, {1, NAN}, emit);
  strip.edge({0, 0}, {10, 0}, 0, {-1, 1}, emit);
  strip.edge({0, 0}, {0, 0}, 0, {1, 1}, emit);
  strip.edge({0, 0}, {10, 0}, INFINITY, {1, 1}, emit);
  assert(faces.empty());
}

static void checkCurvedEdges() {
  for (int sign : {-1, 1}) {
    Strip strip;
    std::vector<Face> faces;
    strip.edge({-5, 0}, {5, 0}, sign, {2, 4},
               [&](Point a, Point b, Point c) { faces.push_back({a, b, c}); });
    assert(faces.size() == 180);
    expect(faces.front()[0], -5 + sign, 0);
    expect(faces.front()[1], -5 - sign, 0);
    expect(faces[90][0], 0, -5 * sign + 1.5);
    expect(faces[90][1], 0, -5 * sign - 1.5);
    expect(faces.back()[2], 5 - 2 * sign, 0);
  }
}

static void checkSceneEncoding() {
  // Each LOD retains the centreline and its snap flags. The fill has the
  // original colour, without the reserved flag suppressing visibility.
  const uint32_t ink = (17u << 27) | 0x00123456u;
  const uint32_t centreline = polyline_width::centrelineInk(ink);
  const uint32_t original = DirectSections::rgba(ink, true);
  const uint32_t encoded = DirectSections::rgba(centreline, true);
  assert((encoded & 0x07ffffffu) == (original & 0x07ffffffu));
  assert(((255u - (encoded >> 24)) >> 3) == 24);
  DirectSections sections("stroke", 0, 0, 1);
  sections.line(0, 0, 1, 0, centreline);
  Strip strip;
  strip.edge({0, 0}, {1, 0}, 0, {.125, .25}, [&](Point a, Point b, Point c) {
    const double coords[] = {a.x, a.y, b.x, b.y, c.x, c.y};
    sections.triangle(coords, ink);
  });
  sections.finish(0, 0, 1);
  std::ifstream lines("stroke.tiles", std::ios::binary);
  lines.seekg(32);
  for (int level = 0; level < 3; ++level) {
    struct Vertex { float x, y; uint32_t rgba; } pair[2];
    lines.read(reinterpret_cast<char *>(pair), sizeof pair);
    assert(lines && pair[0].x == 0 && pair[1].x == 1);
    assert(pair[0].y == 0 && pair[1].y == 0);
    assert(pair[0].rgba == encoded && pair[1].rgba == encoded);
    uint32_t packed[4];
    preview_grid::pack(packed, pair, sizeof pair);
    assert(packed[1] == encoded && packed[3] == encoded);
  }
  std::ifstream fills("stroke.fill", std::ios::binary);
  int32_t count;
  fills.read(reinterpret_cast<char *>(&count), sizeof count);
  assert(count == -6);
  for (int i = 0; i < 2; ++i) {
    uint8_t encoded[compact_fill::disk];
    uint32_t vertices[9];
    fills.read(reinterpret_cast<char *>(encoded), sizeof encoded);
    compact_fill::expand(vertices, encoded, 1);
    for (int k = 2; k < 9; k += 3)
      assert(fills && vertices[k] == 0xff563412u);
  }
}

int main() {
  checkWidths();
  checkOutline();
  checkPressureAndJoins();
  checkCurvedEdges();
  checkSceneEncoding();
}
