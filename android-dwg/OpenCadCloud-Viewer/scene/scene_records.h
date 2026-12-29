#pragma once
#include <cstdint>
#include <vector>

struct ScenePoint2 { double x{}, y{}; };
struct ScenePoint3 { double x{}, y{}, z{}; };
struct SceneLayer {
  uint64_t handle{};
  const uint16_t* name{};
  uint32_t ink{};
  unsigned linewt{};
  bool off{}, frozen{}, locked{};
};
struct SceneDrawing {
  std::vector<SceneLayer*> layers;
  uint64_t currentLayer{};
  uint16_t units{}, pointMode{};
  double pointSize{};
  ScenePoint3 extentMin{}, extentMax{};
};
