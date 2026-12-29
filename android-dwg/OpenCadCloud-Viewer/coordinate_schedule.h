#pragma once

#include "scene/scene.h"
#include <set>
#include <stdexcept>
#include <vector>

// The INSERT controls the visibility of every member while the user moves
// a schedule. Render the stored local geometry, including the original ACI.
struct CoordinateSchedule {
  struct Member {
    uint64_t handle;
    unsigned color;
    ScenePoint3 start{}, end{};
    double width = 0;
    std::string label;
  };
  uint64_t handle;
  double x, y, height;
  std::vector<Member> members;

  template<class Reader>
  void read(Reader& reader, std::set<uint64_t>& handles, size_t& budget) {
    auto identity = [&]() {
      const auto id = reader.little(8);
      if (!id || id > INT64_MAX || !handles.insert(id).second)
        throw std::invalid_argument("Invalid OCC1 schedule identity");
      return id;
    };
    handle = identity();
    x = reader.number();
    y = reader.number();
    height = reader.number();
    const size_t rows = reader.little(2), cols = reader.little(1);
    const size_t grid = rows + cols + 2, count = grid + rows * cols;
    if (height <= 0 || rows < 2 || rows > 256 || (cols != 3 && cols != 4) || count > budget)
      throw std::invalid_argument("Invalid OCC1 schedule size");
    budget -= count;
    members.reserve(count);
    for (size_t k = 0; k < count; ++k) {
      auto& part = members.emplace_back();
      part.handle = identity();
      part.color = reader.little(1);
      if (!part.color) throw std::invalid_argument("Invalid OCC1 schedule color");
      part.start = {reader.number(), reader.number(), 0};
      if (k < grid) {
        part.end = {reader.number(), reader.number(), 0};
      } else {
        part.width = reader.number();
        part.label = reader.ascii();
        if (part.width <= 0 || part.label.size() > 18)
          throw std::invalid_argument("Invalid OCC1 schedule cell");
      }
    }
  }

  void draw(Scene& scene, SceneLayer* layer) const {
    Mat placement{};
    placement.x = x;
    placement.y = y;
    const auto prior = scene.tableSlot;
    scene.tableSlot = scene.cloudSlots.emplace(handle, 0x8000u + ++scene.tableCount).first->second;
    cad_layers::GpuMaterials::Scope scope(scene.materials, layer);
    for (const auto& part : members) {
      ++scene.visited;
      scene.ink = 0xf0000000u | (scene.tableSlot << 8) | part.color;
      if (part.label.empty()) {
        scene.straight3(placement, part.start, part.end);
      } else {
        const bool previous = scene.snapExcluded;
        scene.snapExcluded = true;
        const auto before = scene.textCount;
        scene.text(placement, part.start.x, part.start.y,
                   height, 0, 1, 0, 3, part.width/height, 0, part.label.c_str(),
                   false, 0, 0, .1, "STANDARD", part.handle);
        scene.snapExcluded = previous;
        if (scene.textCount == before) throw std::runtime_error("OCC1 schedule label unavailable");
      }
    }
    scene.tableSlot = prior;
  }
};
