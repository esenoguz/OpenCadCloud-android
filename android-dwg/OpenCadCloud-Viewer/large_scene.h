#pragma once
#include <algorithm>
#include <array>
#include <chrono>
#include <cstdio>
#include "simple_plan.h"
#include "platform_log.h"
#include "text/cad_tch_layout.h"
#include "geometry/cad_sab.h"
#include "geometry/leader_geometry.h"
#include "geometry/proxy_stream.h"
#include <memory>
#include <new>
#include <optional>
#include <unordered_map>
#include <utility>

// OCL5 is borrowed from the read-only ACadRust decoder for the duration of
// cadDecode. Repeated INSERTs share immutable records, retaining their own
// placement and material ancestry.
class LargeScene {
  static constexpr uint8_t invalidGeometry = 46;
  static constexpr uint8_t orientedHatch = 47;
  static constexpr uint32_t foreground = 0x01ffffff;
  static constexpr size_t maxPacket = 192ull << 20;
  static constexpr size_t maxSegments = 40000000;
  static constexpr uint32_t maxVisits = 8000000;
  static void require(bool ok) {
    if (!ok) throw std::invalid_argument("Invalid or excessive ACadRust block scene");
  }

  struct Cursor {
    const uint8_t* p;
    const uint8_t* end;
    const uint8_t* take(size_t bytes) {
      require(bytes <= size_t(end - p));
      const auto* start = p;
      p += bytes;
      return start;
    }
    // Android ARM64 and the packet are little-endian. Fields are unaligned.
    template<class T> T read() {
      T v;
      std::memcpy(&v, take(sizeof(T)), sizeof(T));
      return v;
    }
    double number() {
      const double v = read<double>();
      require(std::isfinite(v) && std::abs(v) <= 1e15);
      return v;
    }
    ScenePoint3 point() { return {number(), number(), number()}; }
    ScenePoint3 normal() {
      const auto v = point();
      require(v.x*v.x + v.y*v.y + v.z*v.z > 1e-24);
      return v;
    }
    uint32_t little(unsigned n) {
      if (n == 1) return read<uint8_t>();
      if (n == 2) return read<uint16_t>();
      require(n == 4);
      return read<uint32_t>();
    }
    void skipPayload(uint8_t kind) {
      if (kind == invalidGeometry) { take(sizeof(int16_t) + sizeof(uint64_t) + 1); return; }
      if (kind == 38 || kind == 39) {
        require(read<uint8_t>() <= 1);
        take(12);
        const auto n = read<uint32_t>();
        require(n >= 2 && n <= 100001);
        take(size_t(n) * 24 + (kind == 39 ? 8 : 0));
        return;
      }
      if (kind == 35) { take(32); return; }
      if (kind == 36 || kind == 37) {
        require(read<uint8_t>() <= 1);
        const auto n = read<uint32_t>();
        require(n >= 2 && n <= 1000000);
        take(size_t(n) * (kind == 36 ? 16 : 24));
        return;
      }
      if (kind == 22 || kind == 23) { take(96); return; }
      if (kind == 20) { take(8); return; }
      if (kind == 27) return;
      if (kind == 21 || kind == 25 || kind == 26) {
        take(88);
        if (kind == 26) {
          require(read<uint8_t>() <= 7);
          take(24);
          const auto vertices = read<uint16_t>();
          require(vertices >= 3 && vertices <= 128);
          take(size_t(vertices)*16);
        }
        if (kind == 25) {
          const auto cols = read<uint16_t>(), rows = read<uint16_t>();
          require(cols && rows && uint32_t(cols)*rows <= 8192);
          take(16);
        }
        const auto bytes = read<uint32_t>();
        const auto count = read<uint32_t>();
        require(count <= bytes / 16 && count <= 2000000);
        take(bytes);
        return;
      }
      if (kind == 17 || kind == 19) { take(8); kind = 7; }
      if (kind == 18) kind = 14;
      if (kind == 32) {
        const auto n = read<uint16_t>();
        require(n >= 3 && n <= 1024);
        take(size_t(n) * 24);
        return;
      }
      if (kind == 15) {
        require(read<uint8_t>() <= 1);
        const auto n = read<uint32_t>();
        require(n >= 2 && n <= 1000000);
        take(size_t(n) * 24);
        return;
      }
      if (kind == 24) {
        const auto closed = read<uint8_t>();
        const auto n = read<uint32_t>();
        require(closed <= 1 && n >= (closed ? 4u : 2u) && n <= 100000);
        take(48 + size_t(n) * 24);
        return;
      }
      if (kind == 12) {
        const auto n = read<uint32_t>();
        require(n >= 2 && n <= 100000);
        take(40 + size_t(n) * 16);
        return;
      }
      if (kind == 13 || kind == orientedHatch || kind == 14 || kind == 16 || kind == 31 || kind == 33 || kind == 34 || kind == 40 || kind == 41 || kind == 42 || kind == 43 || kind == 44 || kind == 45) {
        take(read<uint32_t>());
        return;
      }
      static constexpr size_t sizes[] = {2, 48, 56, 72, 24, 88, 96, 0, 97, 96, 96};
      if (kind == 11) {
        const auto degree = read<uint16_t>();
        const auto knots = read<uint32_t>();
        const auto controls = read<uint32_t>();
        require(degree && degree <= 15 && controls > degree && controls <= 262144 &&
                knots == controls + degree + 1);
        take(size_t(knots) * 8 + size_t(controls) * 32);
      } else if (kind < 11 && kind != 7) {
        take(sizes[kind]);
      } else {
        require(kind == 7);
        take(41);
        const auto n = read<uint32_t>();
        require(n <= 1000000);
        take(size_t(n) * 40);
      }
    }
  };

  struct Layer {
    SceneLayer data;
    std::vector<uint16_t> name;
  };
  struct Member {
    const uint8_t* end;
    SceneLayer* source;
  };
  // Keep the optional index local to this decode. Large or single-use
  // definitions can always be streamed from the original packet.
  size_t membersLeft = (2u << 20) / sizeof(Member);
  size_t indexedReads = 0, lineReuses = 0, linePlacements = 0, hatchReuses = 0;
  struct Block {
    ScenePoint3 base;
    uint32_t count;
    Cursor body;
    bool visiting = false;
    bool seen = false;
    bool uniformLines = false;
    bool validatedLines = false;
    uint32_t references = 0;
    std::unique_ptr<Member[]> members{};
  };
  std::unordered_map<uint64_t, Layer> layers;
  std::vector<uint64_t> layerOrder;
  std::unordered_map<uint64_t, Block> blocks;
  SceneLayer* zero = nullptr;
  uint16_t units = 0;
  uint64_t currentLayer = 0;
  uint16_t pointMode = 0;
  bool lineweightDisplay = true, fillMode = true;
  double pointSize = 0;
  uint64_t model = 0;
  bool blankExternal = false;
  uint32_t repairedBulges = 0;
  // Scratch space reused between polylines, never retained by the renderer.
  std::vector<ScenePoint2> points;
  std::vector<double> bulges;
  std::vector<SceneWidth> widths;
  std::vector<ScenePoint3> facePoints;
  std::vector<double> knots;
  std::vector<SplinePoint> controls;
  size_t verticesLeft = maxSegments;
  size_t sabBytesLeft = 128u << 20;

  static uint32_t color(uint32_t value, uint32_t layer, uint32_t block) {
    if (value <= 0xffffff) return value;
    require(value <= 0x01000100);
    const auto index = value - 0x01000000;
    if (index == 0) return block & 0x01ffffff;
    if (index == 256) return layer;
    return index == 7 ? foreground : aciRgb(index);
  }

  void readLayers(Cursor& input) {
    const auto count = input.read<uint32_t>();
    require(count && count <= 65536);
    layers.reserve(count);
    layerOrder.reserve(count);
    for (uint32_t i = 0; i < count; ++i) {
      const auto handle = input.read<uint64_t>();
      auto [it, unique] = layers.try_emplace(handle);
      require(handle && unique);
      layerOrder.push_back(handle);
      auto& item = it->second;
      auto& layer = item.data;
      layer.handle = handle;
      layer.ink = color(input.read<uint32_t>(), foreground, foreground);
      const auto flags = input.read<uint8_t>();
      layer.linewt = input.read<uint8_t>();
      require(flags <= 7 && layer.linewt <= 31);
      layer.off = flags & 1;
      layer.frozen = flags & 2;
      layer.locked = flags & 4;
      const auto n = input.read<uint16_t>();
      require(n && n <= 512);
      item.name.reserve(n + 1);
      bool needLow = false;
      for (unsigned j = 0; j < n; ++j) {
        const auto c = input.read<uint16_t>();
        require(c && (needLow == (c >= 0xdc00 && c <= 0xdfff)));
        needLow = c >= 0xd800 && c <= 0xdbff;
        item.name.push_back(c);
      }
      require(!needLow);
      item.name.push_back(0);
      layer.name = item.name.data();
      if (n == 1 && layer.name[0] == '0') {
        require(!zero);
        zero = &layer;
      }
    }
  }

