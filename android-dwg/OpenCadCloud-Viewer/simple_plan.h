#pragma once

#include "scene/scene.h"
#include "imported_hatch.h"
#include "geometry/point_marker.h"
#include "geometry/cad_fit.h"
#include "geometry/proxy_curve.h"
#include "imported_polyline.h"
#include "coordinate_schedule.h"
#include "authored_dimension.h"
#include <algorithm>
#include <array>
#include <cstdint>
#include <cstring>
#include <limits>
#include <map>
#include <optional>
#include <set>
#include <stdexcept>
#include <string>
#include <string_view>
#include <utility>
#include <vector>

// OCC1 is app-authored. OCR and its styled OCS variant are read-only.
// The layer table borrows this plan's storage until teardown.
struct SimplePlan {
  friend class LargeScene;  // Share polygon validation with indexed XCLIP records.
  struct WorkingView { double x, y, halfSpan; };
 private:
  struct Reader {
    const std::vector<uint8_t>& bytes;
    size_t offset = 0;

    uint64_t little(size_t count) {
      if (count > bytes.size() - offset)
        throw std::invalid_argument("Truncated OCC1 packet");
      uint64_t value = 0;
      for (size_t i = 0; i < count; ++i)
        value |= uint64_t(bytes[offset++]) << (8 * i);
      return value;
    }

    double number(double limit = 1e8) {
      const uint64_t bits = little(8);
      double value;
      static_assert(sizeof(value) == sizeof(bits) && std::numeric_limits<double>::is_iec559);
      std::memcpy(&value, &bits, sizeof(value));
      if (!std::isfinite(value) || std::abs(value) > limit)
        throw std::invalid_argument("Invalid OCC1 coordinate or size");
      return value;
    }

    ScenePoint3 point() { return {number(), number(), number()}; }

    std::string labelValue(size_t limit = 1024) {
      const size_t count = little(2);
      if (!count || count > limit || count > bytes.size() - offset)
        throw std::invalid_argument("Invalid label length");
      // The Rust encoder supplies a UTF-8 str. Keep the original bytes for NativeText.
      const char* start = reinterpret_cast<const char*>(bytes.data() + offset);
      for (size_t i = 0; i < count; ++i)
        if (bytes[offset + i] < 32 && !(limit == 8191 && bytes[offset + i] == '\t')) throw std::invalid_argument("Invalid label control");
      offset += count;
      return std::string(start, count);
    }

    std::string ascii(bool allowEmpty = false) {
      const size_t count = little(2);
      if ((!count && !allowEmpty) || count > bytes.size() - offset)
        throw std::invalid_argument("Invalid OCC1 string length");
      for (size_t i = 0; i < count; ++i) {
        const uint8_t c = bytes[offset + i];
        if (c < 32 || c > 126)
          throw std::invalid_argument("Unsupported OCC1 character");
      }
      const char* start = reinterpret_cast<const char*>(bytes.data() + offset);
      offset += count;
      return std::string(start, count);
    }
  };

  static uint32_t indexedInk(unsigned index) {
    return index == 7 ? 0x1ffffffu : aciRgb(index);
  }

  struct DisplayStyle {
    uint32_t value = 0;
    uint8_t kind = 0, weight = 29;

    void read(Reader& reader, bool layer) {
      kind = reader.little(1);
      value = reader.little(4);
      weight = reader.little(1);
      const bool valid = (kind == 0 && !layer && value == 0) ||
                         (kind == 1 && value >= 1 && value <= 255) ||
                         (kind == 2 && value <= 0xffffff);
      if (!valid || !(weight <= 23 || weight == 31 || (!layer && weight == 29)))
        throw std::invalid_argument("Invalid OCS color or line weight");
    }

    uint32_t ink(const SceneLayer* layer) const {
      const auto code = weight == 29 ? (layer->linewt & 31u) : weight;
      return color(layer->ink) | ((code <= 23 ? code : 0u) << 27);
    }

    uint32_t color(uint32_t inherited) const {
      return kind == 2 ? value : kind == 1 ? indexedInk(value) : inherited;
    }
  };

  // Layer names are consumed as zero-terminated UTF-16 by the native DWG
  // inventory. Validate surrogate pairs before exposing that storage.
  static std::vector<uint16_t> readLayerName(Reader& reader) {
    const auto count = reader.little(2);
    if (!count || count > 128) throw std::invalid_argument("Invalid OCS layer name length");
    std::vector<uint16_t> units;
    bool needLow = false;
    for (size_t i = 0; i < count; ++i) {
      const auto unit = static_cast<uint16_t>(reader.little(2));
      const bool low = unit >= 0xdc00 && unit <= 0xdfff;
      if (unit < 32 || (unit >= 127 && unit < 160) || low != needLow)
        throw std::invalid_argument("Invalid OCS layer name");
      needLow = unit >= 0xd800 && unit <= 0xdbff;
      units.push_back(unit);
    }
    if (needLow) throw std::invalid_argument("Truncated OCS layer name");
    return units;
  }

  enum class LayerRole { Base, Draft, Pen, Box, Cloud, Schedule, Dimension };
  struct Layer {
    uint64_t handle = 0;
    std::vector<uint16_t> name;
    bool zero = false;
    LayerRole role = LayerRole::Base;
    DisplayStyle display;
    SceneLayer data{};
  };

  static bool importedLayer(const Layer& layer, std::string_view name) {
    return layer.name.size() == name.size() + 1 &&
           std::equal(name.begin(), name.end(), layer.name.begin()) &&
           !layer.data.off && !layer.data.frozen && !layer.data.locked &&
           layer.display.kind == 1 && layer.display.value == 1 && layer.display.weight == 17;
  }

  static constexpr std::array<uint8_t, 15> palette{1, 2, 3, 4, 5, 6, 7, 8, 9, 30, 40, 110, 150, 200, 230};
  static bool paletteColor(uint32_t color) {
    return std::find(palette.begin(), palette.end(), color) != palette.end();
  }

  enum class Kind : uint8_t { Line = 1, Circle = 2, Text = 3, DraftLine = 4, Pen = 5, Label = 6, Hatch = 7, Arc = 8, Ellipse = 9, Polyline = 10, Node = 11, Box = 12, Cloud = 13, Schedule = 14, AuthoredDimension = 15, Solid = 16, Trace = 17, SavedCurves = 18, Face3D = 19, Spline = 20, Path3D = 21, IndexedMesh = 22, StandaloneText = 23 };
  static constexpr bool isNote(Kind kind) {
    return kind == Kind::Box || kind == Kind::StandaloneText || kind == Kind::Cloud;
  }
  struct Pen {
    uint64_t handle;
    uint32_t ink;
    std::vector<ScenePoint2> points;
    std::vector<SceneWidth> widths;
  };

  static constexpr size_t maxDepth = 12;
  struct InsertClip {
    CadClip boundary;
    DisplayStyle frame;
    std::optional<ClipDepth> depth;
    size_t end = 0;  // Exclusive end of one contiguous top-level placement.
  };

  struct Entity {
    Kind kind;
    DisplayStyle display;
    uint64_t sourceHandle = 0, placementHandle = 0;
    uint64_t clipHandle = 0;
    size_t layer;
    uint8_t depth = 0;
    std::array<uint8_t, maxDepth> parentLayers{};
    ScenePoint3 start{}, end{};
    double size = 0;
    double startAngle = 0, endAngle = 0;
    bool dimension = false;
    uint64_t lineType = 0;
    double patternScale = 1;
    std::vector<double> pattern;
    uint8_t color = 0;
    size_t scheduleIndex = 0, penIndex = 0, hatchIndex = 0, polylineIndex = 0;
    size_t dimensionIndex = 0, solidIndex = 0, localFrameIndex = 0, savedIndex = 0;
    std::string value, style, font;
    double width = 1, rotation = 0, wrap = 0, fitSpan = 0, oblique = 0;
    uint8_t generation = 0;
    uint8_t attachment = 0, horizontal = 0, vertical = 0;
  };

  bool styled = false;
  bool blankAuthored = false;
  bool blankExternal = false;
  std::optional<WorkingView> workingView;
  ScenePoint3 extentMin{}, extentMax{};
  uint16_t units = 0;
  std::optional<uint16_t> pointMode;
  std::optional<uint8_t> annotationFont;
  double pointSize = 0;
  size_t currentLayer = 0;
  std::vector<Layer> layers;
  std::vector<Entity> entities;
  std::vector<Mat> localFrames;

