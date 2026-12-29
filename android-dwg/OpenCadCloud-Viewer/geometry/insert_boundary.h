#pragma once

#include <cmath>
#include <vector>

// Convert the stored boundary to block coordinates. The insertion (including
// any enclosing blocks) will place these points in the scene on each replay.
template <class Point>
std::vector<double> insertBoundary(const Point* points, unsigned count, const double* inverse) {
  if (!points || !inverse || count < 2 || count > 512)
    return {};
  std::vector<double> values{0.0}; // Same non-inverted polygon format as EngineHost::clip.
  values.reserve(1 + 2 * (count == 2 ? 4 : count));
  auto append = [&](double x, double y) {
    for (int row : {0, 4}) {
      const double v = inverse[row] * x + inverse[row + 1] * y + inverse[row + 3];
      if (!(std::abs(v) <= 1e15))
        return false;
      values.push_back(v);
    }
    return true;
  };
  if (count == 2) {
    // Complete the rectangle before rotating it into block coordinates.
    const auto& a = points[0];
    const auto& b = points[1];
    if (a.x == b.x || a.y == b.y || !append(a.x, a.y) || !append(b.x, a.y) ||
        !append(b.x, b.y) || !append(a.x, b.y))
      return {};
  } else {
    for (unsigned i = 0; i < count; ++i)
      if (!append(points[i].x, points[i].y))
        return {};
  }
  return values;
}
