#pragma once
// Keep clipping, tessellation and degenerate-face decisions consistent across
// ARM64 and x86_64. An implicit fused multiply-add changes near-zero tests.
#if defined(__clang__)
#pragma clang fp contract(off)
#endif

#include "engine_host.h"
#include "reader/dwg_arena.h"
#include "scene/fill_spool.h"
#include "scene/block_capture.h"
#include "geometry/nested_spline.h"
#include "geometry/cad_transform.h"
#include "geometry/cad_masks.h"
#include "geometry/snap_curve.h"
#include "geometry/clip_depth.h"
#include "geometry/hatch_reuse.h"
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
extern "C" {
#include "dwg.h"
#include "dwg_api.h"
#include "codepages.h"
char *bit_convert_TU(const BITCODE_TU);
}
#include "scene/placement_style.h"
#include "scene/gpu_materials.h"
namespace geo = opencadcloud::core;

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
void writeBlockInstances(const std::string &path, const std::vector<BlockInstance> &instances, double cx,
                         double cy, double scale, bool parallel);

// One mutable traversal context per decoded drawing. All entity handlers write through
// the same clipping, painter-order, capture and snap primitives.
struct Scene {
  cad_layers::GpuMaterials materials;
  // Track effective layers before the visibility test, including hidden parents.
  // The reader owns these pointers. Only numeric handles survive its teardown.
  std::unordered_set<const Dwg_Object_LAYER *> consultedLayers;
  // Reserved weight 31 carries a per-scene markup slot, palette index and original
  // line weight. Geometry, foreground and snap flags stay intact.
  std::map<uint64_t, unsigned> cloudSlots;
  std::set<uint64_t> penHandles;
  // Reserve one slot for previewing pen cuts. This is a rendering hint only.
  // The writer independently verifies ownership and model-space membership.
  bool tagPen(Dwg_Object *o, Dwg_Object_LAYER *layer) {
    if (!layer || layer->locked || capture || tableSlot || penHandles.size() >= 4096 ||
        o->fixedtype != DWG_TYPE_LWPOLYLINE)
      return false;
    auto e = o->tio.entity;
    auto p = e->tio.LWPOLYLINE;
    if (!p || (p->flag & 512) || p->num_points < 2 || p->num_points > 256 ||
        p->num_bulges || p->const_width || p->num_vertexids || p->elevation || p->thickness ||
        e->color.flag || e->num_reactors || e->linewt > 23)
      return false;
    constexpr unsigned palette[] = {1,2,3,4,5,6,7,8,9,30,40,110,150,200,230};
    unsigned index = 0;
    while (index < 15 && palette[index] != unsigned(e->color.index)) ++index;
    if (index == 15) return false;
    char *name = nullptr;
    int allocated = 0;
    bool match = dwg_dynapi_entity_utf8text(layer,"LAYER","name",&name,&allocated,nullptr) &&
                 name && (!strcasecmp(name,"OpenCadCloud-Drawing") || !strcasecmp(name,"OpenCadCloud"));
    if (allocated) cg_free(name);
    if (!match) return false;
    penHandles.insert(o->handle.value);
    ink = (ink & 0x07000000u) | 0xf8000000u | (32767u << 9) | (index << 5) | (ink >> 27);
    return true;
  }
  unsigned tableSlot = 0, tableCount = 0;