  // A placed node, curve or label carries a world anchor and two local basis
  // columns. Move the anchor into the translation once, before rendering.
  Mat readLocalFrame(Reader& reader, Entity& entity) {
    Mat frame{reader.number(), reader.number(), reader.number(), reader.number(),
              entity.start.x, entity.start.y};
    entity.localFrameIndex = localFrames.size();
    localFrames.push_back(frame);
    entity.start.x = entity.start.y = 0;
    return frame;
  }

  Mat localFrame(const Entity& entity) const {
    return entity.depth && !entity.dimension ? localFrames.at(entity.localFrameIndex) : Mat{};
  }

  std::vector<Pen> pens;
  std::vector<CoordinateSchedule> schedules;
  std::vector<AuthoredDimension> dimensions;
  std::vector<std::array<ScenePoint2, 32>> clouds;
  std::vector<ImportedHatch> hatches;
  struct SolidFace { double elevation; std::array<ScenePoint2, 4> corners; };
  std::vector<SolidFace> solids;
  std::vector<std::array<ScenePoint3, 4>> faces;
  static constexpr size_t maxSplinePoints = 2048;
  struct ImportedSpline {
    unsigned degree = 0;
    std::vector<SplinePoint> points;
    std::vector<double> knots;
    SplinePoint start{}, end{};
  };
  std::vector<ImportedSpline> splines;
  std::vector<std::vector<ProxyCurve>> savedCurves;
  std::vector<ImportedPolyline> polylines;
  struct Path3D {
    bool closed;
    std::vector<ScenePoint3> points;
  };
  std::vector<Path3D> paths3D;
  struct IndexedMesh {
    std::vector<CadVector> points;
    std::vector<std::array<uint16_t, 4>> faces;
  };
  std::vector<IndexedMesh> meshes;
  struct MeshBudget {
    size_t vertices = 16384, faces = 16384;
    void consume(size_t n, size_t f) {
      if (n < 3 || !f || n > vertices || f > faces)
        throw std::invalid_argument("Invalid mesh size");
      vertices -= n;
      faces -= f;
    }
  };
  std::map<uint64_t, InsertClip> clips;

  size_t layerIndex(uint64_t handle) const {
    for (size_t i = 0; i < layers.size(); ++i)
      if (layers[i].handle == handle) return i;
    throw std::invalid_argument("Unknown OCC1 layer");
  }

  // All views are confined to parse(). The packet outlives this index, and
  // no path bytes or INSERT transforms are needed once the layers are known.
  struct ImportIndex {
    std::map<uint64_t, size_t> insertLayers;
    std::set<uint64_t> members, directMembers;
    std::set<std::string_view> identities;
  };

  // A crossing or collapsed ring has no unambiguous inside for picking.
  // Bound the pairwise edge check by the packet limit of 128 vertices.
  static bool validBoundary(const ClipPolygon& ring) {
    if (ring.size() < 3) return false;
    auto disjoint = [](double a, double b, double c, double d) {
      return std::max(a, b) < std::min(c, d) || std::max(c, d) < std::min(a, b);
    };
    double area = 0;
    for (size_t i = 0; i < ring.size(); ++i) {
      const auto a = ring[i], b = ring[(i + 1) % ring.size()];
      area += clipCross(ring.front(), a, b);
      for (size_t j = i + 2; j < ring.size(); ++j) {
        if (i == 0 && j + 1 == ring.size()) continue;
        const auto c = ring[j], d = ring[(j + 1) % ring.size()];
        if (disjoint(a.x, b.x, c.x, d.x) || disjoint(a.y, b.y, c.y, d.y)) continue;
        if (clipCross(a, b, c) * clipCross(a, b, d) <= 0 &&
            clipCross(c, d, a) * clipCross(c, d, b) <= 0)
          return false;
      }
    }
    return std::abs(area) > 1e-15;
  }

  void readClips(Reader& reader, const std::set<uint64_t>& layerHandles) {
    const size_t count = reader.little(4);
    if (!count || count > 128) throw std::invalid_argument("Invalid OCR3 clip count");
    for (size_t i = 0; i < count; ++i) {
      const uint64_t handle = reader.little(8);
      if (!handle || layerHandles.count(handle) || clips.count(handle))
        throw std::invalid_argument("Invalid OCR3 clip handle");
      auto& clip = clips[handle];
      const auto flags = reader.little(1);
      if (flags > 7) throw std::invalid_argument("Invalid OCR3 clip flags");
      clip.boundary.inverted = (flags & 1) != 0;
      const double high = reader.number();
      const double low = reader.number();
      if (flags & 6) {
        // OCR3 carries signed world Z limits, including the lower plane.
        // Absent planes retain ClipDepth's infinite defaults.
        auto& depth = clip.depth.emplace();
        depth.axis = {0, 0, 1};
        if (flags & 2) depth.high = high;
        if (flags & 4) depth.low = low;
        if (depth.low > depth.high) throw std::invalid_argument("Reversed OCR3 depth planes");
      }
      const size_t vertices = reader.little(2);
      if (vertices < 3 || vertices > 128) throw std::invalid_argument("Invalid OCR3 boundary size");
      clip.boundary.polygon.reserve(vertices);
      for (size_t vertex = 0; vertex < vertices; ++vertex)
        clip.boundary.polygon.push_back({reader.number(), reader.number()});
      if (styled) clip.frame.read(reader, true);
      clip.boundary.prepare(3 * 128 * 128);
      if (!validBoundary(clip.boundary.polygon))
        throw std::invalid_argument("Invalid OCR3 boundary");
      // Retain the prepared regions for wide polyline strip triangles.
    }
  }

  void readPlacement(Reader& reader, Entity& entity, const std::set<uint64_t>& layerHandles,
                     ImportIndex& index) const {
    const size_t begin = reader.offset;
    entity.depth = static_cast<uint8_t>(reader.little(1));
    if (entity.depth > maxDepth) throw std::invalid_argument("Excessive OCR2 INSERT depth");
    std::array<uint64_t, maxDepth> ancestors{};
    for (size_t i = 0; i < entity.depth; ++i) {
      const uint64_t insert = reader.little(8);
      if (!insert || layerHandles.count(insert) || index.members.count(insert) ||
          std::find(ancestors.begin(), ancestors.begin() + i, insert) != ancestors.begin() + i)
        throw std::invalid_argument("Invalid OCR2 INSERT handle");
      ancestors[i] = insert;
      if (!i) entity.placementHandle = insert;
      const size_t actual = layerIndex(reader.little(8));
      const auto [known, added] = index.insertLayers.emplace(insert, actual);
      if (!added && known->second != actual)
        throw std::invalid_argument("Conflicting OCR2 INSERT layer");
      // As in Scene::entity, an inner INSERT on layer 0 inherits its parent.
      entity.parentLayers[i] = i && layers[actual].zero
                                   ? entity.parentLayers[i - 1]
                                   : static_cast<uint8_t>(actual);
      const auto row = reader.little(2);
      const auto column = reader.little(2);
      if (clips.count(insert)) {
        if (i != 0) throw std::invalid_argument("Nested OCR3 clipping filter");
        entity.clipHandle = insert;
      }
      if (entity.clipHandle && (row || column))
        throw std::invalid_argument("Unsupported clipped OCR3 array");
    }
    entity.sourceHandle = reader.little(8);
    if (!entity.sourceHandle || layerHandles.count(entity.sourceHandle) ||
        index.insertLayers.count(entity.sourceHandle))
      throw std::invalid_argument("Invalid OCR2 member handle");
    // A definition may be placed repeatedly. A direct drawing member must
    // never share its identity with another placement or a nested leaf.
    if (index.directMembers.count(entity.sourceHandle) ||
        (!entity.depth && index.members.count(entity.sourceHandle)))
      throw std::invalid_argument("Conflicting direct member handle");
    if (!entity.depth) index.directMembers.insert(entity.sourceHandle);
    index.members.insert(entity.sourceHandle);
    // Fixed-width, canonical LE fields give each instance an exact key. The
    // actual layer is invariant per INSERT, so it cannot mask a duplicate.
    const char* key = reinterpret_cast<const char*>(reader.bytes.data() + begin);
    if (!index.identities.emplace(key, reader.offset - begin).second)
      throw std::invalid_argument("Duplicate OCR2 member placement");
  }

