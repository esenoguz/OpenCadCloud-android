#pragma once
#include "snap_curve.h"

// Bisect distance along the transformed XYZ curve. The constant |sweep|
// factor cancels when integrating over fractions of either sweep direction.
inline double curveMidpointAngle(const SnapCurve &curve) {
  const auto a = curve.cosine, b = curve.sine;
  const auto dot = [](CadVector u, CadVector v) { return u.x*v.x + u.y*v.y + u.z*v.z; };
  const double aa = dot(a,a), bb = dot(b,b), ab = dot(a,b);
  const double scale = std::max(aa, bb);
  if (!(scale > 0) || !std::isfinite(scale)) return NAN;
  if (std::abs(aa - bb) + std::abs(ab) <= 1e-14 * scale)
    return curve.start + curve.sweep * .5;

  auto speed = [&](double f) {
    const double t = curve.start + curve.sweep * f;
    const double c = std::cos(t), s = std::sin(t);
    const CadVector v{b.x*c - a.x*s, b.y*c - a.y*s, b.z*c - a.z*s};
    return std::sqrt(dot(v,v));
  };
  // Eight-point Gauss-Legendre rule. Refine sharp turns on eccentric
  // ellipses, limiting total work even for nearly collapsed inserts.
  int budget = 384;
  auto integrate = [&](double lo, double hi) -> double {
    if (--budget < 0) return NAN;
    constexpr double x[] = {.1834346424956498, .5255324099163290, .7966664774136267, .9602898564975363};
    constexpr double w[] = {.3626837833783620, .3137066458778873, .2223810344533745, .1012285362903763};
    const double mid = (lo + hi) * .5, half = (hi - lo) * .5;
    double sum = 0;
    for (int i = 0; i < 4; ++i)
      sum += w[i] * (speed(mid - half*x[i]) + speed(mid + half*x[i]));
    return half * sum;
  };
  auto refine = [&](auto &self, double lo, double hi, double whole, int depth) -> double {
    if (!std::isfinite(whole) || depth > 18) return NAN;
    const double mid = (lo + hi) * .5;
    const double left = integrate(lo, mid), right = integrate(mid, hi);
    if (std::abs(left + right - whole) <= 1e-12 * std::sqrt(scale)) return left + right;
    return self(self, lo, mid, left, depth+1) + self(self, mid, hi, right, depth+1);
  };
  auto length = [&](double end) { return refine(refine, 0, end, integrate(0, end), 0); };
  const double target = length(1) * .5;
  if (!(target > 0)) return NAN;
  double lo = 0, hi = 1, f = .5;
  for (int i = 0; i < 44; ++i) {
    const double error = length(f) - target;
    if (!std::isfinite(error)) return NAN;
    if (std::abs(error) <= 1e-11 * target) return curve.start + curve.sweep * f;
    if (error < 0) lo = f;
    else hi = f;
    const double slope = speed(f);
    const double next = slope > 0 ? f - error / slope : lo;
    f = next > lo && next < hi ? next : (lo + hi) * .5;
  }
  return NAN;
}