  // Planar records omit default extrusion, elevation and stroke widths.
  template<int Kind = 7>
  void polyline(Scene& scene, Mat frame, Cursor input) {
    const auto closed = input.read<uint8_t>();
    ScenePolyline path;
    if constexpr (Kind == 7) {
      path.elevation = input.number();
      path.extrusion = input.normal();
      path.const_width = input.number();
    }
    const auto n = input.read<uint32_t>();
    require(closed <= 1 && path.const_width >= 0 && n <= 1000000 && n <= verticesLeft);
    verticesLeft -= n;
    if (n < 2) {
      ++scene.skipped["invalid_polyline"];
      return;
    }
    points.resize(n);
    if constexpr (Kind != 36) bulges.resize(n);
    if constexpr (Kind == 7) widths.resize(n);
    bool varying = false;
    size_t spans = 0, stripFaces = 0;
    for (size_t j = 0; j < n; ++j) {
      points[j] = {input.number(), input.number()};
      if constexpr (Kind != 36) bulges[j] = input.number();
      if constexpr (Kind == 7) {
        widths[j] = {input.number(), input.number()};
        require(widths[j].start >= 0 && widths[j].end >= 0);
        varying |= widths[j].start != 0 || widths[j].end != 0;
      }
      if (closed || j + 1 < n) {
        const auto count = Kind == 36 ? 1 : ImportedPolyline::spanLimit(bulges[j]);
        spans += count;
        if constexpr (Kind == 7) {
          if (path.const_width > 0 || widths[j].start > 0 || widths[j].end > 0)
            stripFaces += 2 * count + 2;
        }
      }
    }
    // A single dense path can expand into millions of chords and triangles.
    if (fillMode) {
      require(spans + scene.segments <= maxSegments && stripFaces + scene.directFillCount() <= maxSegments);
    } else {
      // Two sides per span plus at most two joins or caps per wide edge.
      require(spans + stripFaces + scene.segments <= maxSegments);
    }
    path.flag = 1 | 8 | 16 | (closed ? 512 : 0);
    path.num_points = n;
    path.points = points.data();
    if constexpr (Kind != 36) {
      path.num_bulges = n;
      path.bulges = bulges.data();
    }
    if (varying) {
      path.flag |= 32;
      path.num_widths = n;
      path.widths = widths.data();
    } else if (path.const_width > 0) {
      path.flag |= 4;
    }
    scene.drawLightPolyline(&path, frame);
  }

  size_t leaderWorkLeft = maxSegments;
  void leader(Scene& scene, Mat frame, Cursor& input, uint32_t blockInk,
              SceneLayer* layer, unsigned depth, bool custom,
              const std::vector<Edge2>* gaps = nullptr, uint64_t arrow = 0) {
    const bool curved = input.read<uint8_t>() != 0;
    const auto ink = input.read<uint32_t>();
    const double size = input.number();
    const auto n = input.read<uint32_t>();
    require(size >= 0 && n >= 2 && n <= 100002 && n <= verticesLeft &&
            scene.segments + (n - 1) * (curved ? 32ull : 1ull) <= maxSegments);
    verticesLeft -= n;
    const auto saved = scene.ink;
    const bool excluded = scene.snapExcluded, crossing = scene.leaderCrossing;
    scene.ink = color(ink, saved & 0x01ffffffu, blockInk) | (saved & 0xf8000000u);
    scene.snapExcluded = scene.leaderCrossing = true;

    if (gaps) {
      const size_t work = n * (1 + gaps->size());
      require(work <= leaderWorkLeft);
      leaderWorkLeft -= work;
    }
    const auto tip = input.point();
    auto previous = tip;
    ScenePoint3 toward{};
    controls.clear();
    auto append = [&](ScenePoint3 p) {
      const auto q = transform(frame, {p.x, p.y, p.z});
      if (controls.empty() || std::hypot(q.x - controls.back().x, q.y - controls.back().y) > 1e-10)
        controls.push_back({q.x, q.y, 1});
    };

    for (uint32_t i = 1; i < n; ++i) {
      const auto p = input.point();
      if (i == 1) {
        toward = p;
        // MULTILEADER starts at the base of the arrow, unlike LEADER.
        if (gaps && size > 0) {
          const auto base = leaderLanding({tip.x,tip.y,tip.z}, {p.x-tip.x,p.y-tip.y,p.z-tip.z}, size);
          previous = {base.x, base.y, base.z};
        }
        if (curved) append(previous);
      }
      if (curved) append(p);
      else if (gaps && !gaps->empty()) {
        for (auto edge : leaderBreaks({previous.x,previous.y,p.x,p.y}, *gaps))
          scene.line(frame, edge.x, edge.y, edge.u, edge.v);
      } else if (!gaps || std::hypot(previous.x - p.x, previous.y - p.y) >= 1e-10)
        scene.line(frame, previous.x, previous.y, p.x, p.y);
      previous = p;
    }
    if (curved && controls.size() > 1) {
      const auto last = controls.size() - 1;
      const SplinePoint start{controls[1].x - controls[0].x, controls[1].y - controls[0].y};
      const SplinePoint end{controls[last].x - controls[last-1].x, controls[last].y - controls[last-1].y};
      if (!cadFit(controls, [&](auto a, auto b) { scene.line({}, a.x, a.y, b.x, b.y); }, &start, &end))
        ++scene.skipped["LEADER_invalid_spline"];
    }
    const double len = std::hypot(toward.x - tip.x, toward.y - tip.y);
    if (size > 0 && len >= 1e-12) {
      const double dx = (toward.x - tip.x) * size / len, dy = (toward.y - tip.y) * size / len;
      if (custom || arrow) {
        const auto next = blocks.find(custom ? input.read<uint64_t>() : arrow);
        if (next == blocks.end() || next->second.visiting || depth >= 48) {
          ++scene.skipped["LEADER_arrow_block"];
        } else {
          // Block +X points toward the tip. Anchor the definition's base at
          // the first vertex before applying any enclosing INSERT transforms.
          const auto base = next->second.base;
          Mat arrow{-dx, -dy, dy, -dx, tip.x, tip.y};
          arrow.x -= arrow.a * base.x + arrow.c * base.y;
          arrow.y -= arrow.b * base.x + arrow.d * base.y;
          visit(scene, next->second, mul(frame, arrow), layer, scene.ink, depth + 1);
        }
      } else {
        const double x = tip.x + dx, y = tip.y + dy;
        scene.triangle(frame, tip.x, tip.y, x - dy / 6, y + dx / 6, x + dy / 6, y - dx / 6);
      }
    }
    scene.ink = saved;
    scene.snapExcluded = excluded;
    scene.leaderCrossing = crossing;
  }

  void spline(Scene& scene, Mat frame, Cursor input, bool fit = false) {
    if (fit) {
      const auto n = input.read<uint32_t>();
      require(n >= 2 && n <= 100000 && n <= verticesLeft &&
              scene.segments + (n - 1) * 32ull <= maxSegments);
      verticesLeft -= n;
      Mat plane;
      plane.z = input.number();
      const auto placement = mul(frame, plane);
      const SplinePoint start{input.number(), input.number()};
      const SplinePoint end{input.number(), input.number()};
      controls.resize(n);
      for (auto& p : controls) p = {input.number(), input.number()};
      // Fit locally so nonuniform INSERT scaling cannot change chord lengths.
      require(cadFit(controls, [&](auto a, auto b) {
        scene.line(placement, a.x, a.y, b.x, b.y);
      }, &start, &end));
      return;
    }
    // Counts and degree were checked when indexing this immutable record.
    const int degree = input.read<uint16_t>();
    const auto knotCount = input.read<uint32_t>();
    const auto n = input.read<uint32_t>();
    require(n <= verticesLeft && scene.segments + (n - degree) * 32ull <= maxSegments);
    verticesLeft -= n;
    knots.resize(knotCount);
    for (auto& k : knots) k = input.number();
    require(std::is_sorted(knots.begin(), knots.end()) && knots[degree] < knots[n]);
    controls.resize(n);
    for (auto& c : controls) {
      const auto p = input.point();
      const auto w = input.number();
      // Rational evaluation commutes with affine projection. Project the full
      // control point first to preserve tilted and non-planar placements.
      const auto q = transform(frame, {p.x, p.y, p.z});
      require(w >= 1e-14 && std::abs(q.x) <= 1e15 && std::abs(q.y) <= 1e15);
      c = {q.x, q.y, w};
    }
    scene.splineSpans({}, degree, knots, controls);
  }

