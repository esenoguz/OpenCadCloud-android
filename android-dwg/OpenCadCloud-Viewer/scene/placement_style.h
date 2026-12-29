#pragma once
#include <cstdint>
#include <cstdlib>
#include "scene/scene_records.h"

inline bool placementHidden(const SceneLayer* layer){
  return layer && (layer->off || layer->frozen);
}