  static Pen readPen(Reader& reader, std::set<uint64_t>& handles, const Entity* imported) {
    Pen pen{};
    pen.handle = reader.little(8);
    // Android's saved-stroke catalog uses positive signed Long handles.
    // The external packet already claimed its source handle in the entity header.
    if (!pen.handle || pen.handle > INT64_MAX ||
        (imported ? pen.handle != imported->sourceHandle : !handles.insert(pen.handle).second))
      throw std::invalid_argument("Invalid OCC1 pen handle");
    const auto color = static_cast<uint8_t>(reader.little(1));
    const auto weight = static_cast<uint8_t>(reader.little(1));
    const auto aci = std::find(palette.begin(), palette.end(), color);
    if (aci == palette.end() || weight > 23)
      throw std::invalid_argument("Invalid OCC1 pen style");
    if (imported && (imported->display.kind != 1 || imported->display.value != color ||
                     imported->display.weight != weight))
      throw std::invalid_argument("Conflicting OCS1 pen style");
    // The eraser preview reserves slot 32767. Keep the foreground bit for ACI 7.
    const auto index = static_cast<uint32_t>(aci - palette.begin());
    pen.ink = 0xf8000000u | (32767u << 9) | (index << 5) | weight |
              (color == 7 ? 0x01000000u : 0u);
    const size_t count = reader.little(2);
    if (count < 2 || count > 256)
      throw std::invalid_argument("Invalid OCC1 pen vertex count");
    pen.points.reserve(count);
    pen.widths.reserve(count);
    bool hasWidths = false;
    for (size_t i = 0; i < count; ++i) {
      const ScenePoint2 point{reader.number(), reader.number()};
      const SceneWidth width{reader.number(), reader.number()};
      if (i && point.x == pen.points.back().x && point.y == pen.points.back().y)
        throw std::invalid_argument("Duplicate adjacent OCC1 pen vertices");
      if (width.start < 0 || width.end < 0 || (i && pen.widths.back().end != width.start))
        throw std::invalid_argument("Invalid OCC1 pen widths");
      hasWidths |= width.start != 0 || width.end != 0;
      pen.points.push_back(point);
      pen.widths.push_back(width);
    }
    // A fixed-weight stroke has no DWG width table. Pressure strokes use
    // continuous full widths in drawing units, with a zero lineweight index.
    if (!hasWidths) {
      if (imported && !weight) throw std::invalid_argument("Missing OCS1 pen widths");
      pen.widths.clear();
    } else if (weight != 0 ||
               (imported && pen.widths.back().start != pen.widths.back().end) ||
               std::any_of(pen.widths.begin(), pen.widths.end(), [](auto w) { return w.start <= 0; })) {
      throw std::invalid_argument("Invalid OCC1 pressure stroke");
    }
    return pen;
  }

  static void drawPen(Scene& scene, const SceneLayer& layer, Pen& pen) {
    if (layer.locked || scene.capture || scene.tableSlot || scene.penHandles.size() >= 8192 ||
        pen.points.size() > scene.penVerticesLeft || !scene.penHandles.insert(pen.handle).second)
      throw std::runtime_error("OCC1 pen identity could not be retained");
    scene.penVerticesLeft -= pen.points.size();
    scene.ink = pen.ink;
    // Borrow only the validated coordinates and widths for the shared strip
    // and centerline geometry, including endpoint and midpoint snaps.
    ScenePolyline path{};
    path.extrusion.z = 1;
    path.num_points = static_cast<uint32_t>(pen.points.size());
    path.points = pen.points.data();
    if (!pen.widths.empty()) {
      path.flag = 32;  // per-vertex widths, open path
      path.num_widths = path.num_points;
      path.widths = pen.widths.data();
    }
    scene.drawLightPolyline(&path, {});
  }

 public:
  bool isBlankAuthored() const { return blankAuthored; }
  bool isBlankExternal() const { return blankExternal; }
  const std::optional<WorkingView>& savedCamera() const { return workingView; }
  SimplePlan() = default;
  SimplePlan(const SimplePlan&) = delete;
  SimplePlan& operator=(const SimplePlan&) = delete;
  SimplePlan(SimplePlan&&) = default;
  SimplePlan& operator=(SimplePlan&&) = default;

  // Preflight a copy of the cursor before reserving the entity vector.
  // Admit only unplaced, continuous geometry with bounded expansion.
  // Match external.rs, including the conservative ArcSamples bound.
  static void checkDense(Reader cursor, size_t count, bool styled) {
    MeshBudget meshBudget;
    size_t segments = 0, boxes = 0, frames = 0, textBytes = 0, splineBudget = maxSplinePoints;
    const size_t prefix = 8 + (styled ? 6 : 0);
    for (size_t i = 0; i < count; ++i) {
      if (cursor.bytes.size() - cursor.offset <= prefix)
        throw std::invalid_argument("Missing direct geometry tag");
      cursor.offset += prefix;
      const auto kind = static_cast<Kind>(cursor.little(1));
      cursor.little(8); // Layer handle
      size_t numbers;
      switch (kind) {
        case Kind::StandaloneText:
        case Kind::Box: {
          // Only framed text represents a second source entity.
          if (kind == Kind::Box) {
            ++frames;
            segments += 4;
          }
          if (!styled || ++boxes > 256 || count + frames > 8192)
            throw std::invalid_argument("Invalid dense box count");
          cursor.little(8);
          cursor.little(1);
          for (int j = 0; j < 5; ++j) cursor.number();
          const size_t length = cursor.little(2);
          textBytes += length;
          if (!length || length > 8191 || textBytes > 8192 || cursor.bytes.size() - cursor.offset < length)
            throw std::invalid_argument("Invalid dense box text");
          cursor.offset += length;
          numbers = 0;
          break;
        }
        case Kind::Pen: {
          if (!styled) throw std::invalid_argument("Missing dense stroke style");
          // The full parse checks the repeated handle, palette and pressure
          // widths. Price every edge as a tapered strip before allocating.
          cursor.little(8);
          cursor.little(2);
          const size_t vertices = cursor.little(2);
          if (vertices < 2 || vertices > 256)
            throw std::invalid_argument("Invalid dense stroke size");
          numbers = 4 * vertices;
          segments += 4 * (vertices - 1);
          break;
        }
        case Kind::IndexedMesh: {
          const size_t n = cursor.little(2), f = cursor.little(2);
          meshBudget.consume(n, f);
          numbers = 3 * n + f; // Four 16-bit indices occupy one double's worth of bytes.
          segments += 4 * f;
          break;
        }
        case Kind::Path3D: {
          const size_t closed = cursor.little(1), n = cursor.little(2);
          if (closed > 1 || n < 2 + closed || n > 4096)
            throw std::invalid_argument("Invalid dense 3D polyline");
          numbers = 3 * n;
          segments += n;
          break;
        }
        case Kind::Polyline:
          numbers = 0;
          segments += ImportedPolyline::readPayload(cursor, nullptr);
          break;
        case Kind::Line: numbers = 6; segments += 1; break;
        case Kind::Circle:
          numbers = 4;
          segments += geo::ArcSamples(0, 2 * M_PI, 1).segments();
          break;
        case Kind::Arc:
        case Kind::Ellipse: {
          // Read the original interval, including any wrap across zero.
          for (int j = 0; j < (kind == Kind::Arc ? 4 : 6); ++j) cursor.number();
          const double start = cursor.number();
          const double span = cursor.number() - start;
          if (!span || span <= -2 * M_PI || span > 2 * M_PI)
            throw std::invalid_argument("Invalid dense curve interval");
          segments += geo::ArcSamples(start, span < 0 ? span + 2 * M_PI : span, 1).segments();
          numbers = 0;
          break;
        }
        case Kind::Node: numbers = 5; segments += 32; break;
        case Kind::Solid:
        case Kind::Trace: numbers = 9; segments += 4; break;
        case Kind::Spline: {
          const size_t degree = cursor.little(1), n = cursor.little(2);
          if (degree > 15 || n < 2 || n <= degree || n > splineBudget)
            throw std::invalid_argument("Invalid dense spline budget");
          splineBudget -= n;
          numbers = 3 * n + (degree ? n + degree + 1 : 4);
          // A repeated knot can only reduce the number of nonempty spans.
          segments += 32 * (n - (degree ? degree : 1));
          break;
        }
        case Kind::Face3D: numbers = 12; segments += 4; break;
        default: throw std::invalid_argument("Unsupported direct geometry tag");
      }
      const size_t size = numbers * 8;
      if (segments > 65536 || cursor.bytes.size() - cursor.offset < size)
        throw std::invalid_argument("Invalid direct geometry budget or record size");
      cursor.offset += size;
    }
    if (cursor.offset != cursor.bytes.size())
      throw std::invalid_argument("Trailing direct geometry data");
  }

