#pragma once
#include "cad_projection.h"
#include <optional>

struct ProxyCurve {
  CadVector center;
  CadAxes axes;
  double radius, sweep;
};

// Solve in the plane of the three local points. The oriented normal makes
// the positive sweep from first to last pass through middle, even for a
// major arc. Apply the INSERT matrix later so nonuniform scales stay exact.
inline std::optional<ProxyCurve> proxyCurve(CadVector first, CadVector middle, CadVector last,
                                            bool circle) {
  auto difference = [](CadVector a, CadVector b) -> CadVector {
    return {a.x - b.x, a.y - b.y, a.z - b.z};
  };
  auto dot = [](CadVector a, CadVector b) { return a.x*b.x + a.y*b.y + a.z*b.z; };
  auto length = [](CadVector a) { return std::hypot(std::hypot(a.x, a.y), a.z); };
  auto unit = [](CadVector a, double n) -> CadVector { return {a.x/n, a.y/n, a.z/n}; };
  const auto ab = difference(middle, first), ac = difference(last, first);
  const auto normal = cross(ab, ac);
  const double d = length(ab), e = length(ac), area = length(normal);
  if (!(d > 1e-12 && e > 1e-12 && d <= 2e15 && e <= 2e15 && area > 1e-12*d*e))
    return std::nullopt;
  const auto u = unit(ab, d), z = unit(normal, area), v = cross(z, u);
  // In this basis the perpendicular bisector of AB is x = |AB| / 2.
  const double x = d/2, y = (dot(ac, ac) - d*dot(ac, u)) / (2*dot(ac, v));
  const double radius = std::hypot(x, y);
  if (!(radius > 1e-12 && radius <= 1e15)) return std::nullopt;
  const CadVector offset{u.x*x + v.x*y, u.y*x + v.y*y, u.z*x + v.z*y};
  const CadVector center{first.x + offset.x, first.y + offset.y, first.z + offset.z};
  if (!(std::abs(center.x) <= 1e15 && std::abs(center.y) <= 1e15 && std::abs(center.z) <= 1e15))
    return std::nullopt;
  const double turn = 2 * std::acos(-1.);
  if (circle) return ProxyCurve{center, cadAxes(z), radius, turn};
  const auto start = unit(offset, -radius), tangent = cross(z, start);
  const auto end = difference(ac, offset);
  double sweep = std::atan2(dot(end, tangent), dot(end, start));
  if (sweep < 0) sweep += turn;
  if (!(sweep > 1e-12 && sweep < turn - 1e-8)) return std::nullopt;
  return ProxyCurve{center, {start, tangent, z}, radius, sweep};
}
