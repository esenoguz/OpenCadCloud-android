#pragma once
// Keep clipping, tessellation and degenerate-face decisions consistent across
// ARM64 and x86_64. An implicit fused multiply-add changes near-zero tests.
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

#include "engine_host.h"
#include <cstdint>
#include <functional>

// Use the viewer's display palette for indexed colors. True colors bypass this lookup.
inline uint32_t aciRgb(unsigned index) {
  static constexpr uint32_t colors[] = {
#include "../vulkan/table_ink.glsl"
  };
  static_assert(sizeof(colors) / sizeof(colors[0]) == 256);
  return index < 256 ? colors[index] : 0xffffff;
}
#include "scene/scene_records.h"
#include "scene/curve_records.h"
#include "scene/hatch_records.h"
#include "scene/fill_spool.h"
#include "scene/block_capture.h"
#include "geometry/spline_geometry.h"
#include "geometry/cad_transform.h"
#include "geometry/cad_masks.h"
#include "geometry/snap_curve.h"
#include "geometry/clip_depth.h"
#include "geometry/polygon_fill.h"
#include "geometry/arc_directions.h"
#include "images/cad_bitmap.h"
#include <vector>
#include <map>
#include <deque>
#include <set>
#include <unordered_set>
#include <string>
#include <fstream>
#include <sstream>
#include <iomanip>
#include <cmath>
#include <algorithm>
#include <stdexcept>
#include <cstdio>
#include <tuple>
#include <memory>
#include <cstring>
#include "scene/placement_style.h"
#include "scene/gpu_materials.h"
namespace geo = opencadcloud::core;

// Stored point type 5 is height metadata, never a selectable feature.
inline constexpr int cutHeightKind = 5;
struct Snap {
  double x, y;
  int kind;
  bool supplemental;
  uint64_t order;
  double z;
};
struct CachedLine {
  double x, y, u, v;
  uint32_t color;
};
struct MarkerNode {
  double x, y;
  uint64_t order;
  uint32_t color;
  double dotPitch = 0;
};

struct CapturedCurve {
  SnapCurve curve;
  uint32_t material;
};

struct BlockTemplate {
  std::vector<CachedLine> lines;
  std::vector<Snap> snaps;
  std::vector<CapturedCurve> curves;
  std::vector<MarkerNode> markers;
  bool screenOffsets = false;
  std::vector<FilledTriangle> fills;
  std::map<std::string, int> skipped;
};
struct TextTemplate {
  std::vector<float> outline;
  std::vector<FilledTriangle> fills;
  std::shared_ptr<const std::vector<FilledTriangle>> retained;
  double extent = 0;
  bool checked = false;
};
// Repeated block/text lines and faces share one mesh. Fill commands preserve
// placement order across shared and ordinary geometry.
struct BlockInstance {
  std::shared_ptr<BlockTemplate> mesh;
  Mat m;
  uint64_t order;
  double l = INFINITY, b = INFINITY, r = -INFINITY, t = -INFINITY;
  bool sharedLines = true, sharedFills = true;
  uint64_t fillOrder = 0;
};
uint64_t writeBlockInstances(const std::string &path, const std::vector<BlockInstance> &instances, double cx,
                         double cy, double scale, bool parallel);

// One mutable traversal context per decoded drawing. All entity handlers write through
// the same clipping, painter-order, capture and snap primitives.
struct Scene {
  bool fillMode = true;
  cad_layers::GpuMaterials materials;
  // Track effective layers before the visibility test, including hidden parents.
  // The reader owns these pointers. Only numeric handles survive its teardown.
  std::unordered_set<const SceneLayer *> consultedLayers;
  // Reserved weight 31 carries a per-scene markup slot, palette index and original
  // line weight. Geometry, foreground and snap flags stay intact.
  std::map<uint64_t, unsigned> cloudSlots;
  std::set<uint64_t> penHandles;
  // Keep the previous worst-case vertex budget. Short strokes can continue
  // to be erased after a full authored plan moves to the compatibility reader.
  size_t penVerticesLeft = 4096u * 256u;
  unsigned tableSlot = 0, tableCount = 0;

