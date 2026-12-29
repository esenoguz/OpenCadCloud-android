#pragma once
#include "scene/scene.h"
#include <algorithm>
#include <array>
#include <stdexcept>
#include <vector>

// Own all arrays until the synchronous Scene::hatch call returns. No synthetic
// DWG object or file-backed pointer is registered with the document.
struct ImportedHatch {
  struct SplineStorage {
    std::vector<double> knots;
    std::vector<HatchPathSeg::ControlPoint> points;
  };
  std::vector<SplineStorage> splines;
  SceneHatch data{};
  std::vector<HatchPath> paths;
  std::vector<std::vector<HatchPolylinePath>> loops;
  std::vector<std::vector<HatchPathSeg>> edges;
  std::vector<HatchDefLine> lines;
  std::vector<std::vector<double>> dashes;
  std::array<HatchColor, 2> stops{};

  template<class Reader>
  void read(Reader& input, bool allowSplines = false) {
    data.elevation = input.number();
    data.extrusion.z = 1;
    data.style = input.little(1);
    const auto mode = input.little(1);
    data.preflightPattern = allowSplines && mode == 3;
    data.is_solid_fill = mode != 1 && !data.preflightPattern;
    data.num_paths = input.little(2);
    if (data.style > 2 || (mode > 2 && !data.preflightPattern) || !data.num_paths || data.num_paths > (allowSplines ? 512u : 128u))
      throw std::invalid_argument("Invalid hatch header");
    paths.resize(data.num_paths);
    loops.resize(data.num_paths);
    edges.resize(data.num_paths);
    size_t sampleBudget = 65536;
    // Match the large packet's per-loop overhead and two-degree angular step.
    size_t total = data.num_paths > 128 ? (data.num_paths - 128) * 8 : 0;
    for (size_t i = 0; i < paths.size(); ++i) {
      auto& path = paths[i];
      path.flag = input.little(1);
      path.closed = true;
      const size_t count = input.little(2);
      total += count;
      if (path.flag & 32) {
        if (!allowSplines || (path.flag & 2) || count > 256 || count > sampleBudget)
          throw std::invalid_argument("Invalid open hatch chain");
        sampleBudget -= count;
      }
      if ((path.flag & ~63u) || !count || count > 4096 || total > 8192)
        throw std::invalid_argument("Invalid hatch loop");
      if (!(path.flag & 2)) {
        edges[i].resize(count);
        bool curved = false;
        for (auto& edge : edges[i]) {
          edge.curve_type = input.little(1);
          if (allowSplines && edge.curve_type == 4) {
            edge.degree = input.little(1);
            edge.is_periodic = input.little(1) != 0;
            const size_t n = input.little(2);
            if (edge.degree < 1 || edge.degree > 15 || n <= size_t(edge.degree) ||
                n > 4096 || (n - edge.degree) * 32 > sampleBudget)
              throw std::invalid_argument("Invalid hatch spline");
            sampleBudget -= (n - edge.degree) * 32;
            auto& s = splines.emplace_back();
            s.knots.resize(n + edge.degree + 1);
            s.points.resize(n);
            for (auto& knot : s.knots) knot = input.number();
            for (auto& c : s.points) {
              c.point = {input.number(), input.number()};
              c.weight = input.number();
            }
            edge.is_rational = true;
            edge.num_knots = s.knots.size();
            edge.num_control_points = n;
            edge.knots = s.knots.data();
            edge.control_points = s.points.data();
            curved = true;
            continue;
          }
          const size_t cost = edge.curve_type == 1 ? 1 : 180;
          if (cost > sampleBudget) throw std::invalid_argument("Excessive hatch sampling");
          sampleBudget -= cost;
          if (edge.curve_type == 1) {
            edge.first_endpoint = {input.number(), input.number()};
            edge.second_endpoint = {input.number(), input.number()};
            continue;
          }
          if (edge.curve_type != 2 && edge.curve_type != 3)
            throw std::invalid_argument("Unsupported hatch edge");
          curved = true;
          edge.center = {input.number(), input.number()};
          const double x = input.number(), y = input.number(), ratio = input.number();
          edge.start_angle = input.number();
          edge.end_angle = input.number();
          const auto ccw = input.little(1);
          const double length = std::hypot(x, y);
          if (ccw > 1 || ratio <= 0 || ratio > 1 || length > 1e8 || length * ratio <= 1e-8 ||
              std::abs(edge.end_angle - edge.start_angle) > 2 * M_PI)
            throw std::invalid_argument("Invalid hatch curve");
          edge.is_ccw = ccw;
          if (edge.curve_type == 2) {
            if (x <= 0 || y != 0 || ratio != 1) throw std::invalid_argument("Invalid hatch radius");
            edge.radius = x;
          } else {
            edge.endpoint = {x, y};
            edge.minor_major_ratio = ratio;
          }
        }
        if (!curved && !allowSplines) throw std::invalid_argument("Missing curved hatch edge");
        path.num_segs_or_paths = count;
        path.segs = edges[i].data();
        continue;
      }
      if (count < 2) throw std::invalid_argument("Invalid hatch polyline");
      loops[i].resize(count);
      for (auto& vertex : loops[i]) {
        vertex.point = {input.number(), input.number()};
        vertex.bulge = input.number();
        const double bulge = std::abs(vertex.bulge);
        if (!std::isfinite(bulge)) throw std::invalid_argument("Invalid hatch bulge");
        // Same conservative two-degree sampling bound as hatch.rs.
        const double minimum = count == 2 && bulge >= 1e-10 ? 2.0 : 1.0;
        const size_t cost = bulge == 1.0 ? 90 : static_cast<size_t>(std::clamp(115.0 * bulge, minimum, 180.0));
        if (cost > sampleBudget) throw std::invalid_argument("Excessive hatch sampling");
        sampleBudget -= cost;
        if (vertex.bulge != 0) path.bulges_present = true;
      }
      path.num_segs_or_paths = count;
      if (count == 2) {
        const auto& a = loops[i][0];
        const auto& b = loops[i][1];
        if (a.bulge == -b.bulge || std::max(std::abs(a.bulge), std::abs(b.bulge)) < 1e-10 ||
            std::hypot(a.point.x - b.point.x, a.point.y - b.point.y) <= 1e-8)
          throw std::invalid_argument("Degenerate two-vertex hatch");
      }
      path.polyline_paths = loops[i].data();
    }
    if (!data.is_solid_fill) {
      const size_t count = input.little(2);
      if (!count || count > 128) throw std::invalid_argument("Invalid hatch pattern");
      lines.resize(count);
      dashes.resize(count);
      for (size_t i = 0; i < count; ++i) {
        auto& line = lines[i];
        line.angle = input.number();
        line.pt0 = {input.number(), input.number()};
        line.offset = {input.number(), input.number()};
        line.num_dashes = input.little(2);
        if (line.num_dashes > 128) throw std::invalid_argument("Invalid hatch dashes");
        dashes[i].resize(line.num_dashes);
        for (auto& dash : dashes[i]) dash = input.number();
        line.dashes = dashes[i].data();
      }
    } else if (mode == 2) {
      // Preserve both stops. The shared Android renderer currently draws
      // gradients with solid entity ink, including in the compatibility path.
      data.is_gradient_fill = 1;
      data.gradient_angle = input.number();
      data.num_colors = 2;
      for (size_t i = 0; i < stops.size(); ++i) {
        const auto rgb = input.little(4);
        if (rgb > 0xffffff) throw std::invalid_argument("Invalid hatch stop");
        stops[i].shift_value = i;
        stops[i].color.rgb = 0xc2000000u | rgb;
      }
    }
  }

  void draw(Scene& scene, Mat frame, bool strict = true) {
    data.paths = paths.data();
    data.num_deflines = lines.size();
    data.deflines = lines.data();
    if (data.is_gradient_fill) data.colors = stops.data();
    const auto before = scene.segments;
    const auto skippedBefore = strict ? scene.skipped : decltype(scene.skipped){};
    const auto previous = scene.snapExcluded;
    const auto crossing = scene.leaderCrossing;
    scene.snapExcluded = true;
    scene.leaderCrossing = false;
    scene.hatch(&data, frame);
    scene.snapExcluded = previous;
    scene.leaderCrossing = crossing;
    if (strict && scene.skipped != skippedBefore)
      throw std::runtime_error("Incomplete imported HATCH");
    ++scene.hatchCount;
    scene.hatchLines += scene.segments - before;
    if (!data.is_solid_fill) scene.patternLines += scene.segments - before;
  }
};
