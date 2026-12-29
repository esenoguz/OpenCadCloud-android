#include "scene/conditional_masks.h"
#include "geometry/snap_curve.h"
#include "scene/layer_visibility.h"
#include <cassert>

using cad_layers::GpuMaterials;

static void expectMasks(const GpuMaterials& table, const std::string& handles) {
  std::string json;
  table.appendJson(json);
  assert(json.find("\"gpuMasks\":[" + handles + "]") != std::string::npos);
}

static void testSharing() {
  GpuMaterials table;
  table.enable(true);
  int layers[3]{};
  for (int i = 0; i < 3; ++i) table.registerLayer(&layers[i], i + 1, false);
  GpuMaterials::Scope common(table, &layers[0]);
  assert(table.dependency() && !table.templateDependency());
  const uint32_t original = 0xf8123456u;
  auto mesh = std::make_shared<std::vector<uint32_t>>();
  auto fallback = std::make_shared<std::vector<uint32_t>>();
  auto clone = [&](auto remap) {
    auto copy = std::make_shared<std::vector<uint32_t>>();
    for (auto color : *mesh) copy->push_back(remap(color));
    return copy;
  };
  {
    GpuMaterials::Scope a(table, &layers[1]);
    mesh->push_back(table.pack(original));
    {
      GpuMaterials::Capture capture(table);
      GpuMaterials::Scope repeated(table, &layers[1]);
      mesh->push_back(table.pack(original));
    }
    assert(table.placedTemplate(mesh, 8, 8, clone) == mesh);
    assert(table.placedTemplate(fallback, 8, 8, clone) == fallback);
  }
  expectMasks(table, "");
  {
    GpuMaterials::Scope b(table, &layers[2]);
    const auto copy = table.placedTemplate(mesh, 8, 8, clone);
    assert(copy != mesh && table.placedTemplate(mesh, 8, 8, clone) == copy);
    assert(copy->at(0) == table.pack(original));
    assert(copy->at(1) != copy->at(0) && table.originalInk(copy->at(1)) == original);
    std::string json;
    table.appendJson(json);
    assert(json.find(R"([1193046,"1","3","2"])") != std::string::npos);
    expectMasks(table, "");
    assert(table.placedTemplate(fallback, 8, 8, clone) == fallback);
    expectMasks(table, "\"2\",\"3\"");
  }
}

