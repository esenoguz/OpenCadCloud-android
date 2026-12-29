#include "scene/scene.h"
#include "geometry/proxy_stream.h"
#include "geometry/proxy_curve.h"
#include "geometry/cad_sab.h"

void Scene::face(Mat m, const std::vector<ScenePoint3> &points) {
  if (points.size() < 3)
    return;
  for (size_t i = 2; i < points.size(); i++) {
    auto a = transform(m, {points[0].x, points[0].y, points[0].z}),
         b = transform(m, {points[i - 1].x, points[i - 1].y, points[i - 1].z}),
         c = transform(m, {points[i].x, points[i].y, points[i].z});
    worldTriangle(a, b, c);
  }
}
void Scene::addMask(ClipPolygon world) {
  std::vector<ClipPolygon> parts{std::move(world)};
  for (auto &clip : activeClips) {
    std::vector<ClipPolygon> next;
    for (auto &part : parts) {
      auto q = clip.fill(part);
      next.insert(next.end(), q.begin(), q.end());
    }
    parts = std::move(next);
  }
  for (auto &part : parts) {
    if (part.size() < 3)
      continue;
    CadClip clip;
    clip.polygon = std::move(part);
    clip.inverted = true;
    clip.prepare();
    if (clip.polygon.empty())
      continue;
    masks.push_back({std::move(clip), ++order, materials.dependency()});
  }
}

void Scene::drawSavedCurve(Mat parent, const ProxyCurve &curve) {
  const auto &axes = curve.axes;
  const auto frame = mul(parent, basis(axes.x, axes.y, axes.z, curve.center));
  const CurveInk chords(*this);
  arc(frame, 0, 0, curve.radius, 0, curve.sweep);
}