  std::unordered_map<std::string, std::string> textStyles;
  size_t textBytesLeft = maxPacket;
  size_t emptyTextPlacements = 0;

  static std::string labelField(Cursor& input, size_t limit) {
    const auto n = input.read<uint16_t>();
    require(n <= limit);
    const auto* bytes = input.take(n);
    require(!std::memchr(bytes, 0, n));
    return std::string(reinterpret_cast<const char*>(bytes), n);
  }

  void label(Scene& scene, Mat frame, Cursor input, bool allowEmpty, bool border = false,
             int background = 0, uint32_t fill = 0, double padding = .1) {
    const auto bytes = input.read<uint32_t>();
    require(bytes == size_t(input.end - input.p) && bytes <= textBytesLeft);
    textBytesLeft -= bytes;
    const auto handle = input.read<uint64_t>();
    const auto anchor = input.point();
    const auto normal = input.normal();
    const double height = input.number(), width = input.number(), angle = input.number();
    const double wrap = input.number(), span = input.number(), oblique = input.number();
    const auto generation = input.read<uint8_t>();
    const auto horizontal = input.read<uint8_t>();
    const auto vertical = input.read<uint8_t>();
    const auto style = labelField(input, 512);
    const auto font = labelField(input, 512);
    const auto value = labelField(input, 8191);
    require(input.p == input.end && handle && !style.empty() && (allowEmpty || !value.empty()) &&
            font.find_first_of("/\\:") == std::string::npos && font.find("..") == std::string::npos &&
            height > 0 && width >= .01 && width <= 100 && wrap >= 0 && wrap <= 1e8 &&
            span >= 0 && ((horizontal == 3 || horizontal == 5) == (span > 0)) &&
            horizontal <= 5 && vertical <= 3 && !(generation & ~6) && std::abs(oblique) < 1.5);
    auto [entry, added] = textStyles.try_emplace(style, font);
    require(entry->second == font && textStyles.size() <= 65536);
    if (added) scene.host->registerTextStyle(style, font);
    // Empty TEXT has no glyphs. Keep it distinct from a failed outline
    // of a nonempty string, which must still report missing geometry.
    if (value.empty()) {
      ++emptyTextPlacements;
      return;
    }
    const auto before = scene.textCount;
    const auto outlineFailures = [&scene]() {
      const auto it = scene.skipped.find("text_outline_failed");
      return it == scene.skipped.end() ? 0 : it->second;
    };
    const int failed = outlineFailures();
    const bool previous = scene.snapExcluded;
    scene.snapExcluded = true;
    scene.text(scene.projectedOcs(frame, normal, anchor.z), anchor.x, anchor.y,
               height, angle, width, horizontal, vertical, wrap, span, value.c_str(),
               border, background, fill, padding, style.c_str(), handle, oblique, generation);
    scene.snapExcluded = previous;
    if (scene.textCount == before && outlineFailures() == failed)
      ++scene.skipped["empty_text_outline"];
  }

  void tchDimension(Scene& scene, Mat frame, Cursor input, SceneLayer* layer,
                    uint32_t blockInk, unsigned depth) {
    const auto bytes = input.read<uint32_t>();
    require(bytes == size_t(input.end - input.p) && bytes <= textBytesLeft);
    textBytesLeft -= bytes;
    const auto handle = input.read<uint64_t>(), arrow = input.read<uint64_t>();
    const auto saved = scene.ink;
    uint32_t inks[3];
    for (auto& ink : inks)
      ink = color(input.read<uint32_t>(), saved & 0x01ffffffu, blockInk) | (saved & 0xf8000000u);
    cad_tch::Style style;
    for (auto field : {&style.height, &style.arrow, &style.gap, &style.extensionOffset,
                       &style.extensionBeyond, &style.factor, &style.rounding, &style.tick, &style.scale})
      *field = input.number();
    for (auto field : {&style.decimals, &style.zeroSuppression, &style.above,
                       &style.suppressFirst, &style.suppressSecond})
      *field = input.read<int16_t>();
    const auto name = labelField(input, 512), font = labelField(input, 512);
    style.post = labelField(input, 512);
    const auto bits = input.read<uint32_t>();
    require(handle && bits >= 8 && bits <= 524288 && !name.empty() &&
            font.find_first_of("/\\:") == std::string::npos && font.find("..") == std::string::npos);
    const auto data = input.take((bits + 7) / 8);
    require(input.p == input.end);
    const auto child = blocks.find(arrow);
    std::vector<cad_tch::Primitive> plan;
    try {
      if (arrow && (child == blocks.end() || child->second.visiting || depth >= 48))
        throw std::runtime_error("Invalid dimension arrow");
      plan = cad_tch::layout(cad_tch::decode(data, bits), style);
      for (const auto& p : plan) {
        for (double n : {p.a.x, p.a.y, p.b.x, p.b.y, p.size, p.angle})
          if (!std::isfinite(n) || std::abs(n) > 1e15) throw std::runtime_error("Invalid dimension");
        if (p.text.size() > 8191) throw std::runtime_error("Invalid dimension label");
      }
    } catch (const std::runtime_error&) {
      ++scene.skipped["TCH_DIMENSION2"];
      return;
    }
    require(plan.size() <= leaderWorkLeft);
    leaderWorkLeft -= plan.size();
    auto [entry, added] = textStyles.try_emplace(name, font);
    require(entry->second == font && textStyles.size() <= 65536);
    if (added) scene.host->registerTextStyle(name, font);
    const bool excluded = scene.snapExcluded, crossing = scene.leaderCrossing;
    scene.snapExcluded = scene.leaderCrossing = true;
    for (const auto& p : plan) {
      scene.ink = inks[p.role];
      if (p.kind == 0) scene.line(frame, p.a.x, p.a.y, p.b.x, p.b.y);
      else if (p.kind == 1)
        scene.text(frame, p.a.x, p.a.y, p.size, p.angle, 1, 1, 2, 0, 0,
                   p.text.c_str(), false, 0, 0, .1, name.c_str(), handle);
      else {
        const double c = std::cos(p.angle) * p.size, s = std::sin(p.angle) * p.size;
        Mat t{c, s, -s, c, p.a.x, p.a.y};
        if (arrow) {
          const auto base = child->second.base;
          t.x -= t.a * base.x + t.c * base.y;
          t.y -= t.b * base.x + t.d * base.y;
          visit(scene, child->second, mul(frame, t), layer, scene.ink, depth + 1);
        } else scene.triangle(mul(frame, t), 0, 0, 1, .15, 1, -.15);
      }
    }
    scene.ink = saved;
    scene.snapExcluded = excluded;
    scene.leaderCrossing = crossing;
  }

  void multiLeader(Scene& scene, Mat frame, Cursor input, SceneLayer* layer,
                   uint32_t blockInk, unsigned depth) {
    const auto bytes = input.read<uint32_t>();
    require(bytes == size_t(input.end - input.p));
    const auto flags = input.read<uint8_t>();
    require(flags <= 3 || flags == 6 || flags == 7);
    const auto saved = scene.ink;
    const bool excluded = scene.snapExcluded, crossing = scene.leaderCrossing;
    scene.snapExcluded = scene.leaderCrossing = true;
    auto resolve = [&]() { return color(input.read<uint32_t>(), saved & 0x01ffffffu, blockInk); };
    if (flags & 1) {
      scene.ink = resolve() | (saved & 0xf8000000u);
      const auto border = input.read<uint8_t>(), background = input.read<uint8_t>();
      const auto fill = resolve();
      const auto padding = input.number();
      require(border <= 1 && background <= 2 && padding >= 0);
      Cursor text = input;
      input.skipPayload(14);
      text.end = input.p;
      label(scene, frame, text, false, border, background, fill, padding);
    }
    if (flags & 2) {
      const auto child = blocks.find(input.read<uint64_t>());
      scene.ink = resolve() | (saved & 0xf8000000u);
      const auto at = input.point(), normal = input.normal(), scale = input.point();
      const double angle = input.number(), c = std::cos(angle), s = std::sin(angle);
      Block labels{};
      if (flags & 4) {
        const auto length = input.read<uint32_t>();
        labels.count = input.read<uint32_t>();
        require(labels.count <= 100000 && (labels.count || !length));
        labels.body.p = input.take(length);
        labels.body.end = input.p;
      }
      if (child != blocks.end() && !child->second.visiting && depth < 48) {
        const auto axes = cadAxes({normal.x,normal.y,normal.z});
        Mat rotate{c*scale.x, s*scale.x, -s*scale.y, c*scale.y};
        rotate.i = scale.z;
        Mat local = mul(basis(axes.x,axes.y,axes.z), rotate);
        const auto base = child->second.base;
        const auto shift = transform(local, {base.x,base.y,base.z});
        local.x = at.x - shift.x;
        local.y = at.y - shift.y;
        local.z = at.z - shift.z;
        const auto placed = mul(frame, local);
        const auto symbolInk = scene.ink;
        visit(scene, child->second, placed, layer, symbolInk, depth + 1);
        if (labels.count) visit(scene, labels, placed, layer, symbolInk, depth + 1, true);
      } else ++scene.skipped["MLEADER_missing_block"];
    }
    scene.ink = saved;
    const auto count = input.read<uint32_t>();
    require(count <= 100000);
    std::vector<Edge2> gaps;
    for (uint32_t i = 0; i < count; ++i) {
      const auto arrow = input.read<uint64_t>();
      const auto n = input.read<uint32_t>();
      require(n <= 100000 && n <= leaderWorkLeft);
      gaps.resize(n);
      for (auto& gap : gaps) gap = {input.number(), input.number(), input.number(), input.number()};
      leader(scene, frame, input, blockInk, layer, depth, false, &gaps, arrow);
    }
    require(input.p == input.end);
    scene.snapExcluded = excluded;
    scene.leaderCrossing = crossing;
  }