  // Standalone text is saved as MTEXT followed by its rectangular frame.
  // Resolve the neighbour instead of relying on model-space traversal order.
  // The writer independently checks edit eligibility against the original DWG.
  uint64_t textPairHandle(Dwg_Object *o, Dwg_Object_LAYER *layer) const {
    if (!layer || layer->locked || capture || tableSlot || !o->handle.value ||
        o->tio.entity->entmode != 2)
      return 0;
    const bool isText = o->fixedtype == DWG_TYPE_MTEXT;
    if (isText) {
      const auto *label = o->tio.entity->tio.MTEXT;
      if (!label || label->attachment != 5 || o->handle.value == UINT64_MAX)
        return 0;
    } else {
      if (o->fixedtype != DWG_TYPE_LWPOLYLINE)
        return 0;
      const auto *outline = o->tio.entity->tio.LWPOLYLINE;
      if (!outline || outline->num_points != 4 || !(outline->flag & 512))
        return 0;
    }
    const uint64_t handle = isText ? o->handle.value : o->handle.value - 1;
    const auto *other = dwg_resolve_handle_silent(dwg, isText ? handle + 1 : handle);
    if (!other || other->supertype != DWG_SUPERTYPE_ENTITY || !other->tio.entity ||
        other->fixedtype != (isText ? DWG_TYPE_LWPOLYLINE : DWG_TYPE_MTEXT))
      return 0;
    const auto *text = (isText ? o : other)->tio.entity;
    const auto *frame = (isText ? other : o)->tio.entity;
    if (other->tio.entity->entmode != 2 || !text->layer || !frame->layer ||
        text->layer->absolute_ref != frame->layer->absolute_ref ||
        text->color.index != frame->color.index)
      return 0;
    const auto *label = text->tio.MTEXT;
    const auto *outline = frame->tio.LWPOLYLINE;
    if (!label || label->attachment != 5 || label->ins_pt.z || !outline || !outline->points ||
        outline->num_points != 4 || !(outline->flag & 512) || outline->num_bulges ||
        outline->num_widths || outline->const_width || outline->elevation)
      return 0;
    const auto *p = outline->points;
    if (p[0].x == p[2].x || p[0].y == p[2].y || p[1].x != p[2].x || p[1].y != p[0].y ||
        p[3].x != p[0].x || p[3].y != p[2].y || label->ins_pt.x != (p[0].x + p[2].x) / 2 ||
        label->ins_pt.y != (p[0].y + p[2].y) / 2)
      return 0;
    char *name = nullptr;
    int allocated = 0;
    const bool match = dwg_dynapi_entity_utf8text(layer, "LAYER", "name", &name, &allocated, nullptr) &&
                       name && (!strcasecmp(name, "OpenCadCloud-Text") || !strcasecmp(name, "OpenCadCloud"));
    if (allocated)
      cg_free(name);
    return match ? handle : 0;
  }