  static SimplePlan parse(const std::vector<uint8_t>& bytes) {
    const bool styled = bytes.size() >= 4 && std::memcmp(bytes.data(), "OCS", 3) == 0;
    const bool external = bytes.size() >= 4 && (styled || std::memcmp(bytes.data(), "OCR", 3) == 0)
                          && bytes[3] >= '1' && bytes[3] <= '3';
    const bool placed = external && bytes[3] >= '2';
    const bool clipped = external && bytes[3] == '3';
    if (bytes.size() > 8 * 1024 * 1024 || bytes.size() < 4 || (!external && std::memcmp(bytes.data(), "OCC1", 4)))
      throw std::invalid_argument("Invalid OCC1 packet");
    Reader reader{bytes, 4};
    SimplePlan plan;
    plan.styled = styled;
    const auto units = reader.little(4);
    if (units > std::numeric_limits<uint16_t>::max())
      throw std::invalid_argument("Invalid OCC1 drawing units");
    plan.units = static_cast<uint16_t>(units);
    const auto current = reader.little(8);
    if (styled) {
      plan.extentMin = {reader.number(1e15), reader.number(1e15), 0};
      plan.extentMax = {reader.number(1e15), reader.number(1e15), 0};
    }
    const size_t layerCount = reader.little(4);
    if (layerCount == 0 || layerCount > (external ? 64u : 10u))
      throw std::invalid_argument("Invalid OCC1 layer count");
    std::set<std::vector<uint16_t>> names;
    std::set<uint64_t> handles;
    plan.layers.resize(layerCount);
    for (auto& layer : plan.layers) {
      layer.handle = reader.little(8);
      const auto name = styled ? std::string{} : reader.ascii();
      if (styled) {
        layer.name = readLayerName(reader);
        const auto flags = reader.little(1);
        if (flags > 7) throw std::invalid_argument("Invalid OCS layer flags");
        layer.data.off = flags & 1;
        layer.data.frozen = (flags >> 1) & 1;
        layer.data.locked = (flags >> 2) & 1;
        layer.display.read(reader, true);
      } else if (external) {
        if (name.size() > 128) throw std::invalid_argument("Invalid import layer");
      } else if (name == "OpenCadCloud")
        layer.role = LayerRole::Draft;
      else if (name == "OpenCadCloud-Drawing")
        layer.role = LayerRole::Pen;
      else if (name == "OpenCadCloud-Coordinate")
        layer.role = LayerRole::Schedule;
      else if (name == "OpenCadCloud-Dimension")
        layer.role = LayerRole::Dimension;
      else if (name == "OpenCadCloud-Markup")
        layer.role = LayerRole::Cloud;
      else if (name == "OpenCadCloud-Text")
        layer.role = LayerRole::Box;
      else if (name != "0" && name != "DUVAR" && name != "AKS" && name != "YAZI")
        throw std::invalid_argument("Unsupported OCC1 layer");
      if (!styled) layer.name.assign(name.begin(), name.end());
      if (!layer.handle || !handles.insert(layer.handle).second || !names.insert(layer.name).second)
        throw std::invalid_argument("Invalid OCC1 layer identity");
      layer.zero = layer.name.size() == 1 && layer.name.front() == '0';
      layer.name.push_back(0);
    }
    if (!names.count(std::vector<uint16_t>{'0'})) throw std::invalid_argument("Missing OCC1 layer 0");
    plan.currentLayer = plan.layerIndex(current);
    if (clipped) plan.readClips(reader, handles);
    // This tag cannot be a valid entity count. Older packets omit it.
    if (external && bytes.size() - reader.offset >= 4 &&
        std::memcmp(bytes.data() + reader.offset, "VPT1", 4) == 0) {
      reader.offset += 4;
      WorkingView view{reader.number(1e15), reader.number(1e15), reader.number(1e15)};
      if (view.halfSpan <= 0) throw std::invalid_argument("Invalid VPT1 size");
      plan.workingView = view;
    }
    // An empty import needs an explicit proof from the complete DWG traversal.
    plan.blankExternal = external && styled && !placed && bytes.size() - reader.offset == 8 &&
                         std::memcmp(bytes.data() + reader.offset, "EMP1", 4) == 0;
    if (plan.blankExternal) reader.offset += 4;
    const size_t count = reader.little(4);
    if (external && (count == 0) != plan.blankExternal)
      throw std::invalid_argument("Invalid empty external plan");
    if (count > 20000 || (external && count > 4096 && (placed || count > 8192)))
      throw std::invalid_argument("Too many plan entities");
    if (external && count > 4096) checkDense(reader, count, styled);
    plan.blankAuthored = !external && count == 0;
    plan.entities.reserve(count);
    ImportIndex index;
    size_t memberBudget = 20000 - count;
    size_t penPointsLeft = 100000;
    size_t placedPathBudget = 65536, clippedPathBudget = 8192;
    auto chargePlacedCurve = [&](double start, double span) {
      const size_t n = geo::ArcSamples(start, span < 0 ? span + 2 * M_PI : span, 1).segments();
      if (n > placedPathBudget) throw std::invalid_argument("Excessive block curves");
      placedPathBudget -= n;
    };
    size_t placedHatchBytes = 1024 * 1024;
    size_t placedLabelBudget = 256 * 1024;
    MeshBudget meshBudget;
    size_t savedCurveBudget = 128, splinePointBudget = maxSplinePoints;
    for (size_t i = 0; i < count; ++i) {
      auto& entity = plan.entities.emplace_back();
      if (placed) {
        plan.readPlacement(reader, entity, handles, index);
      } else if (external) {
        entity.sourceHandle = reader.little(8);
        if (!entity.sourceHandle)
          throw std::invalid_argument("Invalid OCR1 entity handle");
      }
      if (styled) entity.display.read(reader, false);
      const auto tag = reader.little(1);
      const bool patterned = (tag & 0x80) != 0;
      entity.dimension = (tag & 0x40) != 0;
      entity.kind = static_cast<Kind>(tag & 0x3f);
      if (entity.dimension && (!placed || entity.depth != 1 || entity.clipHandle || patterned ||
          (entity.kind != Kind::Line && entity.kind != Kind::Label)))
        throw std::invalid_argument("Invalid dimension display member");
      const bool curve = entity.kind == Kind::Arc || entity.kind == Kind::Ellipse;
      if (!entity.dimension && ((entity.kind == Kind::Node && (!external || entity.clipHandle)) ||
                                (patterned && (!external || entity.depth))))
        throw std::invalid_argument("Invalid direct import placement");
      if (entity.kind == Kind::Label && (!external || entity.clipHandle))
        throw std::invalid_argument("Invalid label placement");
      if (curve && !external)
        throw std::invalid_argument("Invalid curve placement");
      const bool direct = styled && !entity.depth && !entity.clipHandle;
      const bool importedPen = direct && entity.kind == Kind::Pen;
      const bool importedNote = direct && isNote(entity.kind);
      const bool importedDimension = direct && entity.kind == Kind::AuthoredDimension;
      const bool importedSchedule = direct && entity.kind == Kind::Schedule;
      // CoordinateSchedule::read registers its own INSERT and member handles.
      if (external && !placed && !importedSchedule && !handles.insert(entity.sourceHandle).second)
        throw std::invalid_argument("Duplicate OCR1 entity handle");
      if (external && !importedPen && !importedNote && !importedDimension && !importedSchedule &&
          entity.kind != Kind::Line && entity.kind != Kind::Circle &&
          entity.kind != Kind::Label && entity.kind != Kind::Hatch && entity.kind != Kind::Polyline && entity.kind != Kind::Node &&
          entity.kind != Kind::Solid && entity.kind != Kind::Trace && entity.kind != Kind::Face3D &&
          entity.kind != Kind::SavedCurves && entity.kind != Kind::Spline &&
          entity.kind != Kind::Path3D && entity.kind != Kind::IndexedMesh && !curve)
        throw std::invalid_argument("Invalid import geometry");
      if (entity.clipHandle) {
        auto& clip = plan.clips.at(entity.clipHandle);
        const bool path = entity.kind == Kind::Polyline || entity.kind == Kind::Path3D;
        if ((!curve && !path && entity.kind != Kind::Line) || (clip.end && clip.end != i))
          throw std::invalid_argument("Invalid OCR3 clip group");
        clip.end = i + 1;
      }
      entity.layer = plan.layerIndex(reader.little(8));
      if (patterned) {
        if (!curve && entity.kind != Kind::Line && entity.kind != Kind::Circle && entity.kind != Kind::Polyline)
          throw std::invalid_argument("Unsupported patterned entity");
        entity.lineType = reader.little(8);
        entity.patternScale = reader.number();
        const size_t count = reader.little(1);
        if (!entity.lineType || entity.patternScale <= 0 || count < 2 || count > 64)
          throw std::invalid_argument("Invalid line pattern");
        entity.pattern.resize(count);
        for (auto& length : entity.pattern) length = reader.number();
      }
      auto requiredLayer = LayerRole::Base;
      if (entity.kind == Kind::DraftLine) requiredLayer = LayerRole::Draft;
      if (entity.kind == Kind::Schedule && !importedSchedule) requiredLayer = LayerRole::Schedule;
      if (entity.kind == Kind::AuthoredDimension && !importedDimension) requiredLayer = LayerRole::Dimension;
      if (entity.kind == Kind::Cloud && !importedNote) requiredLayer = LayerRole::Cloud;
      if ((entity.kind == Kind::Box || entity.kind == Kind::StandaloneText) && !importedNote)
        requiredLayer = LayerRole::Box;
      if ((entity.kind == Kind::Pen && !importedPen) ||
          (entity.kind == Kind::Polyline && !external)) requiredLayer = LayerRole::Pen;
      if (plan.layers[entity.layer].role != requiredLayer)
        throw std::invalid_argument("Invalid OCC1 entity layer");
      if ((importedDimension || importedSchedule || (importedNote && entity.kind == Kind::Cloud)) &&
          plan.schedules.size() + plan.dimensions.size() + plan.clouds.size() >= 128)
        throw std::invalid_argument("Too many OCS1 annotation blocks");
      if (importedDimension || importedSchedule) {
        const auto font = reader.little(1);
        const auto name = importedSchedule ? "OpenCadCloud-Coordinate" : "OpenCadCloud-Dimension";
        if (font > 1 || (plan.annotationFont && *plan.annotationFont != font) ||
            !importedLayer(plan.layers[entity.layer], name) || entity.display.kind != 1 ||
            entity.display.weight != 7 || !paletteColor(entity.display.value))
          throw std::invalid_argument("Invalid OCS1 annotation style");
        plan.annotationFont = static_cast<uint8_t>(font);
      }
      if (entity.kind == Kind::Schedule) {
        entity.scheduleIndex = plan.schedules.size();
        auto& schedule = plan.schedules.emplace_back();
        schedule.read(reader, handles, memberBudget);
        if (importedSchedule && (schedule.handle != entity.sourceHandle ||
            schedule.members.empty() || schedule.members.front().color != entity.display.value))
          throw std::invalid_argument("Invalid imported coordinate table");
        // readPlacement already registered the schedule INSERT as a direct
        // member. Keep only its private children in the shared handle set.
        if (placed) handles.erase(schedule.handle);
        continue;
      }
      if (entity.kind == Kind::AuthoredDimension) {
        const auto handle = reader.little(8);
        if (!handle || handle > INT64_MAX ||
            (importedDimension ? handle != entity.sourceHandle : !handles.insert(handle).second))
          throw std::invalid_argument("Invalid OCC1 dimension identity");
        entity.sourceHandle = handle;
        entity.color = reader.little(1);
        if (!paletteColor(entity.color) || (importedDimension && entity.display.value != entity.color))
          throw std::invalid_argument("Invalid OCC1 dimension color");
        entity.dimensionIndex = plan.dimensions.size();
        plan.dimensions.emplace_back().read(reader, handles, memberBudget);
        continue;
      }
      if (isNote(entity.kind)) {
        const auto h = reader.little(8);
        // The import already claimed the first handle. A standalone MTEXT
        // has no companion entity, even when its layout uses two corners.
        if (!h || h > INT64_MAX || (importedNote ? h != entity.sourceHandle : !handles.insert(h).second))
          throw std::invalid_argument("Invalid OCC1 note handle");
        if (entity.kind != Kind::StandaloneText && (h == INT64_MAX || !handles.insert(h + 1).second))
          throw std::invalid_argument("Invalid OCC1 text pair");
        entity.sourceHandle = h;
        entity.color = reader.little(1);
        if (importedNote) {
          const bool cloud = entity.kind == Kind::Cloud;
          if (!importedLayer(plan.layers[entity.layer], cloud ? "OpenCadCloud-Markup" : "OpenCadCloud-Text") ||
              !paletteColor(entity.color) || entity.display.kind != 1 ||
              entity.display.value != entity.color || entity.display.weight != (cloud ? 17 : 7))
            throw std::invalid_argument("Invalid OCS1 note style");
        }
        entity.start = {reader.number(), reader.number(), 0};
        entity.end = {reader.number(), reader.number(), 0};
        entity.size = reader.number();
        entity.value = reader.labelValue(8191);
        if (!entity.color || entity.size <= 0) throw std::invalid_argument("Invalid OCC1 note");
        if (entity.kind == Kind::Cloud) {
          if (entity.end.x <= 0 || entity.end.y <= 0 || plan.clouds.size() >= 20000u / 3)
            throw std::invalid_argument("Invalid OCC1 cloud");
          entity.polylineIndex = plan.clouds.size();
          for (auto& p : plan.clouds.emplace_back()) p = {reader.number(), reader.number()};
        } else if (entity.start.x == entity.end.x || entity.start.y == entity.end.y) {
          throw std::invalid_argument("Invalid OCC1 text frame");
        }
        continue;
      }
      if (entity.kind == Kind::Pen) {
        if (plan.pens.size() >= 4096) throw std::invalid_argument("Too many OCC1 pen handles");
        if (importedPen && !importedLayer(plan.layers[entity.layer], "OpenCadCloud-Drawing"))
          throw std::invalid_argument("Invalid OCS1 pen layer");
        entity.penIndex = plan.pens.size();
        auto pen = readPen(reader, handles, importedPen ? &entity : nullptr);
        if (pen.points.size() > penPointsLeft) throw std::invalid_argument("Too many pen points");
        penPointsLeft -= pen.points.size();
        plan.pens.push_back(std::move(pen));
        continue;
      }
      if (entity.kind == Kind::Polyline) {
        if (entity.depth && !external)
          throw std::invalid_argument("Invalid polyline placement");
        entity.polylineIndex = plan.polylines.size();
        auto& path = plan.polylines.emplace_back();
        if (external) {
          const auto cost = path.read(reader);
          if (entity.depth) {
            if (cost > placedPathBudget) throw std::invalid_argument("Excessive block polylines");
            placedPathBudget -= cost;
            if (entity.clipHandle) {
              if (cost > clippedPathBudget) throw std::invalid_argument("Excessive clipped polylines");
              clippedPathBudget -= cost;
            }
          }
          continue;
        }
        // Authored paths share the drawing layer and vertex budget with ink,
        // but carry no pen marker, pressure widths or eraser identity.
        const auto handle = reader.little(8);
        entity.color = reader.little(1);
        const auto closed = reader.little(1);
        const size_t vertices = reader.little(2);
        if (!handle || handle > INT64_MAX || !handles.insert(handle).second ||
            !paletteColor(entity.color) || closed > 1 || vertices < (closed ? 3u : 2u) ||
            vertices > 256 || vertices > penPointsLeft)
          throw std::invalid_argument("Invalid OCC1 draft path");
        penPointsLeft -= vertices;
        path.closed = closed != 0;
        path.points.resize(vertices);
        for (auto& point : path.points) point = {reader.number(), reader.number()};
        const auto edges = path.closed ? vertices : vertices - 1;
        for (size_t j = 0; j < edges; ++j) {
          const auto& a = path.points[j];
          const auto& b = path.points[(j + 1) % vertices];
          if (std::hypot(b.x - a.x, b.y - a.y) < 1e-8)
            throw std::invalid_argument("Collapsed OCC1 draft path");
        }
        continue;
      }
      if (entity.kind == Kind::IndexedMesh) {
        if (!external || tag != 22) throw std::invalid_argument("Invalid mesh tag");
        const size_t n = reader.little(2), f = reader.little(2);
        meshBudget.consume(n, f);
        entity.solidIndex = plan.meshes.size();
        auto& mesh = plan.meshes.emplace_back();
        mesh.points.reserve(n);
        for (size_t k = 0; k < n; ++k)
          mesh.points.push_back({reader.number(), reader.number(), reader.number()});
        mesh.faces.resize(f);
        for (auto& face : mesh.faces) {
          for (size_t k = 0; k < 4; ++k) {
            auto id = reader.little(2);
            if ((!id && k != 3) || id > n ||
                std::find(face.begin(), face.begin() + k, id) != face.begin() + k)
              throw std::invalid_argument("Invalid mesh vertex reference");
            face[k] = static_cast<uint16_t>(id);
          }
        }
        continue;
      }
      if (entity.kind == Kind::Path3D) {
        const size_t closed = reader.little(1), n = reader.little(2);
        if (!external || tag != 21 || closed > 1 || n < 2 + closed || n > 4096 || n > placedPathBudget)
          throw std::invalid_argument("Invalid 3D polyline");
        placedPathBudget -= n;
        entity.polylineIndex = plan.paths3D.size();
        auto& path = plan.paths3D.emplace_back();
        path.closed = closed != 0;
        path.points.resize(n);
        for (auto& point : path.points) point = reader.point();
        continue;
      }
      if (entity.kind == Kind::Spline) {
        if (!external || tag != 20) throw std::invalid_argument("Invalid spline record");
        entity.savedIndex = plan.splines.size();
        auto& spline = plan.splines.emplace_back();
        const auto degree = spline.degree = reader.little(1);
        const size_t n = reader.little(2);
        if (degree > 15 || n <= degree || n < 2 || n > splinePointBudget || (!degree && entity.depth))
          throw std::invalid_argument("Invalid spline size or placement");
        splinePointBudget -= n;
        spline.points.reserve(n);
        for (size_t k = 0; k < n; ++k) {
          const SplinePoint p{reader.number(), reader.number(), reader.number()};
          if (p.w < 1e-12 || (!degree && p.w != 1))
            throw std::invalid_argument("Invalid spline weight");
          spline.points.push_back(p);
        }
        if (degree) {
          spline.knots.resize(n + degree + 1);
          for (auto& knot : spline.knots) knot = reader.number();
          if (!std::is_sorted(spline.knots.begin(), spline.knots.end()) ||
              spline.knots[degree] >= spline.knots[n])
            throw std::invalid_argument("Invalid spline knot domain");
        } else {
          spline.start = {reader.number(), reader.number()};
          spline.end = {reader.number(), reader.number()};
        }
        continue;
      }
      if (entity.kind == Kind::Face3D) {
        if (!external || tag != 19) throw std::invalid_argument("Invalid 3DFACE record");
        entity.solidIndex = plan.faces.size();
        auto& face = plan.faces.emplace_back();
        for (auto& point : face) point = reader.point();
        continue;
      }
      if (entity.kind == Kind::Solid || entity.kind == Kind::Trace) {
        if (!external) throw std::invalid_argument("Invalid solid record");
        entity.solidIndex = plan.solids.size();
        auto& face = plan.solids.emplace_back();
        face.elevation = reader.number();
        for (auto& point : face.corners) point = {reader.number(), reader.number()};
        continue;
      }
      if (entity.kind == Kind::SavedCurves) {
        if (!external || placed || tag != 18)
          throw std::invalid_argument("Invalid saved curve placement");
        const auto n = reader.little(1);
        if (!n || n > savedCurveBudget)
          throw std::invalid_argument("Invalid saved curve count");
        savedCurveBudget -= n;
        entity.savedIndex = plan.savedCurves.size();
        auto &curves = plan.savedCurves.emplace_back();
        auto point = [&]() -> CadVector { return {reader.number(), reader.number(), reader.number()}; };
        for (size_t k = 0; k < n; ++k) {
          const auto circle = reader.little(1);
          const auto first = point(), middle = point(), last = point();
          const auto curve = proxyCurve(first, middle, last, circle == 1);
          if (circle > 1 || first.z != middle.z || first.z != last.z || !curve || curve->radius > 1e8)
            throw std::invalid_argument("Invalid saved curve");
          curves.push_back(*curve);
        }
        continue;
      }
      if (entity.kind == Kind::Hatch) {
        if (!external || entity.clipHandle) throw std::invalid_argument("Invalid hatch placement");
        if (entity.depth) {
          entity.start = {reader.number(), reader.number(), 0};
          const Mat m = plan.readLocalFrame(reader, entity);
          const double longest = std::max(std::hypot(m.a, m.b), std::hypot(m.c, m.d));
          if (longest > 1e8 || std::abs(m.a * m.d - m.b * m.c) <= 1e-8 * longest)
            throw std::invalid_argument("Invalid block hatch transform");
        }
        const auto begin = reader.offset;
        entity.hatchIndex = plan.hatches.size();
        plan.hatches.emplace_back().read(reader);
        if (entity.depth) {
          const auto cost = reader.offset - begin;
          if (cost > placedHatchBytes) throw std::invalid_argument("Excessive block hatches");
          placedHatchBytes -= cost;
        }
        continue;
      }
      entity.start = reader.point();
      if (entity.kind == Kind::Line || entity.kind == Kind::DraftLine) {
        entity.end = reader.point();
        if (entity.kind == Kind::DraftLine) {
          entity.color = reader.little(1);
          if (!entity.color) throw std::invalid_argument("Invalid draft color");
          entity.kind = Kind::Line;
        }
      } else if (entity.kind == Kind::Node) {
        const double mode = reader.number(), size = reader.number();
        if (mode < 0 || mode > 127 || mode != std::floor(mode) ||
            !point_marker::supported(static_cast<unsigned>(mode)) ||
            (plan.pointMode && (*plan.pointMode != mode || plan.pointSize != size)))
          throw std::invalid_argument("Invalid point display settings");
        plan.pointMode = static_cast<uint16_t>(mode);
        plan.pointSize = size;
        if (entity.depth) {
          const Mat m = plan.readLocalFrame(reader, entity);
          const double longest = std::max(std::hypot(m.a, m.b), std::hypot(m.c, m.d));
          const double radius = std::max(0., size) / 2;
          if (longest > 1e8 || std::abs(m.a * m.d - m.b * m.c) <= 1e-8 * longest ||
              std::abs(m.x) + radius * (std::abs(m.a) + std::abs(m.c)) > 1e8 ||
              std::abs(m.y) + radius * (std::abs(m.b) + std::abs(m.d)) > 1e8)
            throw std::invalid_argument("Invalid block point transform");
        }
      } else if (curve) {
        if (entity.kind == Kind::Ellipse) {
          entity.end = {reader.number(), reader.number(), 0};
          if (std::hypot(entity.end.x, entity.end.y) < 1e-8)
            throw std::invalid_argument("Invalid ellipse axis");
        }
        entity.size = reader.number();
        entity.startAngle = reader.number();
        entity.endAngle = reader.number();
        const double span = entity.endAngle - entity.startAngle;
        if (entity.size <= 0 || (entity.kind == Kind::Ellipse && entity.size > 1) ||
            !span || span <= -2 * M_PI || span > 2 * M_PI)
          throw std::invalid_argument("Invalid curve interval");
        if (entity.depth) {
          chargePlacedCurve(entity.startAngle, span);
          // World center, local axes. Keep the original parameter direction
          // even for mirrored and nonuniformly scaled block references.
          const Mat frame = plan.readLocalFrame(reader, entity);
          const bool arc = entity.kind == Kind::Arc;
          const double x = arc ? entity.size : entity.end.x;
          const double y = arc ? 0 : entity.end.y;
          const double ratio = arc ? 1 : entity.size;
          const double ux = frame.a * x + frame.c * y;
          const double uy = frame.b * x + frame.d * y;
          const double vx = (frame.c * x - frame.a * y) * ratio;
          const double vy = (frame.d * x - frame.b * y) * ratio;
          const double longest = std::max(std::hypot(ux, uy), std::hypot(vx, vy));
          if (longest > 1e8 || std::abs(ux * vy - uy * vx) <= 1e-8 * longest)
            throw std::invalid_argument("Invalid transformed curve axes");
        }
      } else if (entity.kind == Kind::Label) {
        const auto labelStart = reader.offset;
        entity.size = reader.number();
        entity.width = reader.number();
        entity.rotation = reader.number();
        const auto tag = reader.little(1);
        const bool transformedText = (tag & 0x20) != 0;
        const auto attachment = tag & 0xdf;
        if (attachment == 0x53 || attachment == 0x54 || attachment == 0x55) {
          // Special baseline modes use DWG horizontal codes 3, 4 and 5.
          entity.horizontal = attachment & 15;
        } else if (attachment & 0x40) {
          // Justified TEXT carries the second DWG point as its anchor.
          // Alignment applies in local font coordinates before INSERT scaling.
          if ((attachment & 0xf0) != 0x40 || !(attachment & 15) || (attachment & 3) == 3)
            throw std::invalid_argument("Invalid TEXT alignment");
          entity.horizontal = attachment & 3;
          entity.vertical = (attachment >> 2) & 3;
        } else {
          entity.attachment = attachment & 0x7f;
        }
        entity.value = reader.labelValue();
        entity.font = reader.ascii(true);
        entity.style = reader.ascii();
        if (entity.size <= 0 || entity.width < .01 || entity.width > 100 || entity.attachment > 9 ||
            entity.style.size() > 64 || entity.font.size() > 64 ||
            entity.font.find_first_of("/\\:") != std::string::npos || entity.font.find("..") != std::string::npos)
          throw std::invalid_argument("Invalid label metadata");
        if (entity.horizontal == 3 || entity.horizontal == 5) {
          entity.fitSpan = reader.number();
          if (entity.fitSpan <= 1e-12) throw std::invalid_argument("Invalid TEXT fit span");
        }
        if (transformedText) {
          if (entity.attachment || (attachment & 0x80))
            throw std::invalid_argument("Unexpected MTEXT transform");
          entity.generation = reader.little(1);
          entity.oblique = reader.number();
          if ((entity.generation & ~6) || std::abs(entity.oblique) >= 1.5 ||
              (!entity.generation && !entity.oblique))
            throw std::invalid_argument("Invalid TEXT transform");
        }
        if (attachment & 0x80) {
          entity.wrap = reader.number();
          if (!entity.attachment || entity.dimension || entity.wrap <= 0)
            throw std::invalid_argument("Invalid MTEXT wrap");
        }
        if (entity.depth && !entity.dimension) {
          const Mat frame = plan.readLocalFrame(reader, entity);
          const size_t cost = reader.offset - labelStart;
          if (cost > placedLabelBudget) throw std::invalid_argument("Excessive block labels");
          placedLabelBudget -= cost;
          const double c = std::cos(entity.rotation), s = std::sin(entity.rotation);
          if (entity.fitSpan > 0 && entity.fitSpan * std::hypot(frame.a * c + frame.c * s,
                                                               frame.b * c + frame.d * s) > 1e8)
            throw std::invalid_argument("Invalid transformed TEXT fit span");
          const double width = entity.size * entity.width;
          const double ux = (frame.a * c + frame.c * s) * width;
          const double uy = (frame.b * c + frame.d * s) * width;
          const double shear = std::tan(entity.oblique);
          const double vx = (frame.c * c - frame.a * s) * entity.size + ux * shear;
          const double vy = (frame.d * c - frame.b * s) * entity.size + uy * shear;
          const double longest = std::max(std::hypot(ux, uy), std::hypot(vx, vy));
          if (longest > 1e8 || std::abs(ux * vy - uy * vx) <= 1e-8 * longest)
            throw std::invalid_argument("Invalid transformed label axes");
        }
      } else if (entity.kind == Kind::Circle || entity.kind == Kind::Text) {
        entity.size = reader.number();
        if (entity.size <= 0) throw std::invalid_argument("Invalid OCC1 radius or height");
        if (entity.kind == Kind::Text) entity.value = reader.ascii();
        else if (entity.depth) chargePlacedCurve(0, 2 * M_PI);
      } else {
        throw std::invalid_argument("Unsupported OCC1 entity");
      }
    }
    // Reject sidecar members that alias an earlier leaf or INSERT. Later
    // placements are checked against the same set by readPlacement.
    if (placed) {
      for (const auto handle : handles) {
        if (index.members.count(handle) || index.insertLayers.count(handle) || plan.clips.count(handle))
          throw std::invalid_argument("Conflicting annotation member handle");
      }
    }
    for (const auto& entry : plan.clips)
      if (!entry.second.end) throw std::invalid_argument("Unused OCR3 clipping filter");
    if (reader.offset != bytes.size()) throw std::invalid_argument("Trailing OCC1 data");
    return plan;
  }

