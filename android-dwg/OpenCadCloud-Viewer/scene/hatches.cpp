#include "scene/scene.h"
#include "geometry/hatch_pattern.h"
#include "geometry/spline_geometry.h"

void Scene::hatch(Dwg_Entity_HATCH *p, Mat m) {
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
  m = projectedOcs(m, p->extrusion, p->elevation);
  auto emitFace = [&](double x, double y, double u, double v, double a, double b) {
    triangle(m, x, y, u, v, a, b);
  };
  auto emitEdge = [&](double x, double y, double u, double v) { line(m, x, y, u, v); };
  const bool nested = stack.size() > 2;
  if (nested)
    if (auto mesh = hatchReuse.find(p)) {
      mesh->replay(emitFace, emitEdge);
      return;
    }
  std::vector<Edge2> edges;
  // A valid hatch may combine many individually bounded loops/curve samples.
  // Keep all boundary edges; the isolated decoder's adaptive memory watchdog
  // controls total working memory instead of an arbitrary aggregate edge cap.
  auto add = [&](double x, double y, double u, double v) { edges.push_back({x, y, u, v}); };
  auto curve = [&](double x, double y, double ux, double uy, double vx, double vy, double a, double sweep) {
    if (!std::isfinite(a) || !std::isfinite(sweep) || std::abs(sweep) > 2 * M_PI + 1e-6)
      throw std::runtime_error("Invalid hatch arc");
    const geo::ArcSamples samples(a, sweep, 1);
    for (unsigned i = 0; i < samples.segments(); ++i) {
      const double t = samples.angle(i), z = samples.angle(i + 1);
      add(x + ux * cos(t) + vx * sin(t), y + uy * cos(t) + vy * sin(t), x + ux * cos(z) + vx * sin(z),
          y + uy * cos(z) + vy * sin(z));
    }
  };
  // Match the web viewer: gradients use the entity solid color; island styles
  // select external/outermost loops before polygon triangulation.
  std::vector<unsigned> paths;
  for (unsigned i = 0; i < p->num_paths; i++)
    paths.push_back(i);
  std::stable_sort(paths.begin(), paths.end(), [&](unsigned a, unsigned b) {
    auto rank = [&](unsigned i) { return (p->paths[i].flag & 1) ? 0 : (p->paths[i].flag & 16) ? 1 : 2; };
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
  for (unsigned i : paths) {
    auto &path = p->paths[i];
    if (path.num_segs_or_paths > 100000) {
      skipped["HATCH_invalid"]++;
      return;
    }
    if (path.flag & 2) {
      if (!path.polyline_paths)
        continue;
      for (unsigned j = 0; j < path.num_segs_or_paths; j++) {
        auto &a = path.polyline_paths[j];
        auto &b = path.polyline_paths[(j + 1) % path.num_segs_or_paths];
        double bulge = a.bulge, x = a.point.x, y = a.point.y, u = b.point.x, v = b.point.y;
        if (std::abs(bulge) < 1e-10) {
          add(x, y, u, v);
        } else {
          const auto [cx, cy] = geo::bulgeCenter({x, y}, {u, v}, bulge);
          const double radius = hypot(x - cx, y - cy);
          const double sweep = geo::bulgeSweep(bulge, [](double b) { return atan(b); });
          curve(cx, cy, radius, 0, 0, radius, atan2(y - cy, x - cx), sweep);
        }
      }
    } else {
      if (!path.segs)
        continue;
      for (unsigned j = 0; j < path.num_segs_or_paths; j++) {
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
    }
  }
  if (edges.empty())
    return;
  HatchReuse::Builder builder(hatchReuse, p, nested ? templateBudget / 8 : 0);
  if (p->is_solid_fill) {
    fillPolygon(edges, [&](double x, double y, double u, double v, double a, double b) {
      builder.face({x, y, u, v, a, b});
      emitFace(x, y, u, v, a, b);
    });
    for (auto e : edges) {
      builder.edge(e);
      emitEdge(e.x, e.y, e.u, e.v);
    }
    builder.finish();
    return;
  }
  if (!p->deflines || p->num_deflines > 128) {
    skipped["HATCH_pattern"]++;
    return;
  }
  for (unsigned i = 0; i < p->num_deflines; i++)
    cadHatchPattern(
        edges, p->deflines[i],
        [&](double x, double y, double u, double v) {
          builder.edge({x, y, u, v});
          emitEdge(x, y, u, v);
        },
        [&](const char *reason) {
          builder.cancel();
          skipped[reason]++;
        });
  builder.finish();
}
