#include "scene/scene.h"
#include "scene/direct_sections.h"
#include <future>

void writeBlockInstances(const std::string &path, const std::vector<BlockInstance> &instances, double cx,
                         double cy, double scale, bool parallel) {
  std::ofstream out(path, std::ios::binary);
  auto integer = [&](uint32_t n) { out.write((char *)&n, 4); };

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
  // Keep the same two integer fields and ten float fields per placement.
  struct Placement {
    uint32_t id, flags;
    float matrix[6], bounds[4];
  };
  static_assert(sizeof(Placement) == 48);
  std::vector<Placement> placements;
  placements.reserve(std::min<size_t>(instances.size(), 2048));
  for (auto &i : instances) {
    auto id = ids.at(i.mesh.get());
    auto f = frames[id];
    Placement p{};
    p.id = id;
    if (i.mesh->screenOffsets) {
      p.flags = 4; // BlockMeshes.SCREEN_MARKER
      p.matrix[0] = i.m.a;
      p.matrix[1] = i.m.b;
      p.matrix[2] = i.m.c;
      p.matrix[3] = i.m.d;
      p.matrix[4] = i.m.x / scale;
    } else {
      p.flags = (i.sharedLines ? 1 : 0) | (i.sharedFills ? 2 : 0);
      p.matrix[0] = i.m.a * f.scale / scale;
      p.matrix[1] = i.m.b * f.scale / scale;
      p.matrix[2] = i.m.c * f.scale / scale;
      p.matrix[3] = i.m.d * f.scale / scale;
      p.matrix[4] = (i.m.a * f.x + i.m.c * f.y + i.m.x - cx) / scale;
      p.matrix[5] = (i.m.b * f.x + i.m.d * f.y + i.m.y - cy) / scale;
    }
    p.bounds[0] = (i.l - cx) / scale;
    p.bounds[1] = (i.b - cy) / scale;
    p.bounds[2] = (i.r - cx) / scale;
    p.bounds[3] = (i.t - cy) / scale;
    placements.push_back(p);
    if (placements.size() == 2048 || &i == &instances.back()) {
      out.write(reinterpret_cast<const char *>(placements.data()), placements.size() * sizeof(Placement));
      placements.clear();
    }
  }
  out.close();
  if (!out)
    throw std::runtime_error("Block mesh storage full");
}
