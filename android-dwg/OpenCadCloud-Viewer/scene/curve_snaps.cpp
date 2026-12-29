#include "scene/scene.h"
#include "geometry/curve_midpoint.h"
#include "scene/conditional_masks.h"

// Along an ellipse every affine depth is itself a sinusoid. Put depth on
// the Y axis to reuse the exact horizontal-line roots for either sweep sign.
template <class Emit>
static bool visibleDepthParts(const SnapCurve &curve, const std::vector<ClipDepth> &depths, Emit emit) {
  if (depths.empty()) {
    emit(curve);
    return true;
  }
  // Each slab contributes at most four cuts. Bound the midpoint tests for
  // deeply nested inserts without recursively splitting each fragment.
  if (depths.size() > 128)
    return false;
  const double direction = curve.sweep < 0 ? -1 : 1;
  std::vector<double> cuts{0, std::abs(curve.sweep)};
  for (const auto &depth : depths) {
    SnapCurve profile = curve;
    profile.center.y = depth.value(curve.center);
    profile.cosine.y = depth.linear(curve.cosine);
    profile.sine.y = depth.linear(curve.sine);
    for (double plane : {depth.low, depth.high})
      if (std::isfinite(plane))
        curveCuts(profile, {0, plane}, {1, plane}, cuts);
  }
  std::sort(cuts.begin(), cuts.end());
  cuts.erase(std::unique(cuts.begin(), cuts.end()), cuts.end());
  auto visible = [&](double offset) {
    const double angle = curve.start + direction * offset;
    const auto xy = curve.at(angle);
    const double z = curve.center.z + curve.cosine.z * std::cos(angle) + curve.sine.z * std::sin(angle);
    for (const auto &depth : depths)
      if (!depth.contains({xy.x, xy.y, z}))
        return false;
    return true;
  };
  // Merge adjacent visible intervals, including a tangent contact.
  double begin = 0;
  for (size_t i = 1; i <= cuts.size(); ++i) {
    if (i < cuts.size() && visible((cuts[i - 1] + cuts[i]) * 0.5))
      continue;
    if (cuts[i - 1] > begin) {
      SnapCurve part = curve;
      part.start += direction * begin;
      part.sweep = direction * (cuts[i - 1] - begin);
      emit(part);
    }
    if (i < cuts.size())
      begin = cuts[i];
  }
  return true;
}

void Scene::recordCurve(Mat m, const SnapCurve &curve, uint32_t material) {
  if (snapExcluded)
    return;
  if (!material) material = materials.snapMaterial(ink);
  if (capture) {
    // The outer insert's transform and clips apply only on replay. Charge
    // these axes against the existing template budget, like point snaps.
    if (captureBudget.accept<CapturedCurve>()) {
      try {
        capture->curves.push_back({curve.transformed(m), material});
      } catch (const std::bad_alloc &) {
        captureBudget.reject(); // Retry the entire leaf without caching.
      }
    }
    return;
  }
  const auto world = curve.transformed(m);
  // Only the original open curve owns a midpoint. Clip fragments do not.
  if (world.valid() && std::abs(world.sweep) < 2 * M_PI - 1e-8) {
    const double t = curveMidpointAngle(world);
    if (std::isfinite(t)) {
      const auto p = world.at(t);
      const double z = world.center.z + world.cosine.z * std::cos(t) + world.sine.z * std::sin(t);
      snap({}, p.x, p.y, int(material << 3) | 1, z);
    }
  }
  if (curves.size() >= curveLimit) {
    ++droppedCurves;
    return;
  }
  auto clip = [&](size_t i) -> const CadClip & { return activeClips[i]; };
  auto append = [&](const SnapCurve &part) {
    if (curves.size() < curveLimit)
      curves.push_back({part, order, material});
    else
      ++droppedCurves;
  };
  try {
    auto appendVisible = [&](const SnapCurve &part) {
      if (!visibleDepthParts(part, depths, append))
        ++droppedCurves;
    };
    if (!world.valid() || !visibleCurveParts(world, activeClips.size(), clip, appendVisible))
      ++droppedCurves;
  } catch (const std::bad_alloc &) {
    curveLimit = curves.size();
    ++droppedCurves;
  }
}

uint32_t Scene::writeCurves(std::ostream &out, const CadMaskIndex &index, double cx, double cy,
                            double scale, size_t limit) {
  uint32_t written = 0;
  std::vector<uint32_t> curveMaterials;
  if (materials.enabled()) curveMaterials.reserve(std::min(limit, curves.size()));
  uint32_t material = 0;
  bool exhausted = false;
  auto emit = [&](const SnapCurve &part) {
    if (written >= limit) {
      exhausted = true;
      ++droppedCurves;
      return;
    }
    const auto record = part.normalizedXY(cx, cy, scale);
    if (materials.enabled()) curveMaterials.push_back(material);
    out.write(reinterpret_cast<const char *>(&record), sizeof(record));
    if (!out)
      throw std::runtime_error("Snap curve write failed");
    ++written;
  };
  // Reuse the consumed portion of the bounded curve queue. Emit the exact
  // reference snaps first, so alternate views cannot steal their file quota.
  std::deque<OrderedCurve> deferred;
  bool alternatives = false;
  while (!curves.empty() || !deferred.empty()) {
    if (curves.empty()) {
      curves.swap(deferred);
      alternatives = true;
    }
    if (written >= limit && !alternatives) {
      droppedCurves += curves.size();
      curves.clear();
      continue;
    }
    const auto item = curves.front();
    curves.pop_front();
    material = item.material;
    const auto &curve = item.curve;
    if (masks.empty()) {
      emit(curve);
      continue;
    }
    // The full ellipse bounds also enclose any partially clipped arc. The
    // index ignores wipeouts that precede this entity in painter order.
    const double rx = std::hypot(curve.cosine.x, curve.sine.x);
    const double ry = std::hypot(curve.cosine.y, curve.sine.y);
    const auto &c = curve.center;
    try {
      const auto ids = index.candidates(c.x - rx, c.y - ry, c.x + rx, c.y + ry, item.order);
      const auto start = written;
      bool queued = false;
      exhausted = false;
      auto clipped = [&](uint32_t color, const std::vector<size_t>& selected, bool primary) {
        if (materials.ordered() && primary == alternatives) {
          if (!primary && !queued) {
            deferred.push_back(item);
            queued = true;
          }
          return;
        }
        material = item.material ? color + 1 : 0;
        if (written >= limit) {
          exhausted = true;
          ++droppedCurves;
          return;
        }
        auto clip = [&](size_t i) -> const CadClip & { return masks[selected[i]].clip; };
        if (!visibleCurveParts(curve, selected.size(), clip, emit)) {
          exhausted = true;
          ++droppedCurves;
        }
      };
      if (item.material)
        cad_layers::maskedVersions(materials, item.material - 1, masks, ids, clipped);
      else
        clipped(0, ids, true);
      if (exhausted && (alternatives || queued || written == start) && item.material)
        for (auto id : ids) materials.requireOcclusion(item.material - 1, masks[id].dependency);
    } catch (const std::bad_alloc &) {
      ++droppedCurves;
      if (materials.ordered() && item.material)
        for (const auto& mask : masks) materials.requireOcclusion(item.material - 1, mask.dependency);
    }
  }
  if (!curveMaterials.empty()) {
    out.write(reinterpret_cast<const char*>(curveMaterials.data()), curveMaterials.size() * sizeof(uint32_t));
    if (!out) throw std::runtime_error("Snap curve material write failed");
  }
  return written;
}
