#include "geometry/inverted_boundary.h"
#include <cassert>
#include <limits>

int main() {
  using cad_inverted_clip::readBoundary;
  const double inverse[] = {1, 0, 0, -200, 0, 1, 0, -200, 0, 0, 1, 0};
  char tag[] = "ACAD_INVERTEDCLIP_ROUNDTRIP";
  char comparison[] = "ACAD_INVERTEDCLIP_ROUNDTRIP_COMPARE";
  Dwg_Resbuf entries[5]{};
  for (int i = 0; i < 4; ++i)
    entries[i].nextrb = &entries[i + 1];
  entries[0].type = entries[3].type = 102;
  entries[0].value.str.size = sizeof(tag) - 1;
  entries[0].value.str.u.data = tag;
  entries[3].value.str.size = sizeof(comparison) - 1;
  entries[3].value.str.u.data = comparison;
  entries[1].type = entries[2].type = entries[4].type = 10;
  entries[1].value.pt[0] = 220;
  entries[1].value.pt[1] = 230;
  entries[2].value.pt[0] = 270;
  entries[2].value.pt[1] = 280;

  Dwg_Object_XRECORD record{};
  record.xdata = entries;
  record.num_xdata = 5;
  const std::vector<double> excluded{1, 20, 30, 70, 30, 70, 80, 20, 80};
  assert(readBoundary(record, inverse) == excluded);
  record.xdata = entries + 3;
  assert(readBoundary(record, inverse).empty());
  record.xdata = entries;

  DWGCHAR wide[sizeof(tag)]{};
  for (size_t i = 0; i < sizeof(tag); ++i)
    wide[i] = tag[i];
  entries[0].value.str.is_tu = 1;
  entries[0].value.str.u.wdata = wide;
  assert(readBoundary(record, inverse) == excluded);
  assert(readBoundary(record, nullptr).empty());
  record.num_xdata = 2;
  assert(readBoundary(record, inverse).empty());
  record.num_xdata = 5;
  entries[2].value.pt[2] = 1;
  assert(readBoundary(record, inverse).empty());
  entries[2].value.pt[2] = 0;
  entries[2].value.pt[1] = std::numeric_limits<double>::infinity();
  assert(readBoundary(record, inverse).empty());
}
