#pragma once

#include "geometry/cad_masks.h"
#include "scene/gpu_materials.h"

namespace cad_layers {

// Keep up to four mutually exclusive results per primitive. More independent
// masks stay on until one of their own layers changes and triggers a decode.
struct MaskGroups {
  uint32_t first = 0, second = 0;

  // Choose the same two independent groups regardless of DWG paint order.
  // Otherwise a single long segment crossing many masks can unnecessarily
  // force a rebuild for the base layer of an entire drawing.
  void prioritize(GpuMaterials& materials, uint32_t ink, const std::vector<CadMask>& masks,
                  const std::vector<size_t>& ids) {
    if (ids.size() <= 2) return;
    for (auto id : ids) {
      auto group = materials.maskGroup(ink, masks[id].dependency);
      if (!group || group == first || group == second) continue;
      if (materials.earliest(group) < materials.earliest(first)) std::swap(first, group);
      if (materials.earliest(group) < materials.earliest(second)) second = group;
    }
  }

  unsigned add(GpuMaterials& materials, uint32_t ink, const CadMask& mask) {
    const auto group = materials.maskGroup(ink, mask.dependency);
    if (!group) return 0;
    if (!first) first = group;
    if (first == group) return 1;
    if (!second) second = group;
    if (second == group) return 2;
    materials.requireDecode(group);
    return 0;
  }
};

template<class Emit>
void maskedVersions(GpuMaterials& materials, uint32_t ink, const std::vector<CadMask>& masks,
                    const std::vector<size_t>& ids, Emit emit) {
  if (ids.empty() || !materials.enabled()) {
    emit(ink, ids, true);
    return;
  }
  MaskGroups groups;
  groups.prioritize(materials, ink, masks, ids);
  std::vector<unsigned char> selectors;
  // The common single-mask case only needs the original candidate list and
  // the empty list. Avoid allocating a selector and a filtered copy for it.
  if (ids.size() == 1) {
    groups.add(materials, ink, masks[ids.front()]);
  } else {
    selectors.reserve(ids.size());
    for (auto id : ids) selectors.push_back(groups.add(materials, ink, masks[id]));
  }
  if (!groups.first) {
    emit(ink, ids, true);
    return;
  }

  const unsigned all = groups.second ? 3u : 1u;
  emit(materials.conditionalInk(ink, groups.first, groups.second, all), ids, true);
  std::vector<size_t> selected;
  for (unsigned bits = all; bits-- > 0;) {
    selected.clear();
    for (size_t j = 0; j < selectors.size(); ++j)
      if (!selectors[j] || (selectors[j] & bits)) selected.push_back(ids[j]);
    emit(materials.conditionalInk(ink, groups.first, groups.second, bits), selected, false);
  }
}

// A mask bounding box alone does not prove an occlusion. Observe the pieces
// produced by the original clipping operations, in the original paint order.
inline bool removedPart(const Edge2& edge, const std::vector<Edge2>& parts) {
  if (parts.empty()) return true;
  double x = edge.x, y = edge.y;
  for (auto part : parts) {
    if (part.x != x || part.y != y) return true;
    x = part.u;
    y = part.v;
  }
  // The final endpoint may have been interpolated with t=1.
  return (x != edge.u && x != edge.x + (edge.u - edge.x)) ||
         (y != edge.v && y != edge.y + (edge.v - edge.y));
}

inline bool removedPart(const ClipPolygon& polygon, const std::vector<ClipPolygon>& parts) {
  // Inverted polygon clipping may subdivide even when a mask only touches
  // the bounds. A subdivision with the same area has removed no interior.
  auto area = [](const ClipPolygon& p) {
    double total = 0;
    for (size_t k = 2; k < p.size(); ++k)
      total += std::abs(clipCross(p[0], p[k - 1], p[k]));
    return total;
  };
  const double before = area(polygon);
  if (before < 1e-15) return false;
  double after = 0;
  for (const auto& p : parts) after += area(p);
  return before - after > before * (16 * std::numeric_limits<double>::epsilon());
}

template<class Emit>
void maskedLine(GpuMaterials& materials, uint32_t ink, const std::vector<CadMask>& masks,
                const std::vector<size_t>& ids, const CadMaskIndex& index, Edge2 edge, Emit emit) {
  // With one mask the coverage probe already produced the exact primary
  // geometry. The only possible alternate view is the original edge.
  if (materials.ordered() && ids.size() == 1) {
    const auto parts = masks[ids.front()].clip.line(edge);
    const std::vector<size_t> none;
    maskedVersions(materials, ink, masks, removedPart(edge, parts) ? ids : none,
        [&](uint32_t color, const auto&, bool primary) {
          if (primary) {
            for (auto part : parts) emit(part, color, true);
          } else emit(edge, color, false);
        });
    return;
  }
  std::vector<size_t> covering;
  if (materials.ordered()) {
    for (auto id : ids)
      if (removedPart(edge, masks[id].clip.line(edge))) covering.push_back(id);
  }
  maskedVersions(materials, ink, masks, materials.ordered() ? covering : ids,
      [&](uint32_t color, const std::vector<size_t>& active, bool primary) {
        // Keep the unmodified clipping sequence for the reference frame.
        const auto& selected = primary ? ids : active;
        if (selected.empty()) emit(edge, color, primary);
        else for (auto part : index.lineFor(edge, selected)) emit(part, color, primary);
      });
}

template<class Emit>
void maskedTriangle(GpuMaterials& materials, uint32_t ink, const std::vector<CadMask>& masks,
                    const std::vector<size_t>& ids, const CadMaskIndex& index,
                    ClipPoint a, ClipPoint b, ClipPoint c, Emit emit) {
  auto fan = [&](const ClipPolygon& poly, uint32_t color, bool primary) {
    for (size_t k = 2; k < poly.size(); ++k) emit(poly[0], poly[k-1], poly[k], color, primary);
  };
  std::vector<size_t> covering;
  if (materials.ordered()) {
    const ClipPolygon source{a, b, c};
    if (ids.size() == 1) {
      const auto parts = masks[ids.front()].clip.fill(source);
      maskedVersions(materials, ink, masks, removedPart(source, parts) ? ids : covering,
          [&](uint32_t color, const auto&, bool primary) {
            if (primary) {
              for (const auto& part : parts) fan(part, color, true);
            } else emit(a, b, c, color, false);
          });
      return;
    }
    for (auto id : ids)
      if (removedPart(source, masks[id].clip.fill(source))) covering.push_back(id);
  }
  maskedVersions(materials, ink, masks, materials.ordered() ? covering : ids,
      [&](uint32_t color, const std::vector<size_t>& active, bool primary) {
        const auto& selected = primary ? ids : active;
        if (selected.empty()) emit(a, b, c, color, primary);
        else for (const auto& poly : index.fillFor({a, b, c}, selected)) fan(poly, color, primary);
      });
}

// Points and screen symbols only survive when every covering mask is off.
// They need one conditional material, without duplicating snap or node data.
inline bool maskedPoint(GpuMaterials& materials, uint32_t& ink, const std::vector<CadMask>& masks,
                        const CadMaskIndex& index, ClipPoint p, uint64_t order,
                        std::vector<size_t>& ids) {
  if (order >= index.lastOrder()) return true;
  if (!materials.enabled()) return !index.hides(p, order, ids);
  MaskGroups groups;
  index.candidates(p.x, p.y, p.x, p.y, order, ids);
  if (ids.empty()) return true;
  // For a point, only actual occluders can participate in its conditions.
  ids.erase(std::remove_if(ids.begin(), ids.end(), [&](size_t id) {
    return masks[id].clip.contains(p);
  }), ids.end());
  groups.prioritize(materials, ink, masks, ids);
  for (auto id : ids) {
    const auto& mask = masks[id];
    if (!groups.add(materials, ink, mask)) return false;
  }
  if (groups.first) ink = materials.conditionalInk(ink, groups.first, groups.second, 0);
  return true;
}

}  // namespace cad_layers