  size_t multiLineFillWork = maxSegments;
  void multiLine(Scene& scene, Mat frame, Cursor item, uint32_t blockInk) {
    const auto size = item.read<uint32_t>();
    require(size == size_t(item.end - item.p));
    const size_t n = item.read<uint16_t>();
    const auto width = item.read<uint8_t>();
    const auto low = item.read<uint8_t>(), high = item.read<uint8_t>();
    const auto flags = item.read<uint8_t>();
    const auto style = item.read<uint16_t>();
    const bool closed = flags & 2, fill = style & 2;
    require(n >= 2 && n <= 4096 && width && width <= 16 && low < width && high < width &&
            (!fill || n <= 1024) && size == 36 + width * (4 + n * 24));
    const auto extrusion = item.normal();
    const auto axes = cadAxes({extrusion.x, extrusion.y, extrusion.z});
    const size_t work = n * (width + 2);
    require(work <= verticesLeft && scene.segments + work <= maxSegments);
    verticesLeft -= work;
    const auto saved = scene.ink;
    auto resolve = [&]() {
      return color(item.read<uint32_t>(), saved & 0x01ffffff, blockInk) | (saved & 0xf8000000);
    };
    const auto interior = resolve();
    uint32_t ink[16];
    for (unsigned j = 0; j < width; ++j) ink[j] = resolve();
    std::vector<ScenePoint3> points(n * width);
    for (auto& p : points) p = item.point();
    auto at = [&](size_t i, unsigned j) { return points[i * width + j]; };
    for (size_t i = 0; i < n - !closed; ++i) {
      for (unsigned j = 0; j < width; ++j) {
        scene.ink = ink[j];
        scene.straight3(frame, at(i, j), at((i + 1) % n, j));
      }
    }
    if (low != high) {
      auto cap = [&](size_t i, unsigned first, unsigned last, bool square, bool round) {
        const auto a = at(i, first), b = at(i, last);
        const ScenePoint3 mid{(a.x+b.x)/2, (a.y+b.y)/2, (a.z+b.z)/2};
        if (square) {
          scene.ink = ink[first];
          scene.straight3(frame, a, mid);
          scene.ink = ink[last];
          scene.straight3(frame, b, mid);
        }
        if (round) {
          auto project = [&](CadVector axis) {
            return (a.x-mid.x)*axis.x + (a.y-mid.y)*axis.y + (a.z-mid.z)*axis.z;
          };
          const double x = project(axes.x), y = project(axes.y);
          const double r = std::hypot(x, y);
          if (!r) return;
          const double angle = std::atan2(y, x);
          auto local = mul(frame, basis(axes.x, axes.y, axes.z, {mid.x,mid.y,mid.z}));
          scene.ink = ink[first];
          scene.arc(local, 0, 0, r, angle, M_PI / 2);
          scene.ink = ink[last];
          scene.arc(local, 0, 0, r, angle + M_PI / 2, M_PI / 2);
        }
      };
      if (style & 1)
        for (size_t i = !closed; i < n - !closed; ++i) cap(i, high, low, true, false);
      if (!closed && !(flags & 4)) cap(0, high, low, style & 16, style & 32);
      if (!closed && !(flags & 8)) cap(n-1, low, high, style & 256, style & 512);
      if (fill && 4*n*n > multiLineFillWork) {
        ++scene.skipped["MLINE_fill_budget"];
      } else if (fill) {
        multiLineFillWork -= 4*n*n;
        std::vector<Edge2> edges;
        edges.reserve(n * 2);
        auto boundary = [&](size_t i) {
          auto p = i < n ? at(i, low) : at(2*n-1-i, high);
          return transform(frame, {p.x,p.y,p.z});
        };
        auto prior = boundary(2*n-1);
        for (size_t i = 0; i < 2*n; ++i) {
          auto p = boundary(i);
          edges.push_back({prior.x, prior.y, p.x, p.y});
          prior = p;
        }
        scene.ink = interior;
        fillPolygon(edges, [&](double x, double y, double u, double v, double a, double b) {
          require(scene.directFillCount() < maxSegments);
          scene.triangle({}, x, y, u, v, a, b);
        });
      }
    }
    scene.ink = saved;
  }

  size_t oleBytesLeft = 128u << 20;
  size_t graphicsBytesLeft = 128u << 20;
  void savedGraphics(Scene& scene, Mat frame, Cursor item, SceneLayer* parent, uint32_t blockInk,
                     bool image = false) {
    auto size = item.read<uint32_t>();
    if (image) {
      ++scene.skipped["IMAGE_external_pixels"];
      const auto n = item.read<uint8_t>();
      require(size >= 1u + n);
      const auto* bytes = item.take(n);
      size -= 1u + n;
      // Only validated basenames enter the report. No file access here.
      if (n && missingImages.size() < 12 &&
          std::all_of(bytes, bytes+n, [](uint8_t c) {
            return c >= 32 && c != 127 && c != 34 && c != 92 && c != '/' && c != ':';
          })) {
        std::string name(reinterpret_cast<const char*>(bytes), n);
        if (std::find(missingImages.begin(), missingImages.end(), name) == missingImages.end())
          missingImages.push_back(std::move(name));
      }
      if (!size) return;
    }
    require(size >= 16 && size <= (8u << 20));
    if (size > graphicsBytesLeft) { ++scene.skipped["saved_graphics_budget"]; return; }
    graphicsBytesLeft -= size;
    const auto saved = scene.ink;
    cad_layers::GpuMaterials::Scope sublayer(scene.materials);
    bool visible = true, filled = false;
    auto check = [](bool ok) { if (!ok) throw ProxyError("Invalid saved geometry"); };
    auto polygon = [&](const std::vector<CadVector>& v, bool closed, bool fill) {
      if (!visible || v.size() < 2) return;
      const auto n = v.size() - !closed;
      require(n <= verticesLeft);
      verticesLeft -= n;
      std::vector<Edge2> edges;
      if (fill) edges.reserve(n);
      for (size_t i = 0; i < n; ++i) {
        const auto& a = v[i];
        const auto& b = v[(i + 1) % v.size()];
        if (fill) edges.push_back({a.x, a.y, b.x, b.y});
        else scene.straight3({}, {a.x,a.y,a.z}, {b.x,b.y,b.z});
      }
      if (fill) fillPolygon(edges, [&](double x, double y, double u, double w, double a, double b) {
        require(scene.directFillCount() < maxSegments);
        scene.triangle({}, x, y, u, w, a, b);
      });
    };
    try {
      proxyRecords(item.take(size), size, [&](uint32_t type, ProxyReader& r) {
        auto word = [&]() { return r.read<uint32_t>(); };
        auto vector = [&]() {
          const auto v = r.vertex();
          check(std::abs(v.x) <= 1e15 && std::abs(v.y) <= 1e15 && std::abs(v.z) <= 1e15);
          return v;
        };
        auto unit = [&]() {
          const auto v = vector();
          check(std::hypot(v.x, v.y, v.z) >= 1e-15);
          return normalized(v);
        };
        switch (type) {
          case 14: case 22: {
            const auto raw = word();
            const auto method = type == 22 ? raw >> 24 : 0;
            const auto index = type == 14 ? raw : raw & 0xffffu;
            check(method == 0xc0 || method == 0xc1 || method == 0xc2 || index <= 256);
            const auto ink = method == 0xc2 ? raw & 0xffffffu :
                method == 0xc0 ? saved : method == 0xc1 ? blockInk & 0x01ffffffu :
                color(0x01000000u + index, saved, blockInk);
            scene.ink = ink | (saved & 0xf8000000u);
            break;
          }
          case 16: {
            const auto slot = word();
            check(slot < layerOrder.size());
            auto own = &layers.at(layerOrder[slot]).data;
            auto effective = own == zero ? parent : own;
            sublayer.select(effective);
            scene.consultedLayers.insert(effective);
            visible = !placementHidden(effective);
            if (!visible) ++scene.skipped["hidden_layer"];
            break;
          }
          case 18: case 34: break; // Linetype and marker do not change the saved outline.
          case 20: filled = word() != 0; break;
          case 3: case 5: {
            const auto first = vector();
            const auto middle = vector();
            const auto last = vector();
            check((type == 3 || word() == 0) && r.pos == r.size);
            const auto curve = proxyCurve(first, middle, last, type == 3);
            check(curve.has_value());
            if (visible) scene.drawSavedCurve(frame, *curve);
            filled = false;
            break;
          }
          case 2: case 4: {
            const auto center = vector();
            const auto radius = r.read<double>();
            const auto normal = unit();
            auto axes = cadAxes(normal);
            double sweep = 2 * M_PI;
            if (type == 4) {
              axes.x = unit();
              axes.y = cross(normal, axes.x);
              sweep = r.read<double>();
            }
            check(radius > 0 && radius <= 1e15 && std::abs(sweep) <= 2 * M_PI + 1e-6);
            if (visible)
              scene.arc(mul(frame, basis(axes.x, axes.y, axes.z, center)), 0, 0, radius, 0, sweep);
            filled = false;
            break;
          }
          case 6: case 7: case 9: case 32: {
            const auto count = word();
            check(count >= 2 && count <= 262144 && count <= (r.size - r.pos) / 24);
            std::vector<CadVector> v;
            v.reserve(count);
            for (uint32_t i = 0; i < count; ++i) v.push_back(transform(frame, vector()));
            if (type != 9) {
              check(type != 7 || count <= 1024);
              polygon(v, type == 7, type == 7 && filled);
            } else {
              auto left = word();
              check(left <= (r.size - r.pos) / 4);
              std::vector<CadVector> face;
              while (left) {
                const auto n = std::abs(int64_t(r.read<int32_t>()));
                --left;
                check(n >= 3 && n <= 1024 && n <= left);
                left -= n;
                face.clear();
                for (int64_t i = 0; i < n; ++i) {
                  const auto k = word();
                  check(k < count);
                  face.push_back(v[k]);
                }
                polygon(face, true, true);
              }
            }
            filled = false;
            break;
          }
          default: throw ProxyError("Unknown saved command");
        }
      });
    } catch (const ProxyError&) {
      ++scene.skipped["invalid_saved_graphics"];
    }
    scene.ink = saved;
  }

