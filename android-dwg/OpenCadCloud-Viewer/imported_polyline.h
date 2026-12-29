#pragma once

#include "scene/scene.h"
#include <stdexcept>
#include <vector>

// Ordinary source polylines must never acquire the app pen ownership marker.
// Keep the full outgoing width and bulge at every vertex, including closure.
struct ImportedPolyline {
  double elevation = 0, constantWidth = 0;
  bool closed = false;
  std::vector<ScenePoint2> points;
  std::vector<double> bulges;
  std::vector<SceneWidth> widths;

  template<class Reader>
  size_t read(Reader& input) {
    return readPayload(input, this);
  }

  // Mirror polyline::span_limit. Both the strip and its centerline use
  // the same two-degree sampler, independent of the sign of the bulge.
  static size_t spanLimit(double bulge) {
    const double b = std::abs(bulge);
    if (b <= geo::straightBulge) return 1;
    if (b <= 0.125) return 16;
    if (b <= 0.25) return 29;
    if (b <= 0.5) return 54;
    if (b <= 1.0) return 90;
    if (b <= 2.0) return 127;
    if (b <= 4.0) return 152;
    return 180;
  }

  // A null target validates and prices the same payload without allocating
  // any vertex arrays. The real parse retains the complete original path.
  template<class Reader>
  static size_t readPayload(Reader& input, ImportedPolyline* target) {
    const double elevation = input.number();
    const auto closure = input.little(1);
    const double constant = input.number();
    const size_t count = input.little(2);
    if (closure > 1 || constant < 0 || count < 2 || count > 4096)
      throw std::invalid_argument("Invalid imported polyline");
    if (target) {
      target->elevation = elevation;
      target->closed = closure == 1;
      target->constantWidth = constant;
      target->points.resize(count);
      target->bulges.resize(count);
      target->widths.resize(count);
    }
    bool variable = false;
    size_t cost = 0;
    for (size_t i = 0; i < count; ++i) {
      const ScenePoint2 point{input.number(), input.number()};
      const double bulge = input.number();
      const SceneWidth width{input.number(), input.number()};
      if (width.start < 0 || width.end < 0)
        throw std::invalid_argument("Invalid polyline width");
      const bool hasWidth = width.start != 0 || width.end != 0;
      variable |= hasWidth;
      if (target) {
        target->points[i] = point;
        target->bulges[i] = bulge;
        target->widths[i] = width;
      }
      if (closure || i + 1 < count) {
        // Match polyline::dense_cost, including the closing bevel.
        const size_t spans = spanLimit(bulge);
        cost += (constant != 0 || hasWidth) ? 3 * spans + 1 : spans;
      }
    }
    if (variable && constant != 0)
      throw std::invalid_argument("Conflicting polyline widths");
    if (target && !variable) target->widths.clear();
    return cost;
  }

  void draw(Scene& scene) {
    ScenePolyline path{};
    path.extrusion.z = 1;
    path.elevation = elevation;
    path.flag = 1 | 8 | 16 | (closed ? 512 : 0);
    path.num_points = points.size();
    path.points = points.data();
    path.num_bulges = bulges.size();
    path.bulges = bulges.data();
    if (!widths.empty()) {
      path.flag |= 32;
      path.num_widths = widths.size();
      path.widths = widths.data();
    } else if (constantWidth > 0) {
      path.flag |= 4;
      path.const_width = constantWidth;
    }
    scene.drawLightPolyline(&path, {});
  }
};
