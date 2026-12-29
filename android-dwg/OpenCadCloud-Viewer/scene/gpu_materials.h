#pragma once

#include <algorithm>
#include <cstdint>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <stdexcept>
#include <string>
#include <tuple>
#include <unordered_map>
#include <utility>
#include <vector>

namespace cad_layers {

// Assign one ID to each (logical RGB, effective layer chain). The high ink byte
// stays untouched so contrast, snap flags, markup slots and lineweights survive.
class GpuMaterials {
  struct Chain {
    uint32_t parent;
    uint64_t handle;
  };
  struct Entry {
    uint32_t rgb;
    uint32_t chain;
    bool packedSlot = false;
    uint8_t transparency = 0;
  };

  bool active = false, orderedMode = false, capturing = false;
  uint32_t current = 0;
  std::unordered_map<const void*, uint64_t> handles;
  std::vector<Chain> chains{{0, 0}};
  std::map<std::pair<uint32_t, uint64_t>, uint32_t> chainIds;
  std::unordered_map<uint64_t, uint32_t> ids;
  std::vector<Entry> entries;
  // Only primitives crossing an independently switchable mask have variants.
  std::map<std::tuple<uint32_t, uint32_t, uint32_t, unsigned>, uint32_t> variants;
  struct Negative { uint32_t id, first, second; };
  std::vector<Negative> negatives;
  std::unordered_map<uint64_t, uint32_t> differences;
  std::unordered_map<const void*, uint32_t> meshOwners;
  std::map<std::pair<uintptr_t, uint32_t>, std::shared_ptr<void>> placements;
  size_t placementBytes = 0;
  std::mutex decodeMutex;
  std::set<uint64_t> masks, lockedLayers;
  uint64_t lastKey = UINT64_MAX;
  uint32_t lastId = 0;

  uint32_t withLayer(uint32_t parent, const void* layer) {
    if (!active || !layer) return parent;
    const auto found = handles.find(layer);
    if (found == handles.end()) return parent;
    // Keep explicit child layers even if they also occur on this first
    // placement. They must survive replacing its ancestors during replay.
    return withHandle(parent, found->second, capturing && orderedMode);
  }

  bool hasHandle(uint32_t parent, uint64_t handle) const {
    for (auto i = parent; i; i = chains[i].parent)
      if (chains[i].handle == handle) return true;
    return false;
  }

  uint32_t inkChain(uint32_t ink) const { return entries.at(ink & 0xffffffu).chain; }

  void markExcept(uint32_t chain, uint32_t common) {
    for (auto i = chain; i; i = chains[i].parent)
      if (!hasHandle(common, chains[i].handle)) masks.insert(chains[i].handle);
  }

  void markDifferent(uint32_t first, uint32_t second) {
    if (first == second) return;
    std::lock_guard<std::mutex> guard(decodeMutex);
    markExcept(first, second);
    markExcept(second, first);
  }

  uint32_t withHandle(uint32_t parent, uint64_t handle, bool keepLocal = false) {
    if (!keepLocal && hasHandle(parent, handle)) return parent;
    const auto key = std::make_pair(parent, handle);
    const auto known = chainIds.find(key);
    if (known != chainIds.end()) return known->second;
    const auto id = static_cast<uint32_t>(chains.size());
    chains.push_back({parent, handle});
    chainIds.emplace(key, id);
    return id;
  }

  uint32_t replaceParent(uint32_t chain, uint32_t oldParent, uint32_t newParent) {
    if (chain == oldParent) return newParent;
    if (!chain) throw std::logic_error("Invalid captured material ancestry");
    const auto entry = chains[chain];
    return withHandle(replaceParent(entry.parent, oldParent, newParent), entry.handle);
  }

  void appendAncestors(std::string& json, uint32_t chain) const {
    if (!chain) return;
    const auto& node = chains[chain];
    appendAncestors(json, node.parent);
    if (hasHandle(node.parent, node.handle)) return;
    json += ",\"" + std::to_string(node.handle) + "\"";
  }

  void appendNegative(std::string& json, uint32_t chain) const {
    if (!chain) return;
    json += ",\"!";
    for (auto i = chain; i; i = chains[i].parent) {
      if (i != chain) json += ',';
      json += std::to_string(chains[i].handle);
    }
    json += '"';
  }

public:
  // Nested INSERTs and proxy subrecords restore their parent's dependencies
  // even when traversal returns early or the block is replayed from a template.
  class Scope {
    GpuMaterials& owner;
    const uint32_t parent;
  public:
    explicit Scope(GpuMaterials& owner, const void* layer = nullptr)
        : owner(owner), parent(owner.current) {
      select(layer);
    }
    Scope(const Scope&) = delete;
    void select(const void* layer) { owner.current = owner.withLayer(parent, layer); }
    ~Scope() { owner.current = parent; }
  };

