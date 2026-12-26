#include "scene/scene.h"
#include "geometry/cad_fit.h"

// Each shared endpoint of a connected run needs only one transform.
// Keep clipping and template capture on the original per-edge path.
template <class Sample> void Scene::curveRun(const Mat &m, int n, Sample sample) {
  auto first = sample(0);
  if (capture || !activeClips.empty()) {
    for (int i = 1; i <= n; ++i) {
      auto next = sample(i);
      line(m, first.x, first.y, next.x, next.y);
      if (captureBudget.full())
        return;
      first = next;
    }
    return;
  }
  auto project = [&](auto p) {
    return ArcDirections::Point{m.a * p.x + m.c * p.y + m.x, m.b * p.x + m.d * p.y + m.y};
  };
  auto valid = [](auto p) { return std::abs(p.x) <= 1e15 && std::abs(p.y) <= 1e15; };
  auto include = [&](auto p) {
    minx = std::min(minx, p.x);
    miny = std::min(miny, p.y);
    maxx = std::max(maxx, p.x);
    maxy = std::max(maxy, p.y);
  };
  const uint32_t color = materials.pack(
      ink | (snapExcluded ? (leaderCrossing ? 0x4000000u : 0x2000000u) : 0u));
  auto prev = project(first);
  bool ok = valid(prev), included = false;
  for (int i = 1; i <= n; ++i) {
    auto next = project(sample(i));
    bool good = valid(next);
    if (ok && good) {
      if (!included) {
        if (!segments) {
          minx = maxx = prev.x;
          miny = maxy = prev.y;
        } else
          include(prev);
      }
      include(next);
      ++order;
      if (included)
        packedLines.extend(next.x, next.y);
      else
        packedLines.push({{prev.x, prev.y, next.x, next.y}, color, order});
      ++segments;
      included = true;
    } else {
      ++skipped["invalid_coordinates"];
      included = false;
    }
    prev = next;
    ok = good;
  }
}
void Scene::arc(Mat m, double x, double y, double r, double a, double sweep, int minimum) {
  if (!std::isfinite(r) || !std::isfinite(a) || !std::isfinite(sweep) || r < 0 || !std::isfinite(x) ||
      !std::isfinite(y)) {
    skipped["invalid_arc"]++;
    return;
  }
  snap(m, x, y, 2, 0, r == 0);
  // Every point on a zero-radius arc coincides with its center.
  if (r == 0) {
    notices["zero_radius_arc"]++;
    return;
  }
  recordCurve(m, {{x, y, 0}, {r, 0, 0}, {0, r, 0}, a, sweep});
  bool circle = std::abs(std::abs(sweep) - 2 * M_PI) < 1e-8;
  if (!circle) {
    snap(m, x + r * cos(a), y + r * sin(a), 0);
    snap(m, x + r * cos(a + sweep), y + r * sin(a + sweep), 0);
    snap(m, x + r * cos(a + sweep / 2), y + r * sin(a + sweep / 2), 1);
  }
  if (circle)
    for (int i = 0; i < 4; i++)
      snap(m, x + r * cos(i * M_PI / 2), y + r * sin(i * M_PI / 2), 3);
  const geo::ArcSamples samples(a, sweep, minimum);
  const int n = samples.segments();
  // Reuse adjacent endpoints and the exact 2-degree unit circle samples.
  static const auto unit = [] {
    std::array<std::pair<double, double>, 181> samples{};
    for (int i = 0; i <= 180; ++i) {
      double t = 2 * M_PI * i / 180;
      samples[i] = {cos(t), sin(t)};
    }
    return samples;
  }();
  const bool standard = n == 180 && a == 0 && sweep == 2 * M_PI;
  const auto *cached = standard ? nullptr : directions.lookup(a, sweep, n);
  curveRun(m, n, [&](int i) -> ArcDirections::Point {
    if (!i)
      return {x + r * cos(a), y + r * sin(a)};
    if (standard)
      return {x + r * unit[i].first, y + r * unit[i].second};
    if (cached)
      return {x + r * cached[i - 1].x, y + r * cached[i - 1].y};
    const double z = samples.angle(i);
    return {x + r * cos(z), y + r * sin(z)};
  });
}