  // Only layers enter the synthetic object table. All buffers are owned by
  // this instance, never by the decoder arena or LibreDWG's object allocator.
  void prepare(SceneDrawing& dwg) {
    if (layers.empty() || !dwg.layers.empty())
      throw std::logic_error("OCC1 requires an empty drawing");
    dwg.layers.reserve(layers.size());
    for (size_t i = 0; i < layers.size(); ++i) {
      auto& layer = layers[i];
      layer.data.handle = layer.handle;
      dwg.layers.push_back(&layer.data);
      layer.data.name = layer.name.data();
      const bool base = layer.role == LayerRole::Base;
      layer.data.ink = indexedInk(base ? 7 : 1);  // Foreground for the plan, red for annotation layers.
      layer.data.linewt = base ? 31 : 17;     // DWG indices for default and 1.00 mm.
      if (styled) {
        layer.data.ink = layer.display.color(layer.data.ink);
        layer.data.linewt = layer.display.weight;
      }
    }
    dwg.units = units;
    if (styled) {
      dwg.extentMin.x = extentMin.x;
      dwg.extentMin.y = extentMin.y;
      dwg.extentMax.x = extentMax.x;
      dwg.extentMax.y = extentMax.y;
    }
    dwg.pointMode = pointMode.value_or(0);
    dwg.pointSize = pointSize;
    dwg.currentLayer = layers[currentLayer].handle;
  }

