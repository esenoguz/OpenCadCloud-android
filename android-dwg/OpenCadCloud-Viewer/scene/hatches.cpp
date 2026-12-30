#include "scene/scene.h"
#include "geometry/hatch_pattern.h"
#include "geometry/hatch_chains.h"
#include "geometry/spline_geometry.h"

namespace {
// A retraced boundary encloses no area. It is not a separate DWG line.
// Compare exact endpoints only so even very thin islands remain visible.
bool retracedHatchEdge(const Edge2& a, const Edge2& b) {
  return a.x == b.u && a.y == b.v && a.u == b.x && a.v == b.y;
}

// Test the stored vertices before rotating the pattern. Roundoff in the
// intersections of a retraced line could otherwise produce tiny strokes.
bool flatHatchPolyline(const HatchPath& path) {
  if (path.num_segs_or_paths < 3) return false;
  const auto& first = path.polyline_paths[0].point;
  bool vertical = true, horizontal = true;
  for (unsigned i = 0; i < path.num_segs_or_paths; ++i) {
    const auto& vertex = path.polyline_paths[i];
    if (vertex.bulge != 0) return false;
    vertical = vertical && vertex.point.x == first.x;
    horizontal = horizontal && vertex.point.y == first.y;
    if (!vertical && !horizontal) return false;
  }
  return true;
}
}

