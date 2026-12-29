#pragma once
#include "cad_transform.h"
#include <algorithm>
#include <limits>
#include <vector>

// A signed coordinate in the original filter space. Keep XYZ until both
// depth planes have been applied, then pass XY to the planar clipping code.
struct ClipDepth {
  CadVector axis{}, origin{};
  double low = -std::numeric_limits<double>::infinity();
  double high = std::numeric_limits<double>::infinity();
  size_t clipLevel = 0;

  double linear(CadVector v) const { return axis.x * v.x + axis.y * v.y + axis.z * v.z; }
  double value(CadVector p) const {
    return linear({p.x - origin.x, p.y - origin.y, p.z - origin.z});
  }
  bool contains(CadVector p) const {
    const double z = value(p);
    return z >= low && z <= high;
  }

  // Inverse transpose preserves distances in filter units even when an
  // instance has been moved, mirrored or scaled since the clip was defined.
  bool place(Mat m, CadVector normal, CadVector base) {
    const CadVector a{m.a, m.b, m.g}, b{m.c, m.d, m.h}, c{m.e, m.f, m.i};
    const auto x = cross(b, c), y = cross(c, a), z = cross(a, b);
    const double det = a.x * x.x + a.y * x.y + a.z * x.z;
    const double length = std::hypot(normal.x, normal.y, normal.z);
    if (!std::isfinite(det) || !det || !std::isfinite(length) || !length || !(low <= high))
      return false;
    auto project = [&](double u, double v, double w) {
      return (normal.x * u + normal.y * v + normal.z * w) / length / det;
    };
    axis = {project(x.x, y.x, z.x), project(x.y, y.y, z.y), project(x.z, y.z, z.z)};
    origin = transform(m, base);
    return std::isfinite(value(origin));
  }

  static CadVector between(CadVector a, CadVector b, double t) {
    return {a.x + t * (b.x - a.x), a.y + t * (b.y - a.y), a.z + t * (b.z - a.z)};
  }
  bool trim(CadVector& a, CadVector& b) const {
    const double p = value(a), q = value(b);
    if (!std::isfinite(p) || !std::isfinite(q) || std::max(p, q) < low || std::min(p, q) > high)
      return false;
    if (p == q)
      return true;
    const auto start = a;
    if (p < low || p > high)
      a = between(start, b, (std::clamp(p, low, high) - p) / (q - p));
    if (q < low || q > high)
      b = between(start, b, (std::clamp(q, low, high) - p) / (q - p));
    return true;
  }

  void trim(std::vector<CadVector>& polygon) const {
    auto cut = [&](double plane, bool lower) {
      if (!std::isfinite(plane) || polygon.empty())
        return;
      std::vector<CadVector> out;
      auto a = polygon.back();
      double p = value(a);
      for (auto b : polygon) {
        double q = value(b);
        const bool keep = lower ? q >= plane : q <= plane;
        if (keep != (lower ? p >= plane : p <= plane))
          out.push_back(between(a, b, (plane - p) / (q - p)));
        if (keep)
          out.push_back(b);
        a = b;
        p = q;
      }
      polygon.swap(out);
    };
    cut(low, true);
    cut(high, false);
  }
};