void Scene::drawSpline(Dwg_Object *o, Mat m) {
  auto e = o->tio.entity;
  auto replayCurve = [&](const NestedSpline::Samples &mesh) {
    for (size_t j = 0; j < mesh.count; j++)
      curveRun(m, 32, [&](int i) { return mesh.spans[j][i]; });
  };
  const bool nested = stack.size() > 2 && !capture;
  if (nested)
    if (auto mesh = nestedSpline.find(o)) {
      replayCurve(*mesh);
      return;
    }
  auto p = e->tio.SPLINE;
  int degree = p->degree;
  std::vector<double> knots;
  std::vector<SplinePoint> cp;
  if (p->ctrl_pts && p->knots && p->num_ctrl_pts > degree && degree > 0 && degree <= 15 &&
      p->num_knots == p->num_ctrl_pts + degree + 1 && p->num_ctrl_pts < 100000) {
    knots.assign(p->knots, p->knots + p->num_knots);
    for (unsigned i = 0; i < p->num_ctrl_pts; i++)
      cp.push_back({p->ctrl_pts[i].x, p->ctrl_pts[i].y, p->weighted ? p->ctrl_pts[i].w : 1});
  } else if (p->fit_pts) {
    std::vector<SplinePoint> fit;
    for (unsigned i = 0; i < p->num_fit_pts; i++)
      fit.push_back({p->fit_pts[i].x, p->fit_pts[i].y, 1});
    SplinePoint start{p->beg_tan_vec.x, p->beg_tan_vec.y}, end{p->end_tan_vec.x, p->end_tan_vec.y};
    if (!cadFit(fit, [&](auto a, auto b) { line(m, a.x, a.y, b.x, b.y); }, &start, &end))
      skipped["SPLINE_invalid_fit"]++;
    return;
  } else {
    skipped["SPLINE_invalid"]++;
    return;
  }
  if (!std::all_of(cp.begin(), cp.end(), [](auto p) {
        return std::isfinite(p.x) && std::isfinite(p.y) && std::isfinite(p.w) && p.w > 0;
      })) {
    skipped["SPLINE_invalid_control"]++;
    return;
  }
  if (!std::is_sorted(knots.begin(), knots.end()) ||
      !std::all_of(knots.begin(), knots.end(), [](double v) { return std::isfinite(v); })) {
    skipped["SPLINE_invalid_knots"]++;
    return;
  }
  auto sample = [&](size_t j, int i) {
    double a = knots[j], b = knots[j + 1];
    return splineAt(i ? a + (b - a) * i / 32 : a, degree, knots, cp, int(j));
  };
  if (nested && nestedSpline.repeated(o->index)) {
    const size_t budget = std::min<size_t>(4 * 1024 * 1024, templateBudget / 32);
    if (auto mesh = nestedSpline.prepare(o, budget, degree, cp.size(), knots, sample)) {
      replayCurve(*mesh);
      return;
    }
  }
  for (size_t j = degree; j < cp.size(); j++)
    if (knots[j + 1] > knots[j])
      curveRun(m, 32, [&](int i) { return sample(j, i); });
}

void Scene::drawEllipse(Dwg_Entity_ELLIPSE *p, Mat m) {
  snap(m, p->center.x, p->center.y, 2, p->center.z);
  if (!validExtrusion(p->extrusion)) {
    skipped["ELLIPSE_invalid_extrusion"]++;
    return;
  }
  const double start = p->start_angle;
  double sweep = p->end_angle - start;
  if (sweep <= 0)
    sweep += 2 * M_PI;
  const auto normal = normalized({p->extrusion.x, p->extrusion.y, p->extrusion.z});
  const auto minor = cross(normal, {p->sm_axis.x, p->sm_axis.y, p->sm_axis.z});
  SnapCurve ellipse{{p->center.x, p->center.y, p->center.z},
                    {p->sm_axis.x, p->sm_axis.y, p->sm_axis.z},
                    {minor.x * p->axis_ratio, minor.y * p->axis_ratio, minor.z * p->axis_ratio},
                    start,
                    sweep};
  if (sweep > 0)
    recordCurve(m, ellipse);
  // curveRun consumes XY only. For a tilted insert, first project the full
  // axes as for snapping, then send world XY through normal clips and bounds.
  if (xyDependsOnZ(m)) {
    ellipse = ellipse.transformed(m);
    m = {};
  }
  // Malformed ellipse intervals can remain negative after one wrap.
  // Preserve the original single chord for those intervals.
  const geo::ArcSamples samples(start, sweep, 1, sweep < 0 ? 1 : 512);
  if (!depths.empty()) {
    const auto world = ellipse.transformed(m);
    auto point = [&](double t) {
      const auto xy = world.at(t);
      return CadVector{xy.x, xy.y, world.center.z + world.cosine.z * cos(t) + world.sine.z * sin(t)};
    };
    auto prev = point(samples.angle(0));
    for (int i = 1; i <= samples.segments(); ++i) {
      auto next = point(samples.angle(i));
      worldLine(prev, next);
      prev = next;
    }
    return;
  }
  curveRun(m, samples.segments(), [&](int i) {
    const auto point = ellipse.at(samples.angle(i));
    return ArcDirections::Point{point.x, point.y};
  });
}
void Scene::drawCircle(Dwg_Entity_CIRCLE *p, Mat m) {

  if (!validExtrusion(p->extrusion)) {
    skipped["CIRCLE_invalid_extrusion"]++;
    return;
  }
  m = projectedOcs(m, p->extrusion, p->center.z);
  arc(m, p->center.x, p->center.y, p->radius, 0, 2 * M_PI);
}
void Scene::drawArc(Dwg_Entity_ARC *p, Mat m) {

  if (!validExtrusion(p->extrusion)) {
    skipped["ARC_invalid_extrusion"]++;
    return;
  }
  m = projectedOcs(m, p->extrusion, p->center.z);
  double s = p->end_angle - p->start_angle;
  if (s <= 0)
    s += 2 * M_PI;
  arc(m, p->center.x, p->center.y, p->radius, p->start_angle, s);
}
