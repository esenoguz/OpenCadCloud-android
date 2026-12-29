#pragma once
#include "cad_clip.h"
#include "cad_transform.h"
#include <algorithm>
#include <cmath>
#include <vector>

// A cached XY mesh has lost every local Z. Even a tiny tilt can move a point
// significantly when the block is drawn at a large elevation.
inline bool xyDependsOnZ(const Mat &m) {
  return m.e != 0 || m.f != 0;
}

// XYZ2 uses P(t) = center + cosine*cos(t) + sine*sin(t). Keeping both axes
// preserves tilted planes, mirroring and non-uniform insert scales.
struct SnapCurve {
  CadVector center, cosine, sine;
  double start, sweep;

  SnapCurve transformed(Mat m) const {
    auto origin = transform(m, center);
    m.x = m.y = m.z = 0;
    return {origin, transform(m, cosine), transform(m, sine), start, sweep};
  }

  SnapCurve normalizedXY(double cx, double cy, double scale) const {
    // The measurement client reconstructs XY from the scene origin and scale.
    // All three Z components are already in drawing units.
    return {{(center.x - cx) / scale, (center.y - cy) / scale, center.z},
            {cosine.x / scale, cosine.y / scale, cosine.z},
            {sine.x / scale, sine.y / scale, sine.z},
            start,
            sweep};
  }

  bool valid() const {
    auto validVector = [](CadVector v) {
      return std::abs(v.x) <= 1e15 && std::abs(v.y) <= 1e15 && std::abs(v.z) <= 1e15;
    };
    return validVector(center) && validVector(cosine) && validVector(sine) && std::isfinite(start) &&
           std::abs(sweep) > 0 && std::abs(sweep) <= 2 * M_PI + 1e-8;
  }

  ClipPoint at(double angle) const {
    const double u = std::cos(angle), v = std::sin(angle);
    return {center.x + cosine.x * u + sine.x * v, center.y + cosine.y * u + sine.y * v};
  }
};
static_assert(sizeof(SnapCurve) == 11 * sizeof(double));

// Work in increasing offsets from start even for clockwise polyline bulges.
// Intersect with each supporting line. Crossings outside the polygon edge may
// add redundant cuts, but adjacent visible intervals are merged below.
inline void curveCuts(const SnapCurve &curve, ClipPoint a, ClipPoint b, std::vector<double> &cuts) {
  const double dx = b.x - a.x, dy = b.y - a.y;
  const double u = dx * curve.cosine.y - dy * curve.cosine.x;
  const double v = dx * curve.sine.y - dy * curve.sine.x;
  const double radius = std::hypot(u, v);
  const double distance = dy * (curve.center.x - a.x) - dx * (curve.center.y - a.y);
  if (!(radius > 0) || std::abs(distance) > radius)
    return;
  const double phase = std::atan2(v, u);
  const double angle = std::acos(std::clamp(distance / radius, -1.0, 1.0));
  for (double root : {phase - angle, phase + angle}) {
    double offset = std::fmod(curve.sweep > 0 ? root - curve.start : curve.start - root, 2 * M_PI);
    if (offset < 0)
      offset += 2 * M_PI;
    if (offset > 0 && offset < std::abs(curve.sweep))
      cuts.push_back(offset);
  }
}

// Clip against insert boundaries during traversal and later wipeouts at export.
// No approximate tessellation points become snap candidates. If the work bound
// is exceeded, reject the optional curve instead of returning untested portions.
template <class ClipAt, class Emit>
bool visibleCurveParts(const SnapCurve &curve, size_t count, ClipAt clipAt, Emit emit) {
  if (!count) {
    emit(curve);
    return true;
  }
  constexpr size_t maxEdges = 8192, maxCuts = 1024, maxTests = 262144;
  if (count > maxEdges)
    return false;
  const double length = std::abs(curve.sweep);
  const double direction = curve.sweep < 0 ? -1 : 1;
  std::vector<double> cuts{0, length};
  size_t edges = 0;
  for (size_t i = 0; i < count; ++i) {
    const auto &polygon = clipAt(i).polygon;
    if (polygon.size() > maxEdges - edges)
      return false;
    edges += polygon.size();
    for (size_t j = 0; j < polygon.size(); ++j) {
      curveCuts(curve, polygon[j], polygon[(j + 1) % polygon.size()], cuts);
      if (cuts.size() > maxCuts)
        return false;
    }
  }
  std::sort(cuts.begin(), cuts.end());
  cuts.erase(std::unique(cuts.begin(), cuts.end()), cuts.end());
  if ((edges + count) * (cuts.size() - 1) > maxTests)
    return false;
  auto visible = [&](double offset) {
    const auto p = curve.at(curve.start + direction * offset);
    for (size_t i = 0; i < count; ++i)
      if (!clipAt(i).contains(p))
        return false;
    return true;
  };
  double begin = 0;
  auto finish = [&](double end) {
    if (end <= begin)
      return;
    SnapCurve part = curve;
    part.start += direction * begin;
    part.sweep = direction * (end - begin);
    emit(part);
  };
  for (size_t i = 1; i < cuts.size(); ++i) {
    if (!visible((cuts[i - 1] + cuts[i]) * 0.5)) {
      finish(cuts[i - 1]);
      begin = cuts[i];
    }
  }
  finish(length);
  return true;
}