void Scene::hatch(SceneHatch *p, Mat m) {
  // Hatch loops are not independent boundary entities. Drawing them with
  // FILLMODE off also expands the fitted view to include hidden hatches.
  if (!fillMode) return;
  if (!validExtrusion(p->extrusion) || p->num_paths > 10000 || p->style > 2) {
    skipped["HATCH_special"]++;
    return;
  }
  if (!p->paths) {
    // LibreDWG also zeros the path count on overflow. Require evidence
    // that decoding reached the pattern or seed fields after the loops.
    const bool decodedTail = p->pattern_type == 1 || p->pattern_type == 2 || (p->num_seeds > 0 && p->seeds);
    if (p->num_paths == 0 && p->is_solid_fill && decodedTail)
      notices["HATCH_empty_boundary"]++;
    else
      skipped["HATCH_special"]++;
    return;
  }
  struct ResetTransparency {
    uint8_t& slot;
    uint8_t saved;
    ~ResetTransparency() { slot = saved; }
  } reset{materials.hatchTransparency, materials.hatchTransparency};
  materials.hatchTransparency = p->transparency;
  m = projectedOcs(m, p->extrusion, p->elevation);
  auto emitFace = [&](double x, double y, double u, double v, double a, double b) {
    triangle(m, x, y, u, v, a, b);
  };
  double dotPitch = 0;
  auto emitEdge = [&](double x, double y, double u, double v) {
    if (!p->is_solid_fill && x == u && y == v) {
      const auto center = transform(m, {x, y, 0});
      if (visibleDepth(center)) marker(center.x, center.y, materials.pack(ink), dotPitch);
    } else {
      line(m, x, y, u, v);
    }
  };
  std::vector<Edge2> edges;
  bool hasBoundary = false;
  // A valid hatch may combine many individually bounded loops/curve samples.
  // Keep all boundary edges; the isolated decoder's adaptive memory watchdog
  // controls total working memory instead of an arbitrary aggregate edge cap.
  auto add = [&](double x, double y, double u, double v) { edges.push_back({x, y, u, v}); };
  auto curve = [&](double x, double y, double ux, double uy, double vx, double vy, double a, double sweep) {
    if (!std::isfinite(a) || !std::isfinite(sweep) || std::abs(sweep) > 2 * M_PI + 1e-6)
      throw std::runtime_error("Invalid hatch arc");
    const geo::ArcSamples samples(a, sweep, 1);
    auto pointAt = [&](unsigned index) -> geo::Point {
      const double angle = samples.angle(index);
      const double c = cos(angle), s = sin(angle);
      return {x + ux * c + vx * s, y + uy * c + vy * s};
    };
    auto previous = pointAt(0);
    for (unsigned i = 1; i <= samples.segments(); ++i) {
      const auto next = pointAt(i);
      add(previous.x, previous.y, next.x, next.y);
      previous = next;
    }
  };
  // Match the web viewer: gradients use the entity solid color; island styles
  // select external/outermost loops before polygon triangulation.
  std::vector<unsigned> paths;
  for (unsigned i = 0; i < p->num_paths; i++)
    paths.push_back(i);
  std::stable_sort(paths.begin(), paths.end(), [&](unsigned a, unsigned b) {
    auto rank = [&](unsigned i) { return (p->paths[i].flag & 8) ? 3 : (p->paths[i].flag & 1) ? 0 : (p->paths[i].flag & 16) ? 1 : 2; };
    return rank(a) < rank(b);
  });
  if (p->style == 2 && paths.size() > 1)
    paths.resize(1);
  if (p->style == 1) {
    std::vector<unsigned> outer;
    for (auto i : paths)
      if (p->paths[i].flag & 17)
        outer.push_back(i);
    if (!outer.empty())
      paths = std::move(outer);
  }
  // A text boundary subtracts from a hatch. Outside the filled area it
  // must never become an independent island via the even-odd rule.
  size_t regionEnd = 0;
  double left = INFINITY, right = -INFINITY, bottom = INFINITY, top = -INFINITY;
  for (unsigned i : paths) {
    const size_t begin = edges.size();
    auto &path = p->paths[i];
    if (path.num_segs_or_paths > 100000) {
      skipped["HATCH_invalid"]++;
      return;
    }
    if (path.flag & 2) {
      if (!path.polyline_paths)
        continue;
      if (!p->is_solid_fill && p->num_paths == 1 && flatHatchPolyline(path)) {
        notices["HATCH_zero_area"]++;
        return;
      }
      for (unsigned j = 0; j < path.num_segs_or_paths; j++) {
        auto &a = path.polyline_paths[j];
        auto &b = path.polyline_paths[(j + 1) % path.num_segs_or_paths];
        double bulge = a.bulge, x = a.point.x, y = a.point.y, u = b.point.x, v = b.point.y;
        if (std::abs(bulge) < 1e-10) {
          add(x, y, u, v);
        } else if (path.num_segs_or_paths == 2 && std::abs(bulge) < 0.02) {
          // Two-degree sampling would yield at most two segments. Keep an
          // interior point using the signed sagitta, avoiding a distant center.
          const double mx = x + ((u - x) + (v - y) * bulge) * 0.5;
          const double my = y + ((v - y) - (u - x) * bulge) * 0.5;
          add(x, y, mx, my);
          add(mx, my, u, v);
        } else {
          const auto [cx, cy] = geo::bulgeCenter({x, y}, {u, v}, bulge);
          const double radius = hypot(x - cx, y - cy);
          const double sweep = geo::bulgeSweep(bulge, [](double b) { return atan(b); });
          curve(cx, cy, radius, 0, 0, radius, atan2(y - cy, x - cx), sweep);
        }
      }
    } else {
      std::vector<size_t> starts;
      if (!path.segs)
        continue;
      for (unsigned j = 0; j < path.num_segs_or_paths; j++) {
        if (path.flag & 32) starts.push_back(edges.size());
        auto &e = path.segs[j];
        if (e.curve_type == 1)
          add(e.first_endpoint.x, e.first_endpoint.y, e.second_endpoint.x, e.second_endpoint.y);
        else if (e.curve_type == 2 || e.curve_type == 3) {
          // HATCH angles advance in the edge's own direction. A clockwise
          // boundary mirrors both parameters, including arcs crossing zero.
          double start = e.start_angle, sweep = e.end_angle - start;
          if (sweep <= 0 && sweep > -2 * M_PI)
            sweep += 2 * M_PI;
          if (!e.is_ccw) {
            start = -start;
            sweep = -sweep;
          }
          double ux = e.curve_type == 2 ? e.radius : e.endpoint.x,
                 uy = e.curve_type == 2 ? 0 : e.endpoint.y,
                 ratio = e.curve_type == 2 ? 1 : e.minor_major_ratio;
          curve(e.center.x, e.center.y, ux, uy, -uy * ratio, ux * ratio, start, sweep);
        } else if (e.curve_type == 4) {
          std::vector<SplinePoint> cp;
          std::vector<double> knots;
          int degree = e.degree;
          if (e.control_points && e.knots && e.num_control_points <= 100000 &&
              e.num_knots == e.num_control_points + degree + 1) {
            for (unsigned k = 0; k < e.num_control_points; k++)
              cp.push_back({e.control_points[k].point.x, e.control_points[k].point.y,
                            e.is_rational ? e.control_points[k].weight : 1});
            knots.assign(e.knots, e.knots + e.num_knots);
          } else if (e.fitpts && e.num_fitpts <= 128) {
            std::vector<SplinePoint> fit;
            for (unsigned k = 0; k < e.num_fitpts; k++)
              fit.push_back({e.fitpts[k].x, e.fitpts[k].y, 1});
            interpolateSpline(fit, degree, knots, cp);
          }
          if (degree < 1 || degree > 15 || cp.size() <= size_t(degree) ||
              knots.size() != cp.size() + degree + 1) {
            skipped["HATCH_invalid_spline"]++;
            return;
          }
          // The first knot is outside the active de Boor intervals. Some clamped
          // boundaries store a positive subnormal there before repeated zeros.
          const bool clampStart =
              !e.is_periodic && knots.front() > 0 && std::fpclassify(knots.front()) == FP_SUBNORMAL &&
              std::all_of(knots.begin() + 1, knots.begin() + degree + 1, [](double t) { return t == 0; }) &&
              knots[degree + 1] > 0;
          if (clampStart)
            knots.front() = 0;
          // Repeated end knots can differ by one representable value after rounding.
          // Keep the active interval intact and repair only an out-of-order tail.
          const auto endKnot = knots.begin() + cp.size();
          const double endValue = *endKnot;
          const bool clampEnd = !e.is_periodic && std::isfinite(endValue) &&
                                endValue > knots[cp.size() - 1] && !std::is_sorted(endKnot, knots.end()) &&
                                std::all_of(endKnot + 1, knots.end(), [endValue](double t) {
                                  return std::isfinite(t) && std::nextafter(t, endValue) == endValue;
                                });
          if (clampEnd)
            std::fill(endKnot + 1, knots.end(), endValue);
          const auto validPoint = [](SplinePoint v) {
            return std::isfinite(v.x) && std::isfinite(v.y) && std::isfinite(v.w) && v.w > 0;
          };
          if (!std::is_sorted(knots.begin(), knots.end()) ||
              !std::all_of(knots.begin(), knots.end(), [](double v) { return std::isfinite(v); }) ||
              !std::all_of(cp.begin(), cp.end(), validPoint)) {
            skipped["HATCH_invalid_spline"]++;
            return;
          }
          if (clampStart)
            notices["HATCH_spline_start_normalized"]++;
          if (clampEnd)
            notices["HATCH_spline_end_normalized"]++;
          for (size_t k = degree; k < cp.size(); k++) {
            double a = knots[k], b = knots[k + 1];
            if (b <= a)
              continue;
            auto prev = splineAt(a, degree, knots, cp);
            for (int n = 1; n <= 32; n++) {
              auto next = splineAt(a + (b - a) * n / 32, degree, knots, cp);
              add(prev.x, prev.y, next.x, next.y);
              prev = next;
            }
          }
        } else {
          skipped["HATCH_unknown_boundary"]++;
          return;
        }
      }
      if (!starts.empty()) {
        size_t isolated = 0;
        if (starts.size() == 2 && path.segs[0].curve_type == 1 && path.segs[1].curve_type == 1 &&
            retracedHatchEdge(edges[starts.front()], edges.back())) {
          hasBoundary = true;
          edges.resize(starts.front());
          notices["HATCH_retraced_line"]++;
          continue;
        }
        // A single patterned path can include disconnected straight
        // boundaries. As in Android 1.1.0, intersect the stored
        // segments in pairs per pattern row without adding closing chords.
        const bool rawPattern = !p->is_solid_fill && p->num_paths == 1 &&
            starts.size() > 1 && edges.size() == starts.size() &&
            std::all_of(path.segs, path.segs + path.num_segs_or_paths,
                        [](const auto& segment) { return segment.curve_type == 1; });
        if (!closeHatchChains(edges, starts, &isolated, rawPattern)) {
          skipped["HATCH_ambiguous_chain"]++;
          return;
        }
        if (rawPattern && isolated) {
          notices["HATCH_open_pattern"]++;
          if (isolated != starts.size()) notices["HATCH_isolated_line"] += isolated;
          continue;
        }
        if (isolated) {
          hasBoundary = true;
          notices["HATCH_isolated_line"] += isolated;
        }
      }
    }
    if (path.flag & 8) {
      if (!regionEnd) {
        regionEnd = begin;
        for (size_t j = 0; j < begin; ++j) {
          const auto& e = edges[j];
          left = std::min({left, e.x, e.u}); right = std::max({right, e.x, e.u});
          bottom = std::min({bottom, e.y, e.v}); top = std::max({top, e.y, e.v});
        }
      }
      bool outsideLeft = true, outsideRight = true, above = true, below = true;
      for (size_t j = begin; j < edges.size(); ++j) {
        const auto& e = edges[j];
        outsideLeft &= e.x < left && e.u < left;
        outsideRight &= e.x > right && e.u > right;
        above &= e.y > top && e.v > top;
        below &= e.y < bottom && e.v < bottom;
      }
      if (outsideLeft || outsideRight || above || below) edges.resize(begin);
    }
  }
  if (edges.empty()) {
    if (hasBoundary) {
      notices["HATCH_zero_area"]++;
      return;
    }
    skipped["HATCH_no_area"]++;
    return;
  }
  if (p->is_solid_fill) {
    fillPolygon(edges, emitFace);
    for (auto e : edges)
      emitEdge(e.x, e.y, e.u, e.v);
    return;
  }
  if (!p->deflines || p->num_deflines > 128) {
    skipped["HATCH_pattern"]++;
    return;
  }
  if (p->preflightPattern) {
    // Share a bounded count across every definition and charge failed
    // attempts too. A rejected pattern must never leave partial geometry.
    const size_t allowed = std::min<size_t>(1000000, densePatternWorkLeft);
    size_t left = allowed;
    const char* failure = nullptr;
    for (unsigned i = 0; i < p->num_deflines && !failure; ++i)
      cadHatchPattern(edges, p->deflines[i], [](double,double,double,double){},
                      [&](const char* reason){ failure = reason; }, &left);
    densePatternWorkLeft -= allowed - left;
    if (failure) {
      ++skipped[failure];
      return;
    }
  }
  if (p->backgroundRgb <= 0xffffff) {
    const auto patternInk = ink;
    ink = p->backgroundRgb;
    fillPolygon(edges, emitFace);
    ink = patternInk;
  }
  for (unsigned i = 0; i < p->num_deflines; i++) {
    const auto& def = p->deflines[i];
    double period = 0;
    unsigned dots = 0;
    for (unsigned j = 0; j < def.num_dashes && def.dashes; ++j) {
      period += std::abs(def.dashes[j]);
      if (def.dashes[j] == 0) ++dots;
    }
    const double spacing = std::cos(def.angle)*def.offset.y - std::sin(def.angle)*def.offset.x;
    const double area = std::abs((m.a*m.d - m.b*m.c) * spacing * period);
    dotPitch = dots && std::isfinite(area) && area > 0 ? std::sqrt(area / dots) : 0;
    cadHatchPattern(edges, def, emitEdge,
                    [&](const char *reason) { skipped[reason]++; });
  }
}