static void testClipping() {
  GpuMaterials table;
  table.enable(true);
  int owner = 0, wipeout = 0;
  table.registerLayer(&owner, 10, false);
  table.registerLayer(&wipeout, 11, false);
  GpuMaterials::Scope common(table, &owner);
  const auto ink = table.pack(0x07112233u);
  CadClip triangle;
  triangle.inverted = true;
  triangle.polygon = {{0,0},{4,0},{0,4}};
  triangle.prepare();
  std::vector<CadMask> masks;
  {
    GpuMaterials::Scope scope(table, &wipeout);
    masks.push_back({triangle, 3, table.dependency()});
  }
  CadMaskIndex index(masks);
  auto testLine = [&](Edge2 edge, bool overlaps) {
    auto ids = index.candidates(edge.x,edge.y,edge.u,edge.v,0);
    assert(ids.size() == 1);
    auto expected = index.lineFor(edge, ids);
    size_t n = 0, extras = 0;
    cad_layers::maskedLine(table, ink, masks, ids, index, edge,
        [&](Edge2 e, uint32_t color, bool primary) {
          assert(table.originalInk(color) == table.originalInk(ink));
          if (!primary) {
            assert(e.x == edge.x && e.y == edge.y && e.u == edge.u && e.v == edge.v);
            ++extras;
            return;
          }
          assert(n < expected.size());
          const auto& p = expected[n++];
          assert(e.x == p.x && e.y == p.y && e.u == p.u && e.v == p.v);
        });
    assert(n == expected.size() && extras == size_t(overlaps));
  };
  auto testFill = [&](ClipPoint a, ClipPoint b, ClipPoint c, bool overlaps) {
    auto expected = index.fillFor({a,b,c}, {0});
    std::vector<ClipPoint> flat;
    for (const auto& p : expected)
      for (size_t i = 2; i < p.size(); ++i) flat.insert(flat.end(), {p[0], p[i-1], p[i]});
    size_t n = 0, extras = 0;
    cad_layers::maskedTriangle(table, ink, masks, {0}, index, a, b, c,
        [&](ClipPoint x, ClipPoint y, ClipPoint z, uint32_t color, bool primary) {
          assert(table.originalInk(color) == table.originalInk(ink));
          if (!primary) {
            assert(x.x == a.x && x.y == a.y && y.x == b.x && y.y == b.y && z.x == c.x && z.y == c.y);
            ++extras;
            return;
          }
          for (auto v : {x,y,z}) {
            assert(n < flat.size() && flat[n].x == v.x && flat[n].y == v.y);
            ++n;
          }
        });
    assert(n == flat.size() && extras == size_t(overlaps));
  };
  // These overlap the bounding box but lie outside the actual mask.
  testLine({3,3,4,4}, false);
  testFill({3,3},{4,3},{3,4}, false);
  std::vector<size_t> pointMasks;
  auto point = ink;
  assert(cad_layers::maskedPoint(table, point, masks, index, {3,3}, 1, pointMasks));
  assert(cad_layers::maskedPoint(table, point, masks, index, {1,1}, 4, pointMasks));
  expectMasks(table, "");
  testLine({-1,1,5,1}, true);
  testFill({-1,1},{2,1},{2,4}, true);
  assert(cad_layers::maskedPoint(table, point, masks, index, {1,1}, 1, pointMasks));
  assert(point != ink && table.originalInk(point) == table.originalInk(ink));
  point = ink;
  assert(cad_layers::maskedPoint(table, point, masks, index, {-1,-1}, 1, pointMasks));
  assert(point == ink && pointMasks.empty());
  std::string json;
  table.appendJson(json);
  assert(json.find(R"([1122867,"10","!11"])") != std::string::npos);
  expectMasks(table, "");
}

static void testCurve() {
  GpuMaterials table;
  table.enable(true);
  int layer = 0;
  table.registerLayer(&layer, 12, false);
  const auto ink = table.pack(0x123456);
  GpuMaterials::Scope scope(table, &layer);
  CadMask mask{{}, 1, table.dependency()};
  mask.clip.inverted = true;
  mask.clip.polygon = {{0,-2},{2,-2},{2,2},{0,2}};
  mask.clip.prepare();
  std::vector<CadMask> masks{mask};
  const SnapCurve circle{{0,0,0}, {1,0,0}, {0,1,0}, 0, 2 * M_PI};
  double sweep[2]{};
  cad_layers::maskedVersions(table, ink, masks, {0},
      [&](uint32_t, const std::vector<size_t>& ids, bool primary) {
        auto clip = [&](size_t i) -> const CadClip& { return masks[ids[i]].clip; };
        assert(visibleCurveParts(circle, ids.size(), clip, [&](auto p) { sweep[primary] += p.sweep; }));
      });
  assert(std::abs(sweep[true] - M_PI) < 1e-12);
  assert(std::abs(sweep[false] - 2 * M_PI) < 1e-12);
  expectMasks(table, "");
}

int main() {
  assert(cad_layers::isDefpointsName("Defpoints"));
  assert(cad_layers::isDefpointsName(u"DEFPOINTS"));
  assert(cad_layers::isDefpointsName(u"dEfPoInTs"));
  assert(!cad_layers::isDefpointsName("Defpoints-1"));
  assert(!cad_layers::isDefpointsName(u"Defpoint"));
  assert(!cad_layers::isDefpointsName("0"));
  assert(!cad_layers::isDefpointsName(static_cast<const char*>(nullptr)));
  assert(cad_layers::parse("ordered:").ordered);
  const auto spec = cad_layers::parse("ordered:+5,-7;2,3,4");
  assert(spec.ordered && spec.gpu && spec.visibility.at(5) && !spec.visibility.at(7));
  assert(spec.fixedFrame() && spec.cx == 2 && spec.cy == 3 && spec.scale == 4);
  assert(!cad_layers::parse("GPU:").ordered && !cad_layers::parse("").gpu);
  testSharing();
  testClipping();
  testCurve();
}
