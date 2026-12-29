#include "scene/scene.h"
#include "scene/conditional_masks.h"
#include "geometry/proxy_stream.h"
#include "geometry/point_marker.h"

void Scene::finishClip(uint32_t color) {
  if (!depths.empty() && depths.back().clipLevel == activeClips.size())
    depths.pop_back();
  auto boundary = std::move(activeClips.back().polygon);
  activeClips.pop_back();
  auto prev = boundary.back();
  const auto frameInk = materials.pack(color | 0x2000000u);
  for (auto p : boundary) {
    emitLine({}, prev.x, prev.y, p.x, p.y, frameInk);
    prev = p;
  }
}

void Scene::marker(double x, double y, uint32_t color, double dotPitch) {
  if (!(std::abs(x) <= 1e15 && std::abs(y) <= 1e15)) {
    ++skipped["invalid_coordinates"];
    return;
  }
  if (capture) {
    if (captureBudget.accept<MarkerNode>())
      capture->markers.push_back({x, y, 0, color, dotPitch});
    return;
  }
  // A relative marker is a screen symbol belonging to one node. Its center
  // controls visibility under insert clips and later wipeouts, like the snap.
  for (const auto &clip : activeClips)
    if (!clip.contains({x, y}))
      return;
  markerNodes.push_back({x, y, order++, color, dotPitch});
}

void Scene::prepareMarkers(const CadMaskIndex &index) {
  if (markerNodes.empty())
    return;
  const auto mode = dwg->pointMode;
  const auto radius = point_marker::screenRadius(dwg->pointSize);
  // Store each node once, regardless of how many strokes form the symbol.
  // One instanced draw repeats the node pairs with each stroke's offsets.
  constexpr size_t batch = 8192;
  std::vector<size_t> pointMasks;
  while (!markerNodes.empty()) {
    auto mesh = std::make_shared<BlockTemplate>();
    mesh->screenOffsets = true;
    // Keep paint order. Alternating POINT and HATCH records may have runs
    // of one node, so reserving a full batch per run can exhaust memory.
    const double pitch = markerNodes.front().dotPitch;
    const size_t limit = std::min(markerNodes.size(), batch);
    size_t run = 1;
    while (run < limit && markerNodes[run].dotPitch == pitch) ++run;
    mesh->lines.reserve(run);
    BlockInstance placement{mesh, {}, 0};
    placement.sharedFills = false;
    for (size_t i = 0; i < run; ++i) {
      const auto node = markerNodes.front();
      markerNodes.pop_front();
      auto color = node.color;
      if (!cad_layers::maskedPoint(materials, color, masks, index, {node.x, node.y}, node.order, pointMasks))
        continue;
      mesh->lines.push_back({node.x, node.y, node.x, node.y, color | 0x2000000u});
      placement.l = std::min(placement.l, node.x);
      placement.r = std::max(placement.r, node.x);
      placement.b = std::min(placement.b, node.y);
      placement.t = std::max(placement.t, node.y);
    }
    if (mesh->lines.empty())
      continue;
    auto stroke = [&](double x, double y, double u, double v) {
      placement.m = {x, y, u, v};
      instances.push_back(placement);
    };
    // A drawing consisting solely of hidden nodes still has a valid camera
    // and selectable nodes. The zero stroke is discarded by the shader.
    if (pitch > 0) {
      // Marker centers are already in world coordinates. The otherwise
      // unused translation carries the projected hatch cell size.
      placement.m = {0, 0, 0, 0, pitch, 0};
      instances.push_back(placement);
    } else if (mode == 1)
      stroke(0, 0, 0, 0);
    else
      point_marker::draw(mode, radius, stroke);
  }
}

