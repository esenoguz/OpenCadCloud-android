#include "scene/scene.h"
#include "scene/direct_sections.h"
#include <future>
#include <unordered_map>

uint64_t writeBlockInstances(const std::string &path, const std::vector<BlockInstance> &instances, double cx,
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
  integer(0x43474234);
  uint64_t colorBytes=0,expanded=0;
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
  // Classify all placements before dropping a masked template's unused sections.
  // Keep the original normalization frame even when only one section survives.
  std::vector<uint8_t> usage(meshes.size());
  for (const auto& i : instances)
    usage[ids.at(i.mesh.get())] |= (i.sharedLines || i.mesh->screenOffsets ? 1 : 0) |
                                  (i.sharedFills ? 2 : 0);

  auto vertex = [&](size_t id, bool fill, size_t j) {
    const auto* mesh = meshes[id];
    const auto& f = frames[id];
    double x, y;
    uint32_t ink;
    if (fill) {
      const auto& p = mesh->fills[j/3];
      x = p.p[(j%3)*2];
      y = p.p[(j%3)*2+1];
      ink = p.ink;
    } else {
      const auto& p = mesh->lines[j/2];
      x = j%2 ? p.u : p.x;
      y = j%2 ? p.v : p.y;
      ink = p.color;
    }
    return Vertex{float((x-f.x)/f.scale),float((y-f.y)/f.scale),DirectSections::rgba(ink,!fill)};
  };
  // A sample only selects a candidate. Require an exact match of every emitted
  // vertex (including ink, signed zeros and direction) before referencing it.
  std::unordered_map<uint64_t,uint32_t> candidates[2];
  auto reference = [&](size_t id, bool fill, size_t n) {
    const bool variants=(!fill || n<=1536) && n<=16384;
    uint64_t h = n;
    for (auto j : {size_t(0),n/2,n-1}) {
      const Vertex p = vertex(id,fill,j);
      uint64_t xy;
      std::memcpy(&xy,&p,8);
      h = ((h ^ xy) * 0x9e3779b97f4a7c15ULL) ^ (variants ? 0u : p.color);
    }
    auto& table=candidates[fill];
    auto it=table.find(h);
    if (it==table.end()) {
      if (table.size()<65536) table.emplace(h,id);
      return false;
    }
    const auto prior=it->second;
    if (n==(fill ? meshes[prior]->fills.size()*3 : meshes[prior]->lines.size()*2)) {
      const auto oldInk=vertex(prior,fill,0).color, newInk=vertex(id,fill,0).color;
      const bool recolor=oldInk!=newInk;
      size_t j=0;
      for (;j<n;++j) {
        const Vertex p=vertex(prior,fill,j), q=vertex(id,fill,j);
        if (recolor) {
          if (!variants || p.color!=oldInk || q.color!=newInk || std::memcmp(&p,&q,8)) break;
        } else if (std::memcmp(&p,&q,sizeof(p))) break;
      }
      if (j==n) {
        if (recolor) {
          if (expanded+n*12 > (8u<<20)) return false;
          integer(0x20000000u | prior);
          integer(newInk);
          expanded+=n*12;
          colorBytes+=n*12-4;
        } else integer(~prior);
        return true;
      }
    }
    it->second=id;
    return false;
  };

  // Keep small palette-batched meshes directly addressable. Larger fills use
  // the same 32-triangle groups as direct geometry, decoded during GPU upload.
  constexpr size_t batch = 32*3*84;
  std::vector<Vertex> chunk(batch);
  std::vector<uint8_t> packed(batch/3*compact_fill::disk);
  shared_fill::Writer bands;
  for (size_t id=0;id<meshes.size();++id) {
    for (bool fill : {false,true}) {
      const size_t n=fill ? meshes[id]->fills.size()*3 : meshes[id]->lines.size()*2;
      if (!n || !(usage[id] & (fill ? 2 : 1))) {
        integer(0);
        continue;
      }
      if (n>INT32_MAX/sizeof(Vertex)) throw std::runtime_error("Block mesh exceeds supported size");
      if (reference(id,fill,n)) continue;
      const bool compact=fill && n>1536;
      integer(uint32_t(n) | (compact ? 0x40000000u : 0u));
      std::streampos sizeAt{};
      if (compact) {
        bands.pages.clear();
        bands.bytes=0;
        sizeAt=out.tellp();
        integer(0);
      }
      for (size_t start=0;start<n;start+=batch) {
        const size_t count=std::min(n-start,batch);
        for (size_t j=0;j<count;++j) chunk[j]=vertex(id,fill,start+j);
        if (compact) {
          const auto bytes=bands.encode(packed.data(),chunk.data(),count/3);
          out.write(reinterpret_cast<const char*>(packed.data()),bytes);
        } else out.write(reinterpret_cast<const char*>(chunk.data()),count*sizeof(Vertex));
      }
      if (compact) {
        const auto indexBytes=bands.pages.size()*sizeof(shared_fill::Page);
        out.write(reinterpret_cast<const char*>(bands.pages.data()),indexBytes);
        out.seekp(sizeAt);
        integer(bands.bytes+indexBytes);
        out.seekp(0,std::ios::end);
      }
    }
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
  return colorBytes;
}