  void draw(Scene& scene) {
    if (!scene.dwg || layers.empty() || scene.dwg->layers.size() != layers.size() || scene.dwg->layers.front() != &layers.front().data)
      throw std::logic_error("OCC1 layer table is not bound to the scene");
    // Preserve empty Standard fonts in imported dimensions and schedules.
    // The pinned writer uses the built-in "txt" font for authored plans.
    std::set<std::string> registered;
    for (const auto& entity : entities) {
      if ((entity.kind == Kind::Text || isNote(entity.kind) ||
           entity.kind == Kind::Schedule || entity.kind == Kind::AuthoredDimension) &&
          registered.insert("STANDARD").second)
        scene.host->registerTextStyle("STANDARD", annotationFont.value_or(1) ? "txt" : "");
      if (entity.kind == Kind::Label && registered.insert(entity.style).second)
        scene.host->registerTextStyle(entity.style, entity.font);
    }
    size_t cursor = 0;
    while (cursor < entities.size()) {
      const auto& first = entities[cursor];
      if (!first.clipHandle) {
        const size_t begin = cursor;
        while (cursor < entities.size() && !entities[cursor].clipHandle) ++cursor;
        drawMembers(scene, begin, cursor, 0);
        continue;
      }
      const auto& clip = clips.at(first.clipHandle);
      auto* parent = &layers[first.parentLayers[0]].data;
      ++scene.visited;
      scene.consultedLayers.insert(parent);
      if (placementHidden(parent)) {
        ++scene.skipped["hidden_layer"];
      } else {
        // Mirror Scene::insert. Only the outer INSERT owns the frame, even
        // when every member is clipped away or its own layer is hidden.
        cad_layers::GpuMaterials::Scope parentScope(scene.materials, parent);
        const auto frameColor = styled ? clip.frame.ink(parent) : parent->ink;
        scene.activeClips.push_back(clip.boundary);
        if (clip.depth) {
          scene.depths.push_back(*clip.depth);
          scene.depths.back().clipLevel = scene.activeClips.size();
        }
        ++scene.clippedInserts;
        drawMembers(scene, cursor, clip.end, 1);
        scene.finishClip(frameColor);
      }
      cursor = clip.end;
    }
  }