  void applyCloudSlot(uint64_t key) {
    auto slot = cloudSlots.find(key);
    if (slot == cloudSlots.end() || slot->second >= 0x8000u)
      return;
    constexpr unsigned palette[] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 30, 40, 110, 150, 200, 230};
    for (unsigned i = 0; i < 15; i++)
      if ((ink & 0xffffff) == aciRgb(palette[i])) {
        ink = (ink & 0x07000000u) | 0xf8000000u | (slot->second << 9) | (i << 5) | (ink >> 27);
        return;
      }
  }
  std::vector<CadClip> activeClips;
  std::vector<ClipDepth> depths;
  void finishClip(uint32_t color);
  bool visibleDepth(CadVector p) const {
    for (const auto &depth : depths)
      if (!depth.contains(p))
        return false;
    return true;
  }
  unsigned clippedInserts = 0;
  std::map<unsigned long long, std::vector<double>> clipDefinitions;
  std::map<unsigned long long, std::map<unsigned long long, unsigned long long>> drawOrder;
  bool orderLoaded = false;
  std::vector<CadMask> masks;
  uint64_t order = 0;
  FillSpool fills;
  bool snapExcluded = false;
  bool leaderCrossing = false;
  bool textFill = false, textFillEnabled = true;
  CadEngineHost *host = nullptr;
  unsigned textCount = 0;
  size_t clippedFaces = 0, directFaces = 0, groupedFaces = 0;
  uint64_t labelNs = 0, outlineNs = 0, textFillNs = 0, hatchNs = 0;
  std::set<uint64_t> registeredTextStyles;
  using LabelKey = std::tuple<std::string, std::string, double, double, uint64_t>;
  using LabelMeshKey = decltype(std::tuple_cat(LabelKey{}, std::tuple<uint32_t, uint32_t, bool, bool>{}));
  std::map<LabelKey, TextTemplate> textTemplates;
  struct LabelMesh {
    std::shared_ptr<BlockTemplate> geometry;
    float left, bottom, right, top;
  };
  std::map<LabelMeshKey, LabelMesh> textMeshes;
  size_t hatchLines = 0, patternLines = 0, hatchCount = 0;
  size_t densePatternWorkLeft = 8000000;
  size_t textMeshBytes = 0, extraTextBudget = 0;
  bool repeatedTextBlock = false;
  // Map iterators stay valid while other entries are inserted or evicted.
  // Rotate full templates so early sheets cannot monopolize the cache.
  std::deque<std::pair<decltype(textTemplates)::iterator, size_t>> textAge;
  size_t textTemplateBytes = 0;
  struct LocalFill {
    std::shared_ptr<const std::vector<FilledTriangle>> faces;
    Mat matrix;
    uint64_t start;
    uint32_t ink;
  };
  std::vector<LocalFill> localFills;
  size_t localBytes = 0, localFaces = 0, localFillBudget = 0;
  size_t directFillCount() const { return fills.size() + localFaces; }
  unsigned textTemplateHits = 0;
  size_t textMeshHits = 0, textMeshCandidates = 0;
  size_t boundsVertices = 0, boundsVerticesSaved = 0;
  // The previous accepted instance keeps its mesh alive throughout traversal.
  struct ReplayBounds {
    const BlockTemplate* mesh = nullptr;
    double a, b, c, d;
    double left, bottom, right, top;
  };
  std::vector<ReplayBounds> replayBounds;
  using BlockKey = std::tuple<unsigned, uint32_t, uintptr_t, uint32_t>;
  std::map<BlockKey, std::shared_ptr<BlockTemplate>> templates;
  std::map<unsigned, bool> leafBlocks;
  std::set<BlockKey> uncachedTemplates;
  BlockTemplate *capture = nullptr;
  size_t templateBudget = 0, templateBytes = 0;
  unsigned templateHits = 0;
  BlockCapture captureBudget;

  std::vector<BlockInstance> instances;
  std::deque<MarkerNode> markerNodes;
  void marker(double x, double y, uint32_t color, double dotPitch = 0);
  void prepareMarkers(const CadMaskIndex &masks);
  struct OrderedCurve {
    SnapCurve curve;
    uint64_t order;
    uint32_t material;
  };
  // Grow in small pages so a large drawing never needs two curve arrays
  // during reallocation. Dequeue as soon as the wipeout pass consumes them.
  std::deque<OrderedCurve> curves;
  size_t curveLimit = 0;
  uint64_t droppedCurves = 0;
  void recordCurve(Mat m, const SnapCurve &curve, uint32_t material = 0);
  uint32_t writeCurves(std::ostream &out, const CadMaskIndex &index, double cx, double cy, double scale,
                       size_t limit);
  std::vector<Snap> snaps;
  static constexpr size_t primaryLimit = 1000000, recoveredLimit = 65536;
  // Protect the original endpoint and feature quotas. Dense block views can
  // share additional slots between the two kinds as memory permits.
  static constexpr size_t maxPrimary = 6000000;
  size_t primaryBudget = 2 * primaryLimit;
  bool reserveLargeSnapBuffer = false;
  size_t endpointSnaps = 0, featureSnaps = 0, supplementalSnaps = 0;
  uint64_t droppedSnaps = 0, sharedEndpoints = 0;
  // Large block scenes only. Entries index the growing unsorted snap list.
  // Collisions merely replace the hint. Equality always uses full coordinates.
  std::vector<uint32_t> endpointHints;
  void snap(Mat m, double x, double y, int kind, double z = 0, bool supplemental = false) {
    const int type = kind & 7;
    if (snapExcluded || type == 3)
      return;
    // Block capture is local and must remain independent of scene quotas.
    auto &used = supplemental ? supplementalSnaps : (type == 0 ? endpointSnaps : featureSnaps);
    if (!capture && (supplemental ? used >= recoveredLimit :
        (used >= primaryLimit && std::max(endpointSnaps, primaryLimit) +
         std::max(featureSnaps, primaryLimit) >= primaryBudget))) {
      ++droppedSnaps;
      return;
    }
    const auto w = transform(m, {x, y, z});
    if (!std::isfinite(w.x) || !std::isfinite(w.y))
      return;
    // The low three bits hold the kind. Replayed points already carry the
    // original entity's material, including the complete INSERT ancestry.
    if (kind == type) kind |= int(materials.snapMaterial(ink) << 3);
    const Snap point{w.x, w.y, kind, supplemental, order, w.z};
    if (capture) {
      if (captureBudget.accept<Snap>())
        capture->snaps.push_back(point);
      return;
    }
    if (!visibleDepth(w))
      return;
    for (const auto &clip : activeClips)
      if (!clip.contains({w.x, w.y}))
        return;
    if (type == 0 && !supplemental && !endpointHints.empty() && masks.empty()) {
      const size_t hash = std::hash<double>{}(point.x) ^ (std::hash<double>{}(point.y) * 31);
      auto& hint = endpointHints[hash & (endpointHints.size() - 1)];
      if (hint && hint <= snaps.size()) {
        const auto& prior = snaps[hint - 1];
        if (prior.kind == point.kind && prior.x == point.x && prior.y == point.y &&
            prior.z == point.z) {
          ++sharedEndpoints;
          return;
        }
      }
      hint = uint32_t(snaps.size() + 1);
    }
    // Dense scenes otherwise copy tens of MiB during successive vector growth.
    // Reserve address space only after substantial use. Construct points on demand.
    if (reserveLargeSnapBuffer && snaps.size() == 262144) {
      try {
        snaps.reserve(primaryBudget + recoveredLimit);
      } catch (const std::bad_alloc &) {
        primaryBudget = 2 * primaryLimit;
      }
    }
    snaps.push_back(point);
    ++used;
  }
  void straight(Mat m, double x, double y, double u, double v) {
    line(m, x, y, u, v);
    snap(m, x, y, 0);
    snap(m, u, v, 0);
    snap(m, (x + u) / 2, (y + v) / 2, 1);
  }
  std::map<std::string, int> notices;
  SceneDrawing *dwg;
  std::ofstream spool;
  line_spool::Writer packedLines{spool};
  size_t segments = 0, maxSegments = 0;
  double minx = 0, miny = 0, maxx = 0, maxy = 0;
  uint32_t ink = 0x1ffffff;

  // Scope the two snap bits to chords of analytic model geometry. Keep
  // dimension and leader exclusions intact, even during block capture.
  struct CurveInk {
    uint32_t &ink;
    const uint32_t saved;
    explicit CurveInk(Scene &scene) : ink(scene.ink), saved(ink) {
      if (!scene.snapExcluded && !(ink & 0x06000000u)) ink |= 0x06000000u;
    }
    ~CurveInk() { ink = saved; }
  };
  std::map<std::string, int> skipped;
  unsigned visited = 0;
  void worldLine(CadVector a, CadVector b, bool straightEdge = false) {
    const CadVector original[] = {a, b};
    for (const auto &depth : depths)
      if (!depth.trim(a, b))
        return;
    const auto flags = snapExcluded ? (leaderCrossing ? 0x4000000u : 0x2000000u) : 0u;
    const bool cuts = straightEdge && !snapExcluded && (!depths.empty() || !activeClips.empty());
    emitLine({}, a.x, a.y, b.x, b.y, materials.pack(ink | flags), cuts ? original : nullptr);
  }
  void line(Mat m, double x, double y, double u, double v) {
    if (!depths.empty())
      return worldLine(transform(m, {x, y, 0}), transform(m, {u, v, 0}));
    const auto flags = snapExcluded ? (leaderCrossing ? 0x4000000u : 0x2000000u) : 0u;
    emitLine(m, x, y, u, v, materials.pack(ink | flags));
  }
  // Mesh replay and mask expansion supply a previously packed material.
  void emitLine(Mat m, double x, double y, double u, double v, uint32_t emittedInk,
                const CadVector *original = nullptr) {
    double q[] = {m.a * x + m.c * y + m.x, m.b * x + m.d * y + m.y, m.a * u + m.c * v + m.x,
                  m.b * u + m.d * v + m.y};
    for (double n : q)
      if (!std::isfinite(n) || std::abs(n) > 1e15) {
        skipped["invalid_coordinates"]++;
        return;
      }
    if (capture) {
      if (captureBudget.accept<CachedLine>())
        capture->lines.push_back({q[0], q[1], q[2], q[3], emittedInk});
      return;
    }
    auto emit = [&](Edge2 part) {
      if (segments == 0) {
        minx = maxx = part.x;
        miny = maxy = part.y;
      }
      minx = std::min({minx, part.x, part.u});
      miny = std::min({miny, part.y, part.v});
      maxx = std::max({maxx, part.x, part.u});
      maxy = std::max({maxy, part.y, part.v});
      RawLine row{{part.x, part.y, part.u, part.v}, emittedInk, ++order};
      packedLines.push(row);
      segments++;
      if (original) {
        recordCutHeight(original[0], original[1], part.x, part.y);
        recordCutHeight(original[0], original[1], part.u, part.v);
      }
    };
    const Edge2 edge{q[0], q[1], q[2], q[3]};
    if (activeClips.empty()) return emit(edge);
    if (activeClips.size() == 1) {
      const auto decision = activeClips.front().classifyLine(edge);
      if (decision == CadClip::Decision::Discard) return;
      if (decision == CadClip::Decision::Keep) return emit(edge);
    }
    std::vector<Edge2> pieces{edge};
    for (auto &clip : activeClips) {
      std::vector<Edge2> next;
      for (auto part : pieces) {
        auto clipped = clip.line(part);
        next.insert(next.end(), clipped.begin(), clipped.end());
      }
      pieces = std::move(next);
      if (pieces.empty())
        return;
    }
    for (auto part : pieces)
      emit(part);
  }
  bool plane(ScenePoint3 e) { return std::abs(e.x) < 1e-8 && std::abs(e.y) < 1e-8 && std::isfinite(e.z); }
  Mat ocs(Mat m, ScenePoint3 e) { return e.z < 0 ? mul(m, Mat{-1, 0, 0, 1, 0, 0}) : m; }
  bool validExtrusion(ScenePoint3 e) {
    double n = hypot(hypot(e.x, e.y), e.z);
    return std::isfinite(n) && n > 1e-15;
  }
  Mat projectedOcs(Mat m, ScenePoint3 e, double elevation) {
    auto a = cadAxes({e.x, e.y, e.z});
    return mul(m, basis(a.x, a.y, a.z, {a.z.x * elevation, a.z.y * elevation, a.z.z * elevation}));
  }
  ArcDirections directions;
  void worldTriangle(CadVector a, CadVector b, CadVector c) {
    if (depths.empty())
      return emitTriangle({}, a.x, a.y, b.x, b.y, c.x, c.y, materials.pack(ink));
    std::vector<CadVector> polygon{a, b, c};
    for (const auto &depth : depths)
      depth.trim(polygon);
    for (size_t i = 2; i < polygon.size(); ++i)
      emitTriangle({}, polygon[0].x, polygon[0].y, polygon[i-1].x, polygon[i-1].y,
                   polygon[i].x, polygon[i].y, materials.pack(ink));
  }
  // SOLID and TRACE share DWG corner order. Only SOLID has two edge
  // strokes. The internal diagonal is not part of the snap boundary.
  void drawSolid(Mat m, ScenePoint2 a, ScenePoint2 b, ScenePoint2 c, ScenePoint2 d, bool trace) {
    if (fillMode) {
      triangle(m, a.x, a.y, b.x, b.y, c.x, c.y);
      triangle(m, b.x, b.y, d.x, d.y, c.x, c.y);
    }
    if (fillMode && !trace) {
      line(m, a.x, a.y, b.x, b.y);
      line(m, c.x, c.y, d.x, d.y);
    }
    // The boundary follows 1-2-4-3. Skip the repeated corner in a
    // triangular face. snap() carries the OCS elevation and clip state.
    const ScenePoint2 boundary[] = {a, b, d, c};
    for (int i = 0; i < 4; ++i) {
      const auto& p = boundary[i];
      const auto& q = boundary[(i + 1) % 4];
      if (p.x == q.x && p.y == q.y) continue;
      if (!fillMode) line(m, p.x, p.y, q.x, q.y);
      snap(m, p.x, p.y, 0);
      snap(m, (p.x + q.x) / 2, (p.y + q.y) / 2, 1);
    }
  }
  void triangle(Mat m, double x, double y, double u, double v, double a, double b) {
    if (!depths.empty())
      return worldTriangle(transform(m, {x, y, 0}), transform(m, {u, v, 0}), transform(m, {a, b, 0}));
    emitTriangle(m, x, y, u, v, a, b, materials.pack(ink));
  }
  void emitTriangle(Mat m, double x, double y, double u, double v, double a, double b, uint32_t emittedInk,
                    CadClip::Decision groupDecision = CadClip::Decision::Split) {
    if (std::abs((u - x) * (b - y) - (a - x) * (v - y)) < 1e-15)
      return;
    FilledTriangle source{{m.a * x + m.c * y + m.x, m.b * x + m.d * y + m.y, m.a * u + m.c * v + m.x,
                           m.b * u + m.d * v + m.y, m.a * a + m.c * b + m.x, m.b * a + m.d * b + m.y},
                          emittedInk,
                          textFill};
    for (double n : source.p)
      if (!std::isfinite(n) || std::abs(n) > 1e15) {
        skipped["invalid_fill"]++;
        return;
      }
    if (capture) {
      if (captureBudget.accept<FilledTriangle>())
        capture->fills.push_back(source);
      return;
    }
    if (activeClips.empty()) {

      source.order = ++order;
      fills.push_back(source);
      return;
    }
    ++clippedFaces;
    const ClipPoint p0{source.p[0], source.p[1]}, p1{source.p[2], source.p[3]}, p2{source.p[4], source.p[5]};
    // Avoid temporary lists for whole triangles in a single clip.
    if (activeClips.size() == 1) {
      groupedFaces += groupDecision != CadClip::Decision::Split;
      const auto decision = groupDecision == CadClip::Decision::Split
          ? activeClips.front().classify(std::array<ClipPoint,3>{p0,p1,p2})
          : groupDecision;
      if (decision == CadClip::Decision::Discard) return;
      if (decision == CadClip::Decision::Keep) {
        if (std::abs(clipCross(p0,p1,p2)) < 1e-15) return;
        ++directFaces;
        source.order = ++order;
        fills.push_back(source);
        return;
      }
    }
    std::vector<ClipPolygon> pieces{{p0,p1,p2}};
    for (auto &clip : activeClips) {
      std::vector<ClipPolygon> next;
      for (auto &p : pieces) {
        auto clipped = clip.fill(p);
        next.insert(next.end(), clipped.begin(), clipped.end());
      }
      pieces = std::move(next);
      if (pieces.empty())
        return;
    }
    for (auto &p : pieces)
      for (size_t i = 2; i < p.size(); i++) {
        if (std::abs(clipCross(p[0], p[i - 1], p[i])) < 1e-15)
          continue;

        fills.push_back({{p[0].x, p[0].y, p[i - 1].x, p[i - 1].y, p[i].x, p[i].y},
                         emittedInk, textFill, ++order});
      }
  }
  struct OleImage {
    cad_ole::Bitmap bitmap;
    ClipPolygon corners;
    std::vector<ClipPolygon> polygons;
    uint64_t order;
  };
  std::vector<OleImage> oleImages;
  size_t oleImageBytes = 0, oleImageBudget = 0;
  std::map<std::string, std::vector<float>> oleGlyphs;

  void rememberText(const decltype(textTemplates)::key_type &key, TextTemplate &&item);
  template <class Sample> void curveRun(const Mat &m, int n, Sample sample);
  void arc(Mat m, double x, double y, double r, double a, double sweep, int minimum = 1);
  void edge(Mat m, double x, double y, double u, double v, double bulge);
  void polyCenter(Mat m, ScenePolyline *p);
  void hatch(SceneHatch *p, Mat m);
  void text(Mat m, double x, double y, double height,
            double angle, double width, int ha, int va, double wrap = 0, double fitSpan = 0,
            const char *supplied = nullptr, bool frame = false,
            int background = 0, uint32_t backgroundColor = 0, double padding = .1,
            const char *importedStyle = nullptr, uint64_t importedHandle = 0,
            double oblique = 0, uint16_t generation = 0);
  void replay(const std::shared_ptr<BlockTemplate> &mesh, Mat m);
  void drawPoint(CadVector node, Mat m, SceneLayer* layer);
  void recordCutHeight(CadVector a, CadVector b, double x, double y);
  void straight3(Mat m, ScenePoint3 a, ScenePoint3 b);
  void face(Mat m, const std::vector<ScenePoint3> &points);
  void addMask(ClipPolygon world);
  void drawSavedCurve(Mat parent, const struct ProxyCurve &curve);
  void oleBitmap(const cad_ole::Bytes &bytes, ClipPolygon corners, bool maskFrame);
  void olePresentation(cad_ole::View payload, Mat parent);
  void writeOleImages(const std::string &path, double cx, double cy, double scale,
                      const CadMaskIndex &masks);
  void splineSpans(Mat m, int degree, const std::vector<double>& knots,
                   const std::vector<SplinePoint>& cp);
  void drawEllipse(SceneEllipse *p, Mat m);
  void drawCircle(SceneCircle *p, Mat m);
  void drawArc(SceneArc *p, Mat m);
  void drawLightPolyline(ScenePolyline *p, Mat m);
};