void Scene::replay(const std::shared_ptr<BlockTemplate> &original, Mat m) {
  const auto bytes = sizeof(BlockTemplate) + original->lines.size() * sizeof(CachedLine) +
                     original->fills.size() * sizeof(FilledTriangle) + original->snaps.size() * sizeof(Snap) +
                     original->markers.size() * sizeof(MarkerNode) + original->curves.size() * sizeof(CapturedCurve);
  auto mesh = materials.placedTemplate(original, bytes, templateBudget / 8, [&](auto remap) {
    auto copy = std::make_shared<BlockTemplate>();
    copy->screenOffsets = original->screenOffsets;
    copy->lines = original->lines;
    copy->fills = original->fills;
    copy->markers = original->markers;
    copy->snaps = original->snaps;
    copy->curves = original->curves;
    for (auto& line : copy->lines) line.color = remap(line.color);
    for (auto& face : copy->fills) face.ink = remap(face.ink);
    for (auto& node : copy->markers) node.color = remap(node.color);
    for (auto& snap : copy->snaps) {
      const auto id = uint32_t(snap.kind) >> 3;
      if (id) snap.kind = int((remap(id - 1) + 1) << 3) | (snap.kind & 7);
    }
    for (auto& curve : copy->curves)
      if (curve.material) curve.material = remap(curve.material - 1) + 1;
    return copy;
  });
  const auto &t = *mesh;
  for (const auto &node : t.markers) {
    const auto center = transform(m, {node.x, node.y, 0});
    marker(center.x, center.y, node.color, node.dotPitch * std::sqrt(std::abs(m.a * m.d - m.b * m.c)));
  }
  for (const auto &curve : t.curves)
    recordCurve(m, curve.curve, curve.material);
  if (activeClips.empty() && (!t.lines.empty() || !t.fills.empty())) {
    BlockInstance instance{mesh, m, order};
    const auto vertices = 2 * t.lines.size() + 3 * t.fills.size();
    // Accepted instances retain their meshes. Collisions simply recompute exact bounds.
    if (replayBounds.empty()) replayBounds.resize(extraTextBudget ? 16384 : 2048);
    // Use high hash bits so allocator alignment does not concentrate meshes in a few slots.
    const uint64_t hash = (reinterpret_cast<uintptr_t>(mesh.get()) >> 4) * 11400714819323198485ull;
    auto &bounds = replayBounds[(hash >> 48) % replayBounds.size()];
    // Only translation may change. Keep the linear products in the original
    // order and never subtract a previous (possibly very large) translation.
    if (bounds.mesh == mesh.get() && bounds.a == m.a && bounds.b == m.b &&
        bounds.c == m.c && bounds.d == m.d) {
      boundsVerticesSaved += vertices;
    } else {
      boundsVertices += vertices;
      bounds = {nullptr, m.a, m.b, m.c, m.d, INFINITY, INFINITY, -INFINITY, -INFINITY};
      auto include = [&](double x, double y) {
        const double u = m.a * x + m.c * y, v = m.b * x + m.d * y;
        bounds.left = std::min(bounds.left, u);
        bounds.bottom = std::min(bounds.bottom, v);
        bounds.right = std::max(bounds.right, u);
        bounds.top = std::max(bounds.top, v);
      };
      for (const auto &l : t.lines) {
        include(l.x, l.y);
        include(l.u, l.v);
      }
      for (const auto &f : t.fills)
        for (int k = 0; k < 3; k++)
          include(f.p[k * 2], f.p[k * 2 + 1]);
    }
    instance.l = bounds.left + m.x;
    instance.b = bounds.bottom + m.y;
    instance.r = bounds.right + m.x;
    instance.t = bounds.top + m.y;
    if (std::isfinite(instance.l) && std::isfinite(instance.r) && std::isfinite(instance.b) &&
        std::isfinite(instance.t)) {
      order += t.lines.size();
      instance.fillOrder = order + 1;
      order += t.fills.size();
      instances.push_back(instance);
      bounds.mesh = mesh.get();
      for (auto p : t.snaps)
        snap(m, p.x, p.y, p.kind, p.z, p.supplemental);
      return;
    }
  }
  for (auto l : t.lines)
    emitLine(m, l.x, l.y, l.u, l.v, l.color);
  for (auto p : t.snaps)
    snap(m, p.x, p.y, p.kind, p.z, p.supplemental);
  for (auto f : t.fills) {
    bool previous = textFill;
    textFill = f.text;
    emitTriangle(m, f.p[0], f.p[1], f.p[2], f.p[3], f.p[4], f.p[5], f.ink);
    textFill = previous;
  }
}
