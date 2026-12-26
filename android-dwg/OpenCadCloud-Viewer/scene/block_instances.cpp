#include "scene/scene.h"
#include "scene/direct_sections.h"
#include <future>

void writeBlockInstances(const std::string &path, const std::vector<BlockInstance> &instances, double cx,
                         double cy, double scale, bool parallel) {
  std::ofstream out(path, std::ios::binary);
  auto integer = [&](uint32_t n) { out.write((char *)&n, 4); };
  auto real = [&](float f) { out.write((char *)&f, 4); };
  std::map<const BlockTemplate *, uint32_t> ids;
  std::vector<const BlockTemplate *> meshes;
  for (auto &i : instances)
    if (!ids.count(i.mesh.get())) {
      ids[i.mesh.get()] = meshes.size();
      meshes.push_back(i.mesh.get());
    }
  integer(0x43474232);
  integer(meshes.size());
  integer(instances.size());
  struct Frame {
    double x, y, scale;
  };
  std::vector<Frame> frames(meshes.size());
  // Bounded chunks, including for meshes larger than the scratch space.
  struct Vertex {
    float x, y;
    uint32_t color;
  };
  static_assert(sizeof(Vertex) == 12);
  auto measure = [&](size_t id) {
    auto mesh = meshes[id];
    if (mesh->screenOffsets) {
      // POINT pairs already carry world centers. Store them in the final
      // scene frame. Their placement describes screen offsets, not a model.
      frames[id] = {cx, cy, scale};
      return;
    }
    double l = INFINITY, b = INFINITY, r = -INFINITY, t = -INFINITY;
    for (auto &p : mesh->lines) {
      l = std::min({l, p.x, p.u});
      b = std::min({b, p.y, p.v});
      r = std::max({r, p.x, p.u});
      t = std::max({t, p.y, p.v});
    }
    for (auto &p : mesh->fills)
      for (int k = 0; k < 3; k++) {
        l = std::min(l, p.p[k * 2]);
        b = std::min(b, p.p[k * 2 + 1]);
        r = std::max(r, p.p[k * 2]);
        t = std::max(t, p.p[k * 2 + 1]);
      }
    frames[id] = {(l + r) / 2, (b + t) / 2, std::max({r - l, t - b, 1e-9}) / 2};
  };
  // Independent block and glyph bounds, then ordered serialization. No JNI or
  // mutable decoder structures are accessed by the worker.
  const auto split = parallel && meshes.size() >= 128 ? meshes.size() / 2 : 0;
  std::future<void> job;
  if (split)
    job = std::async(std::launch::async, [&] {
      for (size_t i = 0; i < split; i++)
        measure(i);
    });
  for (size_t i = split; i < meshes.size(); i++)
    measure(i);
  if (job.valid())
    job.get();
  std::vector<Vertex> chunk;
  chunk.reserve(8192);
  auto flush = [&] {
    if (!chunk.empty())
      out.write(reinterpret_cast<const char *>(chunk.data()), chunk.size() * sizeof(Vertex));
    chunk.clear();
  };
  for (size_t id = 0; id < meshes.size(); ++id) {
    auto mesh = meshes[id];
    auto f = frames[id];
    auto put = [&](double x, double y, uint32_t rgb, bool line) {
      const auto color = DirectSections::rgba(rgb, line);
      chunk.push_back({float((x - f.x) / f.scale), float((y - f.y) / f.scale), color});
      if (chunk.size() == 8192)
        flush();
    };
    integer(mesh->lines.size() * 2);
    for (auto &p : mesh->lines) {
      put(p.x, p.y, p.color, true);
      put(p.u, p.v, p.color, true);
    }
    flush();
    integer(mesh->fills.size() * 3);
    for (auto &p : mesh->fills)
      for (int k = 0; k < 3; k++)
        put(p.p[k * 2], p.p[k * 2 + 1], p.ink, false);
    flush();
  }
  for (auto &i : instances) {
    auto id = ids.at(i.mesh.get());
    auto f = frames[id];
    integer(id);
    if (i.mesh->screenOffsets) {
      integer(4); // BlockMeshes.SCREEN_MARKER
      real(i.m.a);
      real(i.m.b);
      real(i.m.c);
      real(i.m.d);
      real(0);
      real(0);
    } else {
      integer((i.sharedLines ? 1 : 0) | (i.sharedFills ? 2 : 0));
      real(i.m.a * f.scale / scale);
      real(i.m.b * f.scale / scale);
      real(i.m.c * f.scale / scale);
      real(i.m.d * f.scale / scale);
      real((i.m.a * f.x + i.m.c * f.y + i.m.x - cx) / scale);
      real((i.m.b * f.x + i.m.d * f.y + i.m.y - cy) / scale);
    }
    real((i.l - cx) / scale);
    real((i.b - cy) / scale);
    real((i.r - cx) / scale);
    real((i.t - cy) / scale);
  }
  if (!out)
    throw std::runtime_error("Block mesh storage full");
}
