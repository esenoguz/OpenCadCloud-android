#include "scene/scene.h"
#include "geometry/polyline_width.h"
#include "geometry/snap_geometry.h"

// Called only for final visible pieces. Do not retest an inverted boundary
// here, since its edge belongs to the excluded polygon.
void Scene::recordCutHeight(CadVector a, CadVector b, double x, double y) {
  if ((x == a.x && y == a.y) || (x == b.x && y == b.y)) return;
  const double dx = b.x - a.x, dy = b.y - a.y;
  if (dx == 0 && dy == 0) return;
  const double t = std::abs(dx) >= std::abs(dy) ? (x - a.x) / dx : (y - a.y) / dy;
  const double z = a.z + t * (b.z - a.z);
  if (!(t > 0 && t < 1) || !std::isfinite(z)) return;
  if (supplementalSnaps >= recoveredLimit) {
    ++droppedSnaps;
    return;
  }
  const int kind = int(materials.snapMaterial(ink) << 3) | cutHeightKind;
  snaps.push_back({x, y, kind, true, order, z});
  ++supplementalSnaps;
}

void Scene::straight3(Mat m, ScenePoint3 a, ScenePoint3 b) {
  auto u = transform(m, {a.x, a.y, a.z}), v = transform(m, {b.x, b.y, b.z});
  worldLine(u, v, true);
  snap({}, u.x, u.y, 0, u.z);
  snap({}, v.x, v.y, 0, v.z);
  snap({}, (u.x + v.x) / 2, (u.y + v.y) / 2, 1, (u.z + v.z) / 2);
}
void Scene::edge(Mat m, double x, double y, double u, double v, double bulge) {
  if (!std::isfinite(bulge)) {
    skipped["invalid_bulge"]++;
    return;
  }
  if (std::abs(bulge) <= geo::straightBulge || hypot(u - x, v - y) < 1e-12) {
    straight(m, x, y, u, v);
    return;
  }
  const double sweep = geo::bulgeSweep(bulge, [](double b) { return atan(b); });
  const auto [cx, cy] = geo::bulgeCenter({x, y}, {u, v}, bulge);
  const CurveInk chords(*this);
  if (std::abs(sweep) < geo::angularStep) {
    // Parameter zero starts at the exact input vertex. Keep both DWG ends
    // and the analytic arc for picking even below the usual sampling step.
    const double dx = x - cx, dy = y - cy;
    snap(m, cx, cy, 2);
    snap(m, x, y, 0);
    snap(m, u, v, 0);
    recordCurve(m, {{cx, cy, 0}, {dx, dy, 0}, {-dy, dx, 0}, 0, sweep});
    const unsigned count = geo::ArcSamples(0, sweep, 16).segments();
    geo::Point prev{x, y};
    for (unsigned i = 1; i <= count && !captureBudget.full(); ++i) {
      const auto next = i == count ? geo::Point{u, v}
          : geo::shallowPoint({x, y}, {cx, cy}, sweep * i / count);
      line(m, prev.x, prev.y, next.x, next.y);
      prev = next;
    }
    return;
  }
  arc(m, cx, cy, hypot(x - cx, y - cy), atan2(y - cy, x - cx), sweep, 16);
}
void Scene::polyCenter(Mat m, ScenePolyline *p) {
  double x, y;
  if ((p->flag & 512) &&
      cadPolylineCenter(
          p->num_points, [&](size_t i) { return p->points[i]; },
          [&](size_t i) { return p->bulges && i < p->num_bulges ? p->bulges[i] : 0; }, x, y))
    snap(m, x, y, 6);
}
void Scene::drawLightPolyline(ScenePolyline *p, Mat m) {

  auto normal = p->extrusion;
  if (!(p->flag & 1))
    normal = {0, 0, 1};
  if (!validExtrusion(normal)) {
    skipped["LWPOLYLINE_invalid_extrusion"]++;
    return;
  }
  m = projectedOcs(m, normal, p->elevation);
  if (!p->points || p->num_points > 4000000) {
    skipped["invalid_polyline"]++;
    return;
  }
  polyCenter(m, p);
  const bool hasWidths = (p->widths && p->num_widths) || ((p->flag & 4) && p->const_width != 0);
  const uint32_t originalInk = ink;
  const double determinant = m.a * m.d - m.b * m.c;
  polyline_width::Strip strip;
  auto outline = [&](geo::Point a, geo::Point b) {
    if (a.x == b.x && a.y == b.y) return;
    const bool previous = snapExcluded;
    snapExcluded = true;
    line(m, a.x, a.y, b.x, b.y);
    snapExcluded = previous;
  };
  auto faces = [&] { return capture ? capture->fills.size() : fills.size(); };
  auto fill = [&](geo::Point a, geo::Point b, geo::Point c) {
    // The final fill pass also rejects projected degenerate faces. Keep the
    // ordinary visible line when a strip is edge-on or too small to survive.
    if (std::abs(geo::signedArea2(a, b, c) * determinant) >= 1e-15)
      triangle(m, a.x, a.y, b.x, b.y, c.x, c.y);
  };
  for (unsigned i = 0; i < p->num_points && !captureBudget.full(); i++) {
    unsigned j = i + 1;
    if (j == p->num_points) {
      if (!(p->flag & 512))
        break;
      j = 0;
    }
    const auto a = p->points[i], b = p->points[j];
    const double bulge = p->bulges && i < p->num_bulges ? p->bulges[i] : 0;
    if (hasWidths) {
      const auto width = polyline_width::widthAt(*p, i);
      if (!width.valid())
        skipped["invalid_polyline_width"]++;
      if (fillMode) {
        const auto before = faces();
        strip.edge({a.x, a.y}, {b.x, b.y}, bulge, width, fill);
        if (faces() != before) ink = polyline_width::centrelineInk(originalInk);
      } else {
        strip.edge({a.x, a.y}, {b.x, b.y}, bulge, width, outline);
        if (width.valid() && (width.start > 0 || width.end > 0))
          ink = polyline_width::centrelineInk(originalInk);
      }
    }
    // The original edge supplies endpoint, midpoint, curve and intersection snaps.
    edge(m, a.x, a.y, b.x, b.y, bulge);
    ink = originalInk;
  }
  if (hasWidths && !captureBudget.full()) {
    if (!fillMode) strip.finishOutline(p->flag & 512, outline);
    else if (p->flag & 512) strip.close(fill);
  }
}
