#pragma once

#include "scene/scene.h"
#include <array>
#include <set>
#include <stdexcept>
#include <string>

struct AuthoredDimension {
  struct Stroke {
    ScenePoint3 start{}, end{};
  };

  std::array<Stroke, 3> strokes{};
  uint64_t labelHandle = 0;
  double x = 0, y = 0, ux = 0, uy = 0, height = 0, width = 0;
  std::string label;

  template<class Reader>
  void read(Reader& reader, std::set<uint64_t>& handles, size_t& budget) {
    constexpr size_t members = 4;
    if (budget < members) throw std::invalid_argument("Too many OCC1 dimension members");
    budget -= members;
    auto identity = [&]() {
      const auto handle = reader.little(8);
      if (!handle || handle > INT64_MAX || !handles.insert(handle).second)
        throw std::invalid_argument("Invalid OCC1 dimension member identity");
      return handle;
    };
    for (auto& stroke : strokes) {
      identity();
      stroke.start = {reader.number(), reader.number(), 0};
      stroke.end = {reader.number(), reader.number(), 0};
    }
    labelHandle = identity();
    x = reader.number();
    y = reader.number();
    ux = reader.number();
    uy = reader.number();
    height = reader.number();
    width = reader.number();
    label = reader.ascii();
    if (height <= 0 || width <= 0 || !std::isfinite(width / height) || std::hypot(ux, uy) < 1e-12)
      throw std::invalid_argument("Invalid OCC1 dimension label");
  }

  void draw(Scene& scene) const {
    const bool excluded = scene.snapExcluded;
    const bool crossing = scene.leaderCrossing;
    scene.snapExcluded = true;
    scene.leaderCrossing = true;
    for (const auto& stroke : strokes) {
      ++scene.visited;
      scene.straight3({}, stroke.start, stroke.end);
    }
    ++scene.visited;
    scene.leaderCrossing = false;
    const auto axis = normalized({ux, uy, 0});
    const auto frame = basis(axis, cross({0, 0, 1}, axis), {0, 0, 1}, {x, y, 0});
    const auto before = scene.textCount;
    scene.text(frame, 0, 0, height, 0, 1, 1, 2, width / height,
               0, label.c_str(), false, 0, 0, 0, "STANDARD", labelHandle);
    scene.snapExcluded = excluded;
    scene.leaderCrossing = crossing;
    if (scene.textCount == before) throw std::runtime_error("OCC1 dimension label unavailable");
  }
};
