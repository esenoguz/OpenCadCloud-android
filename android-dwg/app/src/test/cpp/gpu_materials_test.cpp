#include "scene/conditional_masks.h"
#include <cassert>

static void testOverlappingMasks() {
  cad_layers::GpuMaterials table;
  table.enable();
  const auto line = table.pack(0x123456);
  int layers[3]{};
  std::vector<CadMask> masks;
  for (int i = 0; i < 3; ++i) {
    table.registerLayer(&layers[i], 3 - i, false);
    cad_layers::GpuMaterials::Scope scope(table, &layers[i]);
    masks.push_back({{}, uint64_t(i + 1), table.dependency()});
  }
  // The earliest layer was drawn last. It must remain independently switchable.
  std::vector<std::vector<size_t>> choices;
  cad_layers::maskedVersions(table, line, masks, {0, 1, 2},
      [&](uint32_t, const std::vector<size_t>& selected, bool primary) {
        assert(primary == choices.empty());
        choices.push_back(selected);
      });
  assert((choices == std::vector<std::vector<size_t>>{{0,1,2}, {0,1}, {0,2}, {0}}));
  std::string json;
  table.appendJson(json);
  assert(json.find(R"("gpuMasks":["3"])") != std::string::npos);
}

int main() {
  testOverlappingMasks();
  using cad_layers::GpuMaterials;
  GpuMaterials table;
  const uint32_t pen = 0xf8123456;
  assert(table.pack(pen) == pen);
  table.enable();
  int first, second, third;
  table.registerLayer(&first, 1, false);
  table.registerLayer(&second, 2, false);
  table.registerLayer(&third, 3, true);
  GpuMaterials::Scope parent(table, &first);
  auto outer = table.pack(pen);
  assert(outer == 0xf8000000u);
  assert(table.maskGroup(outer, table.dependency()) == 0);
  {
    GpuMaterials::Scope child(table, &second);
    auto inner = table.pack(pen);
    assert(inner != outer && table.snapMaterial(pen) == 2);
    auto mask = table.maskGroup(outer, table.dependency());
    assert(mask != 0);
    auto covered = table.conditionalInk(outer, mask, 0, 0);
    assert(covered != outer && (covered >> 24) == (pen >> 24));
    assert(table.conditionalInk(outer, mask, 0, 0) == covered);
  }
  assert(table.pack(pen) == outer);
  std::string json;
  table.appendJson(json);
  assert(json.find(R"([1193046,"1","!2"])") != std::string::npos);
  assert(json.find(R"("gpuMasks":["3"])") != std::string::npos);
}