  class Capture {
    GpuMaterials& owner;
    const bool previous;
  public:
    explicit Capture(GpuMaterials& owner) : owner(owner), previous(owner.capturing) {
      owner.capturing = true;
    }
    Capture(const Capture&) = delete;
    ~Capture() { owner.capturing = previous; }
  };

  void enable(bool ordered = false) { active = true; orderedMode = ordered; }
  bool enabled() const { return active; }
  bool ordered() const { return orderedMode; }
  uint32_t dependency() const { return current; }
  uint32_t templateDependency() const { return orderedMode ? 0 : current; }

  // Preserve the original traversal cache and its admission budget. A shared
  // template with different ancestors needs only one rebinding per placement
  // chain. A failed reservation keeps the original mesh and falls back to a
  // decode only on changes that distinguish the two placements.
  template<class Mesh, class Clone>
  std::shared_ptr<Mesh> placedTemplate(const std::shared_ptr<Mesh>& mesh, size_t bytes,
                                       size_t budget, Clone clone) {
    if (!orderedMode) return mesh;
    const auto owner = meshOwners.emplace(mesh.get(), current).first->second;
    if (owner == current) return mesh;
    const auto key = std::make_pair(reinterpret_cast<uintptr_t>(mesh.get()), current);
    const auto found = placements.find(key);
    if (found != placements.end()) return std::static_pointer_cast<Mesh>(found->second);
    if (placements.size() < 4096 && placementBytes <= budget && bytes <= budget - placementBytes) {
      try {
        auto remap = [&](uint32_t ink) {
          return packFor(originalInk(ink), replaceParent(inkChain(ink), owner, current), entries.at(ink & 0xffffffu).transparency);
        };
        auto variant = clone(remap);
        placements.emplace(key, variant);
        placementBytes += bytes;
        return variant;
      } catch (const std::bad_alloc&) {
        placementBytes = SIZE_MAX;
      }
    }
    markDifferent(owner, current);
    return mesh;
  }

  uint32_t originalInk(uint32_t ink) const {
    if (!active) return ink;
    return (ink & 0xff000000u) | entries.at(ink & 0xffffffu).rgb;
  }

  // A mask layer shared with its target cannot uncover visible geometry:
  // turning it off also removes the target itself.
  void requireOcclusion(uint32_t ink, uint32_t mask) {
    if (!orderedMode || !mask) return;
    const auto target = inkChain(ink);
    if (mask == target) return;
    std::lock_guard<std::mutex> guard(decodeMutex);
    markExcept(mask, target);
  }

  void finishLayerTraversal() {
    decltype(handles){}.swap(handles);
  }

  void registerLayer(const void* layer, uint64_t handle, bool hidden, bool locked = false) {
    if (!active) return;
    handles.emplace(layer, handle);
    if (locked) lockedLayers.insert(handle);
    if (hidden) masks.insert(handle);  // No geometry was emitted for this layer.
  }

  void requireDecode(uint32_t chain) {
    std::lock_guard<std::mutex> guard(decodeMutex);
    for (auto i = chain; i; i = chains[i].parent)
      masks.insert(chains[i].handle);
  }
  void requireDecode() { requireDecode(current); }

  // Stable priority for complex overlaps. Earlier layer handles generally
  // include the base layer inherited by many block placements.
  uint64_t earliest(uint32_t chain) const {
    uint64_t handle = UINT64_MAX;
    for (auto i = chain; i; i = chains[i].parent)
      handle = std::min(handle, chains[i].handle);
    return handle;
  }

  // Dependencies already required by the primitive cannot turn its mask off
  // while the primitive is visible. Canonicalize the rest across nested INSERTs.
  uint32_t maskGroup(uint32_t ink, uint32_t mask) {
    if (!mask) return 0;
    const auto primitive = entries.at(ink & 0xffffffu).chain;
    if (primitive == mask) return 0;
    if (!chains[mask].parent)
      return hasHandle(primitive, chains[mask].handle) ? 0 : mask;
    const uint64_t key = (uint64_t(primitive) << 32) | mask;
    auto cached = differences.find(key);
    if (cached != differences.end()) return cached->second;
    std::vector<uint64_t> unique;
    for (auto i = mask; i; i = chains[i].parent)
      if (!hasHandle(primitive, chains[i].handle)) unique.push_back(chains[i].handle);
    std::sort(unique.begin(), unique.end());
    uint32_t result = 0;
    for (auto handle : unique) result = withHandle(result, handle);
    differences.emplace(key, result);
    return result;
  }