  size_t maskWork = 4u << 20;
  void wipeout(Scene& scene, Mat frame, Cursor item) {
    const size_t n = item.read<uint16_t>();
    if (n * n > maskWork) { ++scene.skipped["WIPEOUT_budget"]; return; }
    maskWork -= n * n;
    std::vector<CadVector> points;
    points.reserve(n);
    for (size_t i = 0; i < n; ++i) {
      const auto p = item.point();
      points.push_back(transform(frame, {p.x, p.y, p.z}));
    }
    for (const auto& depth : scene.depths) depth.trim(points);
    if (points.size() < 3 && !scene.depths.empty()) return;
    ClipPolygon ring;
    auto same = [](ClipPoint a, ClipPoint b) {
      return std::abs(a.x - b.x) < 1e-12 && std::abs(a.y - b.y) < 1e-12;
    };
    for (const auto& p : points) {
      if (!(std::abs(p.x) <= 1e15 && std::abs(p.y) <= 1e15)) {
        ++scene.skipped["WIPEOUT_invalid_boundary"];
        return;
      }
      ClipPoint q{p.x, p.y};
      if (ring.empty() || !same(ring.back(), q)) ring.push_back(q);
    }
    if (ring.size() > 1 && same(ring.front(), ring.back())) ring.pop_back();
    if (!SimplePlan::validBoundary(ring)) {
      ++scene.skipped["WIPEOUT_invalid_boundary"];
      return;
    }
    scene.addMask(std::move(ring));
  }

  void solidBoundary(Scene& scene, Mat frame, Cursor item) {
    const auto bytes = item.read<uint32_t>();
    require(bytes >= 31 && bytes <= (1u << 20));
    if (bytes > sabBytesLeft) { ++scene.skipped["ACIS_budget"]; return; }
    sabBytesLeft -= bytes;
    bool emitted = false;
    auto charge = [&](size_t n) {
      require(n <= verticesLeft && scene.segments + n <= maxSegments);
      verticesLeft -= n;
    };
    auto point = [](const cad_sab::V& v) -> ScenePoint3 {
      for (double x : v) if (!std::isfinite(x) || std::abs(x) > 1e15)
        throw cad_sab::Error("Invalid transformed boundary");
      return {v[0], v[1], v[2]};
    };
    try {
      cad_sab::Reader reader(item.take(bytes), bytes);
      reader.boundaries(
          [&](const cad_sab::V& a, const cad_sab::V& b) {
            charge(1);
            scene.straight3(frame, point(a), point(b));
            emitted = true;
          },
          [&](const std::vector<cad_sab::V>& path) {
            require(path.size() >= 2);
            charge(path.size() - 1);
            const auto a = point(path.front()), b = point(path.back());
            scene.snap(frame, a.x, a.y, 0, a.z, true);
            scene.snap(frame, b.x, b.y, 0, b.z, true);
            auto prev = transform(frame, {a.x, a.y, a.z});
            for (size_t i = 1; i < path.size(); ++i) {
              const auto p = point(path[i]);
              const auto next = transform(frame, {p.x, p.y, p.z});
              scene.worldLine(prev, next);
              prev = next;
            }
            emitted = true;
          },
          [&](const std::string&) { ++scene.skipped["ACIS_unsupported_edge"]; });
      if (!emitted) ++scene.skipped["ACIS_without_supported_boundary"];
    } catch (const cad_sab::Error&) {
      ++scene.skipped["ACIS_invalid_boundary"];
    }
  }

  static std::string missingType(int type, bool includeCode = true) {
    if (type >= 20 && type <= 26) return "DIMENSION";
    switch (type) {
      case 1: return "TEXT";
      case 2: return "ATTRIB";
      case 3: return "ATTDEF";
      case 7: return "INSERT";
      case 8: return "MINSERT";
      case 15: case 16: case 29: case 30: return "POLYLINE";
      case 17: return "ARC";
      case 18: return "CIRCLE";
      case 19: return "LINE";
      case 27: return "POINT";
      case 28: return "3DFACE";
      case 31: return "SOLID";
      case 32: return "TRACE";
      case 33: return "SHAPE";
      case 34: return "VIEWPORT";
      case 35: return "ELLIPSE";
      case 36: return "SPLINE";
      case 37: return "REGION";
      case 38: return "3DSOLID";
      case 39: return "BODY";
      case 40: return "RAY";
      case 41: return "XLINE";
      case 43: return "OLEFRAME";
      case 44: return "MTEXT";
      case 45: return "LEADER";
      case 46: return "TOLERANCE";
      case 47: return "MLINE";
      case 74: return "OLE2FRAME";
      case 77: return "LWPOLYLINE";
      case 78: return "HATCH";
      default: return includeCode ? "DWG_" + std::to_string(type) : "DWG";
    }
  }

  // Count every visible placement exactly once. Only the first eight distinct
  // records retain handles and numeric class IDs in the diagnostic keys.
  std::array<std::pair<int16_t, uint64_t>, 8> invalidSamples{};
  size_t invalidSampleCount = 0;

  void reportInvalid(Scene& scene, Cursor item) {
    const auto type = item.read<int16_t>();
    const auto handle = item.read<uint64_t>();
    const auto reason = item.read<uint8_t>();
    require(handle && item.p == item.end && reason >= 1 && reason <= 3);
    const std::string prefix = reason == 1 ? "NONFINITE_" : reason == 2 ? "NORMAL_" : "RECORD_";
    const auto record = std::make_pair(type, handle);
    const auto end = invalidSamples.begin() + invalidSampleCount;
    if (std::find(invalidSamples.begin(), end, record) == end) {
      if (invalidSampleCount == invalidSamples.size()) {
        ++scene.skipped[prefix + missingType(type, false)];
        return;
      }
      invalidSamples[invalidSampleCount++] = record;
    }
    char hex[17];
    std::snprintf(hex, sizeof(hex), "%llX", static_cast<unsigned long long>(handle));
    ++scene.skipped[prefix + missingType(type) + "_0x" + hex];
  }

