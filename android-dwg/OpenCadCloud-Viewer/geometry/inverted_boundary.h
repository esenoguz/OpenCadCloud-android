#pragma once

#include "insert_boundary.h"
#include <array>
#include <cstring>
extern "C" {
#include "dwg.h"
}

namespace cad_inverted_clip {

// A second section named ..._COMPARE contains the expanded legacy outline.
// Compare the complete name in either DWG text encoding, never a prefix.
inline bool isBoundaryTag(const Dwg_Resbuf& item) {
  constexpr char name[] = "ACAD_INVERTEDCLIP_ROUNDTRIP";
  constexpr size_t length = sizeof(name) - 1;
  if (item.type != 102)
    return false;
  const auto& text = item.value.str;
  if (text.size != length)
    return false;
  if (!text.is_tu)
    return text.u.data && std::memcmp(text.u.data, name, length) == 0;
  if (!text.u.wdata)
    return false;
  for (size_t i = 0; i < length; ++i)
    if (text.u.wdata[i] != name[i])
      return false;
  return true;
}

inline std::vector<double> readBoundary(const Dwg_Object_XRECORD& record, const double* inverse) {
  if (!inverse || record.num_xdata > 65536)
    return {};
  struct Point { double x, y; };
  std::vector<Point> points;
  bool active = false;
  double elevation = 0;
  unsigned remaining = record.num_xdata;
  for (auto* item = record.xdata; item; item = item->nextrb) {
    if (!remaining--)
      return {};
    if (item->type == 102) {
      if (active)
        break;
      active = isBoundaryTag(*item);
    } else if (active) {
      if (item->type != 10 || points.size() >= 512)
        return {};
      const auto& p = item->value.pt;
      if (points.empty())
        elevation = p[2];
      if (p[2] != elevation || !std::isfinite(elevation))
        return {};
      points.push_back({p[0], p[1]});
    }
  }
  // XRECORD vertices carry an elevation. Fold its contribution into the
  // translation before the common rectangle and polygon conversion.
  std::array<double, 8> matrix;
  std::memcpy(matrix.data(), inverse, sizeof(matrix));
  matrix[3] += matrix[2] * elevation;
  matrix[7] += matrix[6] * elevation;
  auto values = insertBoundary(points.data(), static_cast<unsigned>(points.size()), matrix.data());
  if (!values.empty())
    values.front() = 1.0;
  return values;
}

} // namespace cad_inverted_clip

inline std::vector<double> invertedBoundary(Dwg_Data* dwg, Dwg_Object* filterObject) {
  if (!dwg || !filterObject || filterObject->fixedtype != DWG_TYPE_SPATIAL_FILTER ||
      !filterObject->tio.object)
    return {};
  const auto filter = filterObject->tio.object->tio.SPATIAL_FILTER;
  const auto extension = filterObject->tio.object->xdicobjhandle;
  if (!filter || !filter->display_boundary_on || !extension)
    return {};
  const auto handle = dwg_find_dicthandle(dwg, extension, "ACAD_XREC_ROUNDTRIP");
  const auto object = handle ? dwg_ref_object(dwg, handle) : nullptr;
  if (!object || object->fixedtype != DWG_TYPE_XRECORD || !object->tio.object)
    return {};
  const auto record = object->tio.object->tio.XRECORD;
  if (!record)
    return {};
  return cad_inverted_clip::readBoundary(*record, filter->inverse_transform);
}