 private:
  void drawMembers(Scene& scene, size_t begin, size_t end, size_t firstParent) {
    for (size_t index = begin; index < end; ++index) {
      const auto& entity = entities[index];
      // Keep a dimension's display block together. Sending its lines through
      // ordinary world tiles changes raster rounding on oblique strokes.
      // The private four-member picture contains MTEXT, which bypasses
      // native block instancing. Render it directly on the same world tiles.
      // Match the native block mesh rounding for unclipped inserted strokes.
      const auto strokeMember = [](Kind kind) {
        return kind == Kind::Line || kind == Kind::Polyline ||
               kind == Kind::Arc || kind == Kind::Ellipse;
      };
      const bool placedStroke = !firstParent && entity.depth && strokeMember(entity.kind);
      if ((entity.dimension || placedStroke) && !scene.capture) {
        size_t next = index + 1;
        while (next < end && entities[next].dimension == entity.dimension &&
               (entity.dimension || strokeMember(entities[next].kind)) &&
               entities[next].placementHandle == entity.placementHandle) ++next;
        auto mesh = std::make_shared<BlockTemplate>();
        scene.captureBudget.reset(scene.templateBudget - scene.templateBytes);
        scene.capture = mesh.get();
        {
          cad_layers::GpuMaterials::Capture localLayers(scene.materials);
          drawMembers(scene, index, next, firstParent);
        }
        scene.capture = nullptr;
        if (scene.captureBudget.full()) throw std::invalid_argument("Placement exceeds capture budget");
        scene.templateBytes += mesh->lines.size() * sizeof(CachedLine) +
                               mesh->fills.size() * sizeof(FilledTriangle) +
                               mesh->curves.size() * sizeof(CapturedCurve) +
                               mesh->snaps.size() * sizeof(Snap);
        scene.replay(mesh, {});
        index = next - 1;
        continue;
      }
      ++scene.visited;
      // Rust has already transformed the geometry to world space. Recreate
      // only the ordered layer scopes, including parents of explicit layers.
      // Their reverse destruction restores the material chain for the next record.
      std::array<std::optional<cad_layers::GpuMaterials::Scope>, maxDepth> parents;
      bool hiddenParent = false;
      for (size_t i = firstParent; i < entity.depth; ++i) {
        auto* parent = &layers[entity.parentLayers[i]].data;
        scene.consultedLayers.insert(parent);
        if (placementHidden(parent)) {
          hiddenParent = true;
          break;
        }
        parents[i].emplace(scene.materials, parent);
      }
      if (hiddenParent) {
        ++scene.skipped["hidden_layer"];
        continue;
      }
      auto* layer = &layers[entity.layer].data;
      scene.consultedLayers.insert(layer);
      if (placementHidden(layer)) {
        ++scene.skipped["hidden_layer"];
        continue;
      }
      cad_layers::GpuMaterials::Scope scope(scene.materials, layer);
      if (entity.kind == Kind::Pen) {
        drawPen(scene, *layer, pens[entity.penIndex]);
        continue;
      }
      scene.ink = styled ? entity.display.ink(layer) : layer->ink;
      if (!styled && entity.color) {
        scene.ink = indexedInk(entity.color) | (7u << 27);
      }
      // Match the reference's continuous display. Never use display dash cuts
      // as source endpoints, intersection candidates or measurement lengths.
      if (entity.lineType) ++scene.notices["linetype_continuous_display"];
      if (entity.kind == Kind::SavedCurves) {
        for (const auto &curve : savedCurves.at(entity.savedIndex))
          scene.drawSavedCurve({}, curve);
        continue;
      }
      if (entity.kind == Kind::Schedule) {
        schedules.at(entity.scheduleIndex).draw(scene, layer);
        continue;
      }
      if (entity.kind == Kind::AuthoredDimension) {
        dimensions.at(entity.dimensionIndex).draw(scene);
        continue;
      }
      if (isNote(entity.kind)) {
        const bool cloud = entity.kind == Kind::Cloud;
        const bool standalone = entity.kind == Kind::StandaloneText;
        const auto a = entity.start, b = entity.end;
        if (cloud) scene.ink = (scene.ink & 0x1ffffffu) | (17u << 27); // 1 mm
        // Hide the original label during editing, with its border if present.
        if (scene.cloudSlots.size() < 32766) {
          scene.cloudSlots.emplace(entity.sourceHandle, scene.cloudSlots.size() + 1);
          scene.applyCloudSlot(entity.sourceHandle);
        }
        const auto before = scene.textCount;
        const auto ink = scene.ink;
        if (cloud) {
          auto& vertices = clouds.at(entity.polylineIndex);
          std::array<double, 32> bulges;
          bulges.fill(0.414213562373095);
          ScenePolyline outline{};
          outline.num_points = outline.num_bulges = 32;
          outline.points = vertices.data();
          outline.bulges = bulges.data();
          outline.flag = 512 | 16;
          scene.drawLightPolyline(&outline, {});
          scene.ink = ink;
          ++scene.visited;
        }
        const bool excluded = scene.snapExcluded;
        scene.snapExcluded = true;
        // Cloud labels store their actual center and wrap width. Box labels
        // derive both from their opposite frame corners.
        const double width = cloud ? b.x : std::abs(b.x-a.x)*.8;
        scene.text({}, cloud ? a.x : (a.x+b.x)*.5, cloud ? a.y : (a.y+b.y)*.5,
                   entity.size, 0, 1, 1, 2, width/entity.size, 0,
                   entity.value.c_str(), false, 0, 0, .1, "STANDARD", entity.sourceHandle + cloud);
        scene.snapExcluded = excluded;
        scene.ink = ink;
        if (scene.textCount == before) throw std::runtime_error("OCC1 text box unavailable");
        if (standalone) continue;
        if (cloud) {
          ++scene.visited;
          continue;
        }
        ScenePoint2 corners[] = {{a.x,a.y},{b.x,a.y},{b.x,b.y},{a.x,b.y}};
        ScenePolyline frame{};
        frame.num_points = 4;
        frame.points = corners;
        frame.flag = 512;
        scene.drawLightPolyline(&frame, {});
        ++scene.visited;
      } else if (entity.kind == Kind::Node) {
        scene.drawPoint({entity.start.x, entity.start.y, entity.start.z}, localFrame(entity), layer);
      } else if (entity.kind == Kind::Polyline) {
        polylines.at(entity.polylineIndex).draw(scene);
      } else if (entity.kind == Kind::Arc) {
        SceneArc arc{};
        arc.center = entity.start;
        arc.extrusion.z = 1;
        arc.radius = entity.size;
        arc.start_angle = entity.startAngle;
        arc.end_angle = entity.endAngle;
        scene.drawArc(&arc, localFrame(entity));
      } else if (entity.kind == Kind::Ellipse) {
        SceneEllipse ellipse{};
        ellipse.center = entity.start;
        ellipse.extrusion.z = 1;
        ellipse.sm_axis = entity.end;
        ellipse.axis_ratio = entity.size;
        ellipse.start_angle = entity.startAngle;
        ellipse.end_angle = entity.endAngle;
        scene.drawEllipse(&ellipse, localFrame(entity));
      } else if (entity.kind == Kind::IndexedMesh) {
        const auto& mesh = meshes.at(entity.solidIndex);
        const auto& p = mesh.points;
        for (const auto& f : mesh.faces) {
          scene.worldTriangle(p[f[0]-1], p[f[1]-1], p[f[2]-1]);
          if (f[3]) scene.worldTriangle(p[f[0]-1], p[f[2]-1], p[f[3]-1]);
        }
      } else if (entity.kind == Kind::Path3D) {
        const auto& path = paths3D.at(entity.polylineIndex);
        const auto& p = path.points;
        for (size_t i = 1; i < p.size(); ++i) scene.straight3({}, p[i - 1], p[i]);
        if (path.closed) scene.straight3({}, p.back(), p.front());
      } else if (entity.kind == Kind::Spline) {
        const auto& s = splines.at(entity.savedIndex);
        if (s.degree) scene.splineSpans({}, s.degree, s.knots, s.points);
        else if (!cadFit(s.points, [&](auto a, auto b) { scene.line({}, a.x, a.y, b.x, b.y); },
                         &s.start, &s.end))
          throw std::invalid_argument("Invalid fit spline");
      } else if (entity.kind == Kind::Face3D) {
        const auto& p = faces.at(entity.solidIndex);
        scene.face({}, {p[0], p[1], p[2], p[3]});
      } else if (entity.kind == Kind::Solid || entity.kind == Kind::Trace) {
        const auto& face = solids.at(entity.solidIndex);
        const auto& p = face.corners;
        scene.drawSolid(scene.projectedOcs({}, {0, 0, 1}, face.elevation),
                        p[0], p[1], p[2], p[3], entity.kind == Kind::Trace);
      } else if (entity.kind == Kind::Hatch) {
        hatches.at(entity.hatchIndex).draw(scene, localFrame(entity));
      } else if (entity.kind == Kind::Line) {
        // Display geometry may participate in crossings with actual model
        // edges. Its extension endpoints and stroke midpoints are not nodes.
        if (entity.dimension) {
          const bool excluded = scene.snapExcluded, crossing = scene.leaderCrossing;
          scene.snapExcluded = scene.leaderCrossing = true;
          scene.straight3({}, entity.start, entity.end);
          scene.snapExcluded = excluded;
          scene.leaderCrossing = crossing;
        } else {
          scene.straight3({}, entity.start, entity.end);
        }
      } else if (entity.kind == Kind::Circle) {
        SceneCircle circle{};
        circle.center = entity.start;
        circle.radius = entity.size;
        circle.extrusion.z = 1;
        scene.drawCircle(&circle, {});
      } else {
        // Glyph edges are never eligible for model-space snaps.
        const auto before = scene.textCount;
        const bool previous = scene.snapExcluded;
        scene.snapExcluded = true;
        if (entity.kind == Kind::Label) {
          const bool multi = entity.attachment != 0;
          const int at = multi ? entity.attachment - 1 : 0;
          scene.text(localFrame(entity),
                     entity.start.x, entity.start.y,
                     entity.size, entity.rotation, entity.width, multi ? at % 3 : entity.horizontal,
                     multi ? 3 - at / 3 : entity.vertical,
                     entity.wrap, entity.fitSpan, entity.value.c_str(), false, 0, 0, .1,
                     entity.style.c_str(), entity.sourceHandle, entity.oblique, entity.generation);
        } else {
          scene.text(scene.projectedOcs({}, {0, 0, 1}, entity.start.z),
                     entity.start.x, entity.start.y, entity.size, 0, 1, 0, 0, 0, 0, entity.value.c_str());
        }
        scene.snapExcluded = previous;
        if (scene.textCount == before)
          throw std::runtime_error("OCC1 text outline unavailable");
      }
    }
  }
};