  void indexedMesh(Scene& scene, Mat frame, Cursor item) {
    const auto bytes = item.read<uint32_t>();
    require(bytes == size_t(item.end - item.p));
    const size_t n = item.read<uint16_t>(), faces = item.read<uint16_t>();
    require(n >= 3 && n <= 16384 && faces && faces <= 16384 && bytes == 4 + n * 24 + faces * 8);
    require(n + 4 * faces <= verticesLeft && scene.directFillCount() + 2 * faces <= maxSegments);
    verticesLeft -= n + 4 * faces;
    std::vector<ScenePoint3> points;
    points.reserve(n);
    for (size_t i = 0; i < n; ++i) points.push_back(item.point());
    for (size_t i = 0; i < faces; ++i) {
      uint16_t ids[4];
      facePoints.clear();
      for (size_t k = 0; k < 4; ++k) {
        const auto id = item.read<uint16_t>();
        if (!id && k == 3) break;
        require(id && id <= n && std::find(ids, ids + k, id) == ids + k);
        ids[k] = id;
        facePoints.push_back(points[id - 1]);
      }
      scene.face(frame, facePoints);
    }
  }

  static Mat insertFrame(Scene& scene, Mat parent, ScenePoint3 base, Cursor& input, Mat* grid) {
    const auto at = input.point();
    const auto scale = input.point();
    const auto angle = input.number();
    const auto normal = input.normal();
    require(scale.x != 0 && scale.y != 0 && scale.z != 0);
    const double c = std::cos(angle), s = std::sin(angle);
    Mat local{c * scale.x, s * scale.x, -s * scale.y, c * scale.y, at.x, at.y};
    local.i = scale.z;
    local.x -= local.a * base.x + local.c * base.y;
    local.y -= local.b * base.x + local.d * base.y;
    const Mat plane = scene.projectedOcs(parent, normal, at.z - scale.z * base.z);
    // Cell displacements rotate with the reference but are not scaled by it.
    if (grid) {
      *grid = mul(plane, Mat{c, s, -s, c, 0, 0});
      grid->x = grid->y = grid->z = 0;
    }
    const Mat result = mul(plane, local);
    for (double v : {result.a, result.b, result.c, result.d, result.e, result.f,
                     result.g, result.h, result.i, result.x, result.y, result.z})
      require(std::isfinite(v) && std::abs(v) <= 1e15);
    return result;
  }

  // Unlike compact clips these vertices are local to the referenced block.
  // Prepare the actual placed ring before drawing or generating snap points.
  size_t clipWork = 128 * 128 * 128;
  bool beginClip(Scene& scene, Mat placed, Cursor& item) {
    const auto flags = item.read<uint8_t>();
    const double z = item.number(), high = item.number(), low = item.number();
    const size_t count = item.read<uint16_t>();
    if (count*count > clipWork) return false;
    clipWork -= count*count;
    CadClip boundary;
    boundary.inverted = flags & 1;
    boundary.polygon.reserve(count);
    for (size_t i = 0; i < count; ++i) {
      const auto p = transform(placed, {item.number(), item.number(), z});
      if (!(std::abs(p.x) <= 1e15 && std::abs(p.y) <= 1e15)) return false;
      boundary.polygon.push_back({p.x, p.y});
    }
    if (!SimplePlan::validBoundary(boundary.polygon)) return false;
    boundary.prepare(3 * 128 * 128);
    if (boundary.polygon.size() < 3 || boundary.regions.empty()) return false;
    if (flags & 6) {
      ClipDepth depth;
      if (flags & 2) depth.high = high;
      if (flags & 4) depth.low = low;
      if (!depth.place(placed, {0,0,1}, {0,0,z})) return false;
      depth.clipLevel = scene.activeClips.size()+1;
      scene.depths.push_back(depth);
    }
    scene.activeClips.push_back(std::move(boundary));
    ++scene.clippedInserts;
    return true;
  }

  // Charge retained definitions against the same 2 MiB as member indices.
  // Geometry, clipping, pattern budgets and ordering remain per placement.
  std::map<const uint8_t*, ImportedHatch> hatchDefinitions;
  static size_t hatchBytes(const ImportedHatch& hatch) {
    auto storage = [](const auto& v) { return v.capacity() * sizeof(v[0]) + 32; };
    size_t bytes = sizeof(hatch) + 128 + storage(hatch.paths) + storage(hatch.lines) +
                   storage(hatch.edges) + storage(hatch.loops) + storage(hatch.splines) +
                   storage(hatch.dashes);
    for (const auto& v : hatch.edges) bytes += storage(v);
    for (const auto& v : hatch.loops) bytes += storage(v);
    for (const auto& v : hatch.dashes) bytes += storage(v);
    for (const auto& s : hatch.splines) bytes += storage(s.knots) + storage(s.points);
    return bytes;
  }

  void drawHatch(Scene& scene, Mat frame, Cursor item, bool cacheable) {
    const auto key = item.p;
    if (cacheable) {
      const auto found = hatchDefinitions.find(key);
      if (found != hatchDefinitions.end()) {
        ++hatchReuses;
        found->second.draw(scene, frame, false);
        return;
      }
    }
    ImportedHatch hatch;
    hatch.read(item, true);
    if (item.end - item.p >= 4) {
      hatch.data.backgroundRgb = item.read<uint32_t>();
      require(!hatch.data.is_solid_fill && hatch.data.backgroundRgb <= 0xffffff);
    }
    if (item.p != item.end) hatch.data.transparency = item.read<uint8_t>();
    require(item.p == item.end);
    hatch.draw(scene, frame, false);
    if (!cacheable || !membersLeft) return;
    const auto cost = (hatchBytes(hatch) + sizeof(Member) - 1) / sizeof(Member);
    if (cost > membersLeft) return;
    try {
      // Vector buffers survive the move. draw() rebinds inline gradient stops.
      hatchDefinitions.emplace(key, std::move(hatch));
      membersLeft -= cost;
    } catch (const std::bad_alloc&) {
      membersLeft = 0;
    }
  }

