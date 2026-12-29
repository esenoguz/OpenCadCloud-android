#include "scene/placement_style.h"
#include <cassert>

int main() {
  SceneLayer layer{};
  assert(!placementHidden(nullptr));
  assert(!placementHidden(&layer));
  layer.locked = true;
  assert(!placementHidden(&layer));
  layer.off = true;
  assert(placementHidden(&layer));
  layer.off = false;
  layer.frozen = true;
  assert(placementHidden(&layer));
}
