#include "geometry/insert_boundary.h"
#include <cassert>
#include <limits>

struct Point { double x, y; };

int main() {
  const double inverse[] = {0, -1, 0, 10, 1, 0, 0, -5, 0, 0, 1, 0};
  Point box[] = {{3, 2}, {1, 6}};
  const auto rotated = insertBoundary(box, 2, inverse);
  assert((rotated == std::vector<double>{0, 8, -2, 8, -4, 4, -4, 4, -2}));

  Point triangle[] = {{0, 0}, {1, 2}, {2, 0}};
  assert((insertBoundary(triangle, 3, inverse) == std::vector<double>{0, 10, -5, 8, -4, 10, -3}));
  assert(insertBoundary(box, 2, nullptr).empty());
  assert(insertBoundary(box, 1, inverse).empty());
  assert(insertBoundary(box, 513, inverse).empty());
  box[1].x = box[0].x;
  assert(insertBoundary(box, 2, inverse).empty());
  box[1].x = std::numeric_limits<double>::quiet_NaN();
  assert(insertBoundary(box, 2, inverse).empty());
}