  void visit(Scene& scene, Block& block, Mat frame, SceneLayer* inherited,
             uint32_t blockInk, unsigned depth, bool attributes = false, uint64_t cloud = 0) {
    require(depth <= 48 && !block.visiting);
    block.visiting = true;
    Cursor input = block.body;
    // Static references are hints only. Nested blocks may repeat even with
    // one direct reference, so retain the second-visit fallback for them.
    const Member* cached = block.members.get();
    Member* building = nullptr;
    if ((block.references >= 3 || block.seen) && !cached && !attributes &&
        !block.uniformLines && block.count >= 8 && block.count <= membersLeft) {
      block.members.reset(new (std::nothrow) Member[block.count]);
      building = block.members.get();
      // Under memory pressure, stop attempting optional allocations.
      membersLeft = building ? membersLeft - block.count : 0;
    }
    // A repeated parent also repeats the static labels of its nested blocks.
    struct RestoreHint {
      bool &hint;
      bool previous;
      ~RestoreHint() { hint = previous; }
    } restore{scene.repeatedTextBlock, scene.repeatedTextBlock};
    scene.repeatedTextBlock = !attributes && (scene.repeatedTextBlock || block.references >= 2 || block.seen);
    const bool repeated = block.seen;
    block.seen = true;
    if (cached) indexedReads += block.count;
    // Visibility is fixed before traversal. Layer zero inherits from this placement only.
    SceneLayer* source = nullptr;
    SceneLayer* layer = nullptr;
    bool hidden = false;
    for (uint32_t i = 0; i < block.count; ++i) {
      require(++scene.visited <= maxVisits);
      const auto kind = input.read<uint8_t>();
      require(!attributes || kind == 0 || kind == 14 || kind == invalidGeometry);
      const auto id = input.read<uint64_t>();
      const auto encoded = input.read<uint32_t>();
      const auto weight = input.read<uint8_t>();
      Cursor item = input;
      const auto* previous = source;
      if (cached) {
        input.p = cached[i].end;
        source = cached[i].source;
      } else {
        input.skipPayload(kind);
        if (!source || source->handle != id) {
          const auto found = layers.find(id);
          require(found != layers.end());
          source = &found->second.data;
        }
        if (building) building[i] = {input.p, source};
      }
      item.end = input.p;
      if (source != previous) {
        layer = source;
        if (layer == zero && inherited) layer = inherited;
        scene.consultedLayers.insert(layer);
        hidden = placementHidden(layer);
      }
      if (hidden) {
        ++scene.skipped["hidden_layer"];
        continue;
      }
      if (kind == invalidGeometry) {
        reportInvalid(scene, item);
        continue;
      }
      if (!kind) {
        ++scene.skipped[missingType(item.read<uint16_t>())];
        continue;
      }
      cad_layers::GpuMaterials::Scope material(scene.materials, layer);
      const unsigned code = weight == 29 ? layer->linewt : weight == 30 ? blockInk >> 27 : weight;
      scene.ink = color(encoded, layer->ink, blockInk) | (code <= 23 ? code << 27 : 0);
      if (cloud) scene.applyCloudSlot(cloud);
      if (scene.tableSlot) {
        require((kind == 1 || kind == 35 || kind == 14) && encoded > 0x01000000 && encoded < 0x01000100);
        scene.ink = 0xf0000000u | (scene.tableSlot << 8) | (encoded & 255);
      }
      // The packet scan proved identical headers and fixed strides. Validate
      // every coordinate on the first visible traversal. Subsequent placements
      // still run straight3 for each world line and all three snap points.
      if (i == 0 && block.uniformLines && block.validatedLines && !cloud &&
          !scene.tableSlot && scene.activeClips.empty()) {
        require(block.count - 1 <= maxVisits - scene.visited);
        scene.visited += block.count - 1;
        const size_t bytes = kind == 35 ? 32 : 48;
        auto record = item.p;
        for (uint32_t j = 0; j < block.count; ++j) {
          double p[6];
          std::memcpy(p, record, bytes);
          if (kind == 35)
            scene.straight3(frame, {p[0], p[1], 0}, {p[2], p[3], 0});
          else
            scene.straight3(frame, {p[0], p[1], p[2]}, {p[3], p[4], p[5]});
          require(scene.segments <= maxSegments && scene.directFillCount() <= maxSegments);
          if (j + 1 < block.count) record += 14 + bytes;
        }
        ++linePlacements;
        lineReuses += block.count;
        input.p = input.end;
        break;
      }
      switch (kind) {
        case 18: {
          // Both the label and its optional border use the text handle.
          Cursor probe = item;
          probe.read<uint32_t>();
          const auto handle = probe.read<uint64_t>();
          require(!depth && handle && !layer->locked);
          if (scene.cloudSlots.size() < 32766)
            scene.cloudSlots.emplace(handle, scene.cloudSlots.size() + 1);
          scene.applyCloudSlot(handle);
          label(scene, frame, item, false);
          break;
        }
        case 19: {
          const auto handle = item.read<uint64_t>();
          require(!depth && handle && !layer->locked);
          // Explicit draw order can place the border before its label.
          if (scene.cloudSlots.size() < 32766)
            scene.cloudSlots.emplace(handle, scene.cloudSlots.size() + 1);
          scene.applyCloudSlot(handle);
          polyline(scene, frame, item);
          break;
        }
        case 14: label(scene, frame, item, true); break;
        case 44: {
          const auto bytes = item.read<uint32_t>();
          require(bytes == size_t(item.end - item.p));
          const double padding = item.number();
          require(padding >= 0 && padding <= 2);
          label(scene, frame, item, false, false, 1, 0, padding);
          break;
        }
        case 43: tchDimension(scene, frame, item, layer, blockInk, depth); break;
        case 42: multiLine(scene, frame, item, blockInk); break;
        case 41: {
          const auto bytes = item.read<uint32_t>();
          require(bytes >= 128 && bytes <= (16u << 20));
          if (bytes > oleBytesLeft) {
            ++scene.skipped["OLE_presentation_budget"];
            break;
          }
          oleBytesLeft -= bytes;
          const bool excluded = scene.snapExcluded;
          scene.snapExcluded = true;
          scene.olePresentation({item.take(bytes), bytes}, frame);
          scene.snapExcluded = excluded;
          break;
        }
        case 40: multiLeader(scene, frame, item, layer, blockInk, depth); break;
        case 38: case 39:
          leader(scene, frame, item, blockInk, layer, depth, kind == 39);
          break;
        case 36: polyline<36>(scene, frame, item); break;
        case 37: polyline<37>(scene, frame, item); break;
        case 35: {
          const ScenePoint3 a{item.number(), item.number(), 0};
          const ScenePoint3 b{item.number(), item.number(), 0};
          scene.straight3(frame, a, b);
          break;
        }
        case 1: {
          const auto a = item.point();
          const auto b = item.point();
          scene.straight3(frame, a, b);
          break;
        }
        case 2: case 3: {
          const auto center = item.point();
          const auto radius = item.number();
          const auto normal = item.normal();
          if (radius < 0) {
            ++scene.skipped["invalid_radius"];
          } else if (kind == 2) {
            SceneCircle circle{center, normal, radius};
            scene.drawCircle(&circle, frame);
          } else {
            SceneArc arc{center, normal, radius, item.number(), item.number()};
            require(std::abs(arc.end_angle - arc.start_angle) <= 2 * M_PI + 1e-6);
            scene.drawArc(&arc, frame);
          }
          break;
        }
        case 4: {
          const auto p = item.point();
          scene.drawPoint({p.x, p.y, p.z}, frame, layer);
          break;
        }
        case 20: {
          const auto ref = item.read<uint64_t>();
          auto next = blocks.find(ref);
          if (next == blocks.end() || next->second.visiting) {
            ++scene.skipped["dimension_without_display_block"];
            break;
          }
          visit(scene, next->second, frame, layer, scene.ink, depth + 1);
          break;
        }
        case 27: ++scene.skipped["XCLIP"]; break;
        case 5: case 21: case 22: case 23: case 25: case 26: {
          const auto ref = item.read<uint64_t>();
          const auto next = blocks.find(ref);
          if (next == blocks.end()) {
            ++scene.skipped["missing_block"];
            break;
          }
          auto& child = next->second;
          Mat grid;
          const auto placed = insertFrame(scene, frame, child.base, item, kind == 25 ? &grid : nullptr);
          const auto insertInk = scene.ink;
          if (kind == 26 && !beginClip(scene, placed, item)) {
            ++scene.skipped["XCLIP"];
            break;
          }
          if (kind == 25 || kind == 21 || kind == 26) {
            const unsigned cols = kind == 25 ? item.read<uint16_t>() : 1;
            const unsigned rows = kind == 25 ? item.read<uint16_t>() : 1;
            const double dx = kind == 25 ? item.number() : 0;
            const double dy = kind == 25 ? item.number() : 0;
            const auto bytes = item.read<uint32_t>();
            const auto count = item.read<uint32_t>();
            require(bytes == size_t(item.end - item.p) && (count != 0 || bytes == 0));
            Block labels{{}, count, item};
            auto shifted = [](Mat m, CadVector delta) {
              m.x += delta.x;
              m.y += delta.y;
              m.z += delta.z;
              require(std::abs(m.x) <= 1e15 && std::abs(m.y) <= 1e15 && std::abs(m.z) <= 1e15);
              return m;
            };
            for (unsigned row = 0; row < rows; ++row) {
              for (unsigned col = 0; col < cols; ++col) {
                if (row || col) require(++scene.visited <= maxVisits);
                const auto delta = transform(grid, {col*dx, row*dy, 0});
                visit(scene, child, shifted(placed, delta), layer, insertInk, depth + 1);
                // ATTRIB is already in parent space. Only add the cell displacement.
                if (count) visit(scene, labels, shifted(frame, delta), layer, insertInk, depth + 1, true);
              }
            }
            if (kind == 26) scene.finishClip(insertInk);
            break;
          }
          uint64_t outline = 0;
          if (kind == 22) {
            const auto key = item.read<uint64_t>();
            require(!depth && key && child.count == 2);
            if (!layer->locked && scene.cloudSlots.size() < 32766) {
              scene.cloudSlots.emplace(key, scene.cloudSlots.size() + 1);
              outline = key;
            }
          }
          const auto priorTable = scene.tableSlot;
          if (kind == 23) {
            const auto key = item.read<uint64_t>();
            require(!depth && key && child.count <= 1286);
            if (!layer->locked && scene.tableCount < 32767) {
              scene.tableSlot = scene.cloudSlots.emplace(key, 0x8000u + ++scene.tableCount).first->second;
            }
          }
          visit(scene, child, placed, layer, insertInk, depth + 1, false, outline);
          scene.tableSlot = priorTable;
          break;
        }
        case 6: {
          SceneEllipse ellipse;
          ellipse.center = item.point();
          ellipse.sm_axis = item.point();
          ellipse.axis_ratio = item.number();
          ellipse.start_angle = item.number();
          ellipse.end_angle = item.number();
          ellipse.extrusion = item.normal();
          require(std::abs(ellipse.end_angle - ellipse.start_angle) <= 2 * M_PI + 1e-6);
          if (ellipse.axis_ratio <= 0) ++scene.skipped["invalid_ellipse"];
          else scene.drawEllipse(&ellipse, frame);
          break;
        }
        case orientedHatch:
        case 13: {
          item.take(4);
          auto hatchFrame = frame;
          if (kind == orientedHatch) {
            const auto axis = item.normal();
            hatchFrame = scene.projectedOcs(frame, axis, item.number());
          }
          const auto beginHatch = std::chrono::steady_clock::now();
          drawHatch(scene, hatchFrame, item, repeated || block.references >= 2);
          scene.hatchNs += std::chrono::duration_cast<std::chrono::nanoseconds>(
              std::chrono::steady_clock::now() - beginHatch).count();
          break;
        }
        case 45: savedGraphics(scene, frame, item, layer, blockInk, true); break;
        case 34:
          // Saved outlines cannot establish that external raster pixels exist.
          ++scene.skipped["IMAGE_external_pixels"];
          [[fallthrough]];
        case 33: savedGraphics(scene, frame, item, layer, blockInk); break;
        case 32: wipeout(scene, frame, item); break;
        case 31: solidBoundary(scene, frame, item); break;
        case 16: indexedMesh(scene, frame, item); break;
        case 15: {
          const bool closed = item.read<uint8_t>() != 0;
          const auto n = item.read<uint32_t>();
          require(n <= verticesLeft && n <= maxSegments - scene.segments);
          verticesLeft -= n;
          const auto first = item.point();
          auto last = first;
          for (uint32_t i = 1; i < n; ++i) {
            const auto next = item.point();
            scene.straight3(frame, last, next);
            last = next;
          }
          if (closed) scene.straight3(frame, last, first);
          break;
        }
        case 17: {
          const auto handle = item.read<uint64_t>();
          static constexpr uint8_t palette[] = {1,2,3,4,5,6,7,8,9,30,40,110,150,200,230};
          const auto aci = encoded - 0x01000000u;
          const auto it = std::find(std::begin(palette), std::end(palette), aci);
          require(!depth && !layer->locked && handle && it != std::end(palette) && weight <= 23);
          if (scene.penHandles.size() < 8192 && scene.penHandles.insert(handle).second) {
            scene.ink = 0xf8000000u | (32767u << 9) | (uint32_t(it - palette) << 5) |
                        weight | (aci == 7 ? 0x01000000u : 0u);
          }
          polyline(scene, frame, item);
          break;
        }
        case 7: polyline(scene, frame, item); break;
        case 8: {
          facePoints.resize(4);
          for (auto& p : facePoints) p = item.point();
          // The filled-face renderer emits no edge strokes. Invisible edges
          // must not introduce selectable lines or artificial diagonals.
          require(item.read<uint8_t>() <= 15);
          scene.face(frame, facePoints);
          break;
        }
        case 9: case 10: {
          ScenePoint2 p[4];
          for (auto& corner : p) corner = {item.number(), item.number()};
          const auto elevation = item.number();
          const auto ocs = scene.projectedOcs(frame, item.normal(), elevation);
          scene.drawSolid(ocs, p[0], p[1], p[2], p[3], kind == 10);
          break;
        }
        case 24: {
          const bool closed = item.read<uint8_t>() != 0;
          const auto n = item.read<uint32_t>();
          require(n <= verticesLeft && scene.segments + (n-1)*32ull <= maxSegments);
          verticesLeft -= n;
          const auto start = item.point(), end = item.point();
          std::vector<ScenePoint3> fit(n);
          for (auto& p : fit) p = item.point();
          // Interpolate in local XYZ before nonuniform scaling or projection.
          require(cadFitCurve<3>(fit, [&](auto a, auto b) {
            scene.worldLine(transform(frame, {a.x,a.y,a.z}), transform(frame, {b.x,b.y,b.z}));
          }, &start, &end, closed));
          break;
        }
        case 11: spline(scene, frame, item); break;
        case 12: spline(scene, frame, item, true); break;
      }
      require(scene.segments <= maxSegments && scene.directFillCount() <= maxSegments);
    }
    require(input.p == input.end);
    if (block.uniformLines && !hidden) block.validatedLines = true;
    block.visiting = false;
  }

public:
  std::optional<SimplePlan::WorkingView> camera;
  double viewTwist = 0;