  // Positive groups require every layer on. A negative group requires at
  // least one layer off. All groups are ANDed with the original dependencies.
  uint32_t conditionalInk(uint32_t ink, uint32_t first, uint32_t second, unsigned visible) {
    if (!first) return ink;
    const uint32_t base = ink & 0xffffffu, flags = ink & 0xff000000u;
    const auto key = std::make_tuple(base, first, second, visible);
    auto found = variants.find(key);
    if (found != variants.end()) return flags | found->second;
    if (entries.size() >= 0x1000000u)
      throw std::runtime_error("Drawing exceeds 24-bit material index");
    auto entry = entries.at(base);
    auto requireVisible = [&](uint32_t chain) {
      for (auto i = chain; i; i = chains[i].parent)
        entry.chain = withHandle(entry.chain, chains[i].handle);
    };
    if (visible & 1u) requireVisible(first);
    if (visible & 2u) requireVisible(second);
    const auto id = static_cast<uint32_t>(entries.size());
    entries.push_back(entry);
    const auto offA = (visible & 1u) ? 0u : first;
    const auto offB = (visible & 2u) ? 0u : second;
    if (offA || offB) negatives.push_back({id, offA, offB});
    variants.emplace(key, id);
    return flags | id;
  }

private:
  uint32_t packFor(uint32_t ink, uint32_t chain, uint8_t transparency) {
    if (!active) return ink;
    const uint32_t rgb = ink & 0xffffffu;
    const uint64_t key = (uint64_t(transparency) << 56) | (uint64_t(chain) << 24) | rgb;
    if (key != lastKey) {
      auto found = ids.find(key);
      if (found == ids.end()) {
        if (entries.size() >= 0x1000000u)
          throw std::runtime_error("Drawing exceeds 24-bit material index");
        const auto id = static_cast<uint32_t>(entries.size());
        entries.push_back({rgb, chain, false, transparency});
        ids.emplace(key, id);
        lastId = id;
      } else {
        lastId = found->second;
      }
      lastKey = key;
    }
    if ((ink >> 27) >= 30) entries[lastId].packedSlot = true;
    return (ink & 0xff000000u) | lastId;
  }

public:
  uint8_t hatchTransparency = 0;
  uint32_t pack(uint32_t ink) { return packFor(ink, current, hatchTransparency); }

  uint32_t snapMaterial(uint32_t ink) {
    return active ? (pack(ink) & 0xffffffu) + 1 : 0;
  }

  // Fade the top-level locked placement once, even inside nested INSERTs.
  // Keep material identities, original ink, marker slots and snap visibility intact.
  uint32_t displayRgb(const Entry& entry) const {
    if (lockedLayers.empty() || entry.packedSlot || !entry.chain) return entry.rgb;
    auto root = entry.chain;
    while (chains[root].parent) root = chains[root].parent;
    if (!lockedLayers.count(chains[root].handle)) return entry.rgb;
    constexpr uint32_t modelBackground = 0x212830;
    return (entry.rgb & modelBackground) + (((entry.rgb ^ modelBackground) & 0xfefefe) >> 1);
  }

  void appendJson(std::string& json) const {
    if (!active) return;
    json += ",\"gpuMaterials\":[";
    auto negative = negatives.begin();
    for (size_t i = 0; i < entries.size(); ++i) {
      if (i) json += ',';
      json += '[';
      // Bits 0..23 carry RGB. Bit 24 is reserved for layer visibility.
      const auto transparency = uint32_t(entries[i].transparency >> 1);
      json += std::to_string(displayRgb(entries[i]) | (transparency << 25));
      appendAncestors(json, entries[i].chain);
      if (negative != negatives.end() && negative->id == i) {
        appendNegative(json, negative->first);
        appendNegative(json, negative->second);
        ++negative;
      }
      json += ']';
    }
    json += "],\"gpuMasks\":[";
    for (auto handle : masks) {
      if (json.back() != '[') json += ',';
      json += "\"" + std::to_string(handle) + "\"";
    }
    json += ']';
  }
};

}  // namespace cad_layers