  void tagCloud(Dwg_Object *o, Dwg_Object_LAYER *layer) {
    if (tableSlot && (o->fixedtype == DWG_TYPE_LINE || o->fixedtype == DWG_TYPE_MTEXT)) {
      int aci = o->tio.entity->color.index;
      if (aci > 0 && aci <= 255)
        ink = (ink & 0x07000000u) | 0xf0000000u | (tableSlot << 8) | unsigned(aci);
      return;
    }
    const auto h = o->handle.value;
    uint64_t key = textPairHandle(o, layer);
    if (!key && o->fixedtype == DWG_TYPE_LWPOLYLINE) {
      auto p = o->tio.entity->tio.LWPOLYLINE;
      if (!p || !(p->flag & 512) || p->num_points != 32 || !p->bulges || p->num_bulges != 32)
        return;
      for (unsigned i = 0; i < 32; i++)
        if (!(std::abs(p->bulges[i] - .414213562373095) <= 1e-8))
          return;
      key = h;
    }
    if (key) {
      if (cloudSlots.size() < 32766)
        cloudSlots.emplace(key, cloudSlots.size() + 1);
    } else {
      if (o->fixedtype != DWG_TYPE_MTEXT || cloudSlots.empty())
        return;
      // A cloud annotation stores its outline first, unlike standalone text.
      key = h - 1;
    }
    auto slot = cloudSlots.find(key);
    if (slot == cloudSlots.end() || slot->second >= 0x8000u)
      return;
    constexpr unsigned palette[] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 30, 40, 110, 150, 200, 230};
    for (unsigned i = 0; i < 15; i++)
      if ((ink & 0xffffff) == dwg_rgb_palette_index(palette[i])) {
        ink = (ink & 0x07000000u) | 0xf8000000u | (slot->second << 9) | (i << 5) | (ink >> 27);
        return;
      }
  }
  HatchReuse hatchReuse;
  NestedSpline nestedSpline;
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
  std::set<uint64_t> registeredTextStyles;
  std::map<std::tuple<std::string, std::string, double, double>, TextTemplate> textTemplates;
  std::map<std::tuple<std::string, std::string, double, double, uint32_t, uint32_t>, std::shared_ptr<BlockTemplate>>
      textMeshes;
  size_t hatchLines = 0, patternLines = 0, hatchCount = 0;
  size_t textMeshBytes = 0;
  // Map iterators stay valid while other entries are inserted or evicted.
  // Rotate full templates so early sheets cannot monopolize the cache.
  std::deque<std::pair<decltype(textTemplates)::iterator, size_t>> textAge;
  size_t textTemplateBytes = 0;
  unsigned textTemplateHits = 0;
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
  void marker(double x, double y, uint32_t color);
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
  bool reserveLargeSnapBuffer = false;
  size_t endpointSnaps = 0, featureSnaps = 0, supplementalSnaps = 0;
  uint64_t droppedSnaps = 0;
  void snap(Mat m, double x, double y, int kind, double z = 0, bool supplemental = false) {
    const int type = kind & 7;
    if (snapExcluded || type == 3)
      return;
    // Block capture is local and must remain independent of scene quotas.
    auto &used = supplemental ? supplementalSnaps : (type == 0 ? endpointSnaps : featureSnaps);
    if (!capture && used >= (supplemental ? recoveredLimit : primaryLimit)) {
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
    // Dense scenes otherwise copy tens of MiB during successive vector growth.
    // Reserve address space only after substantial use. Construct points on demand.
    if (reserveLargeSnapBuffer && snaps.size() == 262144) {
      try {
        snaps.reserve(2 * primaryLimit + recoveredLimit);
      } catch (const std::bad_alloc &) { /* Keep ordinary vector growth available. */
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
  Dwg_Data *dwg;
  std::ofstream spool;
  line_spool::Writer packedLines{spool};
  size_t segments = 0, maxSegments = 0;
  double minx = 0, miny = 0, maxx = 0, maxy = 0;
  uint32_t ink = 0x1ffffff;
  std::map<std::string, int> skipped;
  std::set<unsigned> stack;
  unsigned visited = 0;
  void worldLine(CadVector a, CadVector b) {
    for (const auto &depth : depths)
      if (!depth.trim(a, b))
        return;
    const auto flags = snapExcluded ? (leaderCrossing ? 0x4000000u : 0x2000000u) : 0u;
    emitLine({}, a.x, a.y, b.x, b.y, materials.pack(ink | flags));
  }
  void line(Mat m, double x, double y, double u, double v) {
    if (!depths.empty())
      return worldLine(transform(m, {x, y, 0}), transform(m, {u, v, 0}));
    const auto flags = snapExcluded ? (leaderCrossing ? 0x4000000u : 0x2000000u) : 0u;
    emitLine(m, x, y, u, v, materials.pack(ink | flags));
  }
  // Mesh replay and mask expansion supply a previously packed material.
  void emitLine(Mat m, double x, double y, double u, double v, uint32_t emittedInk) {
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
    };
    if (activeClips.empty()) {
      emit({q[0], q[1], q[2], q[3]});
      return;
    }
    std::vector<Edge2> pieces{{q[0], q[1], q[2], q[3]}};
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
  bool plane(BITCODE_BE e) { return std::abs(e.x) < 1e-8 && std::abs(e.y) < 1e-8 && std::isfinite(e.z); }
  Mat ocs(Mat m, BITCODE_BE e) { return e.z < 0 ? mul(m, Mat{-1, 0, 0, 1, 0, 0}) : m; }
  bool validExtrusion(BITCODE_BE e) {
    double n = hypot(hypot(e.x, e.y), e.z);
    return std::isfinite(n) && n > 1e-15;
  }
  Mat projectedOcs(Mat m, BITCODE_BE e, double elevation) {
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
  void triangle(Mat m, double x, double y, double u, double v, double a, double b) {
    if (!depths.empty())
      return worldTriangle(transform(m, {x, y, 0}), transform(m, {u, v, 0}), transform(m, {a, b, 0}));
    emitTriangle(m, x, y, u, v, a, b, materials.pack(ink));
  }
  void emitTriangle(Mat m, double x, double y, double u, double v, double a, double b, uint32_t emittedInk) {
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
    std::vector<ClipPolygon> pieces{
        {{source.p[0], source.p[1]}, {source.p[2], source.p[3]}, {source.p[4], source.p[5]}}};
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
  template <class T>
  void singleText(T *p, const char *type, const char *field, Mat m, const char *overrideText = nullptr) {
    if (!validExtrusion(p->extrusion)) {
      skipped[std::string(type) + "_invalid_extrusion"]++;
      return;
    }
    m = projectedOcs(m, p->extrusion, p->elevation);
    const int ha = p->horiz_alignment, va = p->vert_alignment;
    const bool fit = ha == 3 || ha == 5;
    auto at = fit || (!ha && !va) ? p->ins_pt : p->alignment_pt;
    double dx = p->alignment_pt.x - p->ins_pt.x, dy = p->alignment_pt.y - p->ins_pt.y;
    double span = fit ? hypot(dx, dy) : 0;
    double angle = span > 1e-12 ? atan2(dy, dx) : p->rotation;
    text(p, type, field, m, at.x, at.y, p->height, angle, p->width_factor ? p->width_factor : 1, ha, va, 0,
         span, overrideText, p->style);
  }
  uint32_t resolve(const Dwg_Color &c, uint32_t layer, uint32_t blockColor) {
    const auto &color = placementBookColor(c, [&](BITCODE_H ref) { return dwg_ref_object(dwg, ref); });
    return placementColor(color, layer, blockColor, dwg_rgb_palette_index);
  }
  bool zeroLayer(Dwg_Object_LAYER *l) {
    if (!l || !l->name)
      return false;
    if (dwg->header.version >= R_2007) {
      auto n = (const uint16_t *)l->name;
      return n[0] == '0' && n[1] == 0;
    }
    return l->name[0] == '0' && l->name[1] == 0;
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

  unsigned coordinateSlot(Dwg_Object *insert, Dwg_Object_BLOCK_HEADER *b);
  bool pushClip(Dwg_Object* insert, Mat m);
  void rememberText(const decltype(textTemplates)::key_type &key, TextTemplate &&item);
  template <class Sample> void curveRun(const Mat &m, int n, Sample sample);
  void arc(Mat m, double x, double y, double r, double a, double sweep, int minimum = 1);
  void edge(Mat m, double x, double y, double u, double v, double bulge);
  void polyCenter(Mat m, Dwg_Entity_LWPOLYLINE *p);
  void hatch(Dwg_Entity_HATCH *p, Mat m);
  void text(void *entity, const char *type, const char *field, Mat m, double x, double y, double height,
            double angle, double width, int ha, int va, double wrap = 0, double fitSpan = 0,
            const char *supplied = nullptr, BITCODE_H suppliedStyle = nullptr, bool frame = false,
            int background = 0, uint32_t backgroundColor = 0, double padding = .1);
  void replay(const std::shared_ptr<BlockTemplate> &mesh, Mat m);
  void block(Dwg_Object *b, Mat m, uint32_t blockColor = 0x1ffffff, Dwg_Object_LAYER *inherited = nullptr);
  void entity(Dwg_Object *o, Mat m, uint32_t blockColor, Dwg_Object_LAYER *inherited);
  void straight3(Mat m, BITCODE_3BD a, BITCODE_3BD b);
  void face(Mat m, const std::vector<BITCODE_3BD> &points);
  void mesh(Dwg_Object *o, Mat m);
  void arrow(Mat m, CadVector at, CadVector toward, double size, BITCODE_H handle, Dwg_Object_LAYER *layer);
  void leader(Dwg_Entity_LEADER *p, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor);
  void leaderSpline(Mat m, const std::vector<CadVector> &vertices);
  void multiLeader(Dwg_Entity_MULTILEADER *p, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor);
  void multiInsert(Dwg_Object *o, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor);
  void wipeout(Dwg_Entity_WIPEOUT *p, Mat m);
  void addMask(ClipPolygon world);
  void solidWires(Dwg_Entity__3DSOLID *p, Mat m);
  bool proxy(const unsigned char *data, size_t size, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor,
             void *owner);
  void mline(Dwg_Entity_MLINE *p, Mat m, uint32_t blockColor);
  bool tchDimension(Dwg_Object *o, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor);
  void oleBitmap(const cad_ole::Bytes &bytes, ClipPolygon corners, bool maskFrame);
  void ole(Dwg_Entity_OLE2FRAME *source, Mat parent);
  void writeOleImages(const std::string &path, double cx, double cy, double scale,
                      const CadMaskIndex &masks);
  void insert(Dwg_Object *o, Mat m, Dwg_Object_LAYER *layer, uint32_t blockColor);
  void drawSpline(Dwg_Object *o, Mat m);
  void drawEllipse(Dwg_Entity_ELLIPSE *p, Mat m);
  void drawCircle(Dwg_Entity_CIRCLE *p, Mat m);
  void drawArc(Dwg_Entity_ARC *p, Mat m);
  void drawLightPolyline(Dwg_Entity_LWPOLYLINE *p, Mat m);
  void drawPolyline2D(Dwg_Object *o, Mat m);
  void drawPolyline3D(Dwg_Object *o, Mat m);
  void drawDimension(Dwg_DIMENSION_common *p, Mat m, Dwg_Object_LAYER *layer);
  void drawMText(Dwg_Entity_MTEXT *p, Mat m, uint32_t blockColor);
};