  LargeScene(const uint8_t* bytes, size_t size) {
    require(bytes && size >= 4 && size <= maxPacket);
    Cursor input{bytes, bytes + size};
    require(std::memcmp(input.take(4), "OCL5", 4) == 0);
    units = input.read<uint16_t>();
    require(units <= 24);
    const auto viewFlags = input.read<uint8_t>();
    require(viewFlags <= 15);
    lineweightDisplay = !(viewFlags & 2);
    fillMode = !(viewFlags & 4);
    if (viewFlags & 1) {
      auto& view = camera.emplace();
      view.x = input.number();
      view.y = input.number();
      view.halfSpan = input.number();
      require(view.halfSpan > 0);
    }
    if (viewFlags & 8) viewTwist = input.number();
    currentLayer = input.read<uint64_t>();
    pointMode = input.read<uint16_t>();
    pointSize = input.number();
    readLayers(input);
    require(!currentLayer || layers.count(currentLayer));
    model = input.read<uint64_t>();
    const auto count = input.read<uint32_t>();
    require(model && count && count <= 65536);
    blocks.reserve(count);
    // Retain at most 512 KiB of forward references until definitions arrive.
    // Overflow affects index admission only, never reference resolution.
    std::vector<uint64_t> forward;
    size_t remaining = 2000000;
    for (uint32_t i = 0; i < count; ++i) {
      const auto id = input.read<uint64_t>();
      const auto base = input.point();
      const auto n = input.read<uint32_t>();
      require(id && n <= remaining);
      remaining -= n;
      const auto start = input.p;
      bool uniformLines = n >= 2;
      for (uint32_t j = 0; j < n; ++j) {
        const auto kind = input.read<uint8_t>();
        input.take(13);
        if (uniformLines)
          uniformLines = (kind == 1 || kind == 35) && (!j || !std::memcmp(start, input.p - 14, 14));
        Cursor payload = input;
        input.skipPayload(kind);
        if (kind == 5 || kind == 20 || kind == 21 || kind == 25 || kind == 26) {
          const auto ref = payload.read<uint64_t>();
          const auto found = blocks.find(ref);
          if (found != blocks.end()) ++found->second.references;
          else if (forward.size() < 65536) forward.push_back(ref);
        }
      }
      auto [entry, inserted] = blocks.emplace(id, Block{base, n, {start, input.p}});
      require(inserted);
      entry->second.uniformLines = uniformLines;
    }
    for (const auto ref : forward) {
      const auto found = blocks.find(ref);
      if (found != blocks.end()) ++found->second.references;
    }
    require(blocks.count(model));
    if (input.end - input.p == 8 && std::memcmp(input.p, "FIX1", 4) == 0) {
      input.take(4);
      repairedBulges = input.read<uint32_t>();
      require(repairedBulges > 0 && repairedBulges <= maxPacket / 16);
    } else if (input.p != input.end) {
      require(count == 1 && blocks.at(model).count == 0 && input.end - input.p == 4 &&
              std::memcmp(input.take(4), "EMP1", 4) == 0);
      blankExternal = true;
    }
  }

  bool isBlankExternal() const { return blankExternal; }

  void prepare(SceneDrawing& drawing) {
    require(drawing.layers.empty());
    drawing.units = units;
    drawing.currentLayer = currentLayer;
    drawing.pointMode = pointMode;
    drawing.pointSize = pointSize;
    drawing.layers.reserve(layerOrder.size());
    for (const auto id : layerOrder) drawing.layers.push_back(&layers.at(id).data);
  }

  std::vector<std::string> missingImages;
  std::string reuseReport() const {
    std::string images = R"(,"missingImages":[)";
    for (const auto& name : missingImages) {
      if (images.back() != '[') images += ',';
      images += '"' + name + '"';
    }
    if (repairedBulges) images += R"(],"repairedBulges":)" + std::to_string(repairedBulges);
    else images += ']';
    return images + R"(,"lineweightDisplay":)" + (lineweightDisplay ? "true" : "false") +
           R"(,"fillMode":)" + (fillMode ? "true" : "false") +
           R"(,"linePlacements":)" + std::to_string(linePlacements) +
           R"(,"emptyTextPlacements":)" + std::to_string(emptyTextPlacements) +
           R"(,"reusedLines":)" + std::to_string(lineReuses) +
           R"(,"indexedReads":)" + std::to_string(indexedReads) +
           R"(,"hatchReuses":)" + std::to_string(hatchReuses);
  }

  void draw(Scene& scene) {
    scene.fillMode = fillMode;
    scene.endpointHints.resize(65536);
    visit(scene, blocks.at(model), {}, nullptr, foreground, 0);
    std::vector<uint32_t>().swap(scene.endpointHints);
  }
};
