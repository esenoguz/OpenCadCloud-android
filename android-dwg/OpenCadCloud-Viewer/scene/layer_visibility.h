#pragma once

#include "scene/placement_style.h"
#include "scene/gpu_materials.h"
#include <cmath>
#include <cstdint>
#include <limits>
#include <locale>
#include <sstream>
#include <stdexcept>
#include <string>
#include <string_view>
#include <unordered_map>
#include <unordered_set>


namespace cad_layers {

// The reserved name is ASCII, stored as TV before DWG 2007 and TU afterwards.
template <class Unit>
inline bool isDefpointsName(const Unit* name) {
  if (!name) return false;
  for (const char lower : std::string_view("defpoints")) {
    const auto c = *name++;
    if (c != lower && c != lower - ('a' - 'A')) return false;
  }
  return *name == 0;
}

inline bool isDefpoints(const SceneDrawing& dwg, const SceneLayer* layer) {
  if (!layer) return false;
  return isDefpointsName(layer->name);
}

// Handles are unsigned decimal DWG handles, not object indices. An optional world
// frame follows ';' to keep the same viewport when the outermost entities disappear.
struct Selection {
  bool gpu = false;
  bool ordered = false;
  std::unordered_map<uint64_t, bool> visibility;
  double cx = 0, cy = 0, scale = 0;

  bool fixedFrame() const { return scale > 0; }
};

inline Selection parse(std::string_view input) {
  Selection result;
  if (input.substr(0, 8) == "ordered:") {
    result.gpu = true;
    result.ordered = true;
    input.remove_prefix(8);
  } else if (input.substr(0, 4) == "GPU:") {
    result.gpu = true;
    input.remove_prefix(4);
  }
  const size_t separator = input.find(';');
  if (separator != std::string_view::npos) {
    std::istringstream frame{std::string(input.substr(separator + 1))};
    frame.imbue(std::locale::classic());
    char first = 0, second = 0;
    if (!(frame >> result.cx >> first >> result.cy >> second >> result.scale) ||
        first != ',' || second != ',' || !frame.eof() || !std::isfinite(result.cx) ||
        !std::isfinite(result.cy) || !std::isfinite(result.scale) || result.scale <= 0)
      throw std::invalid_argument("Invalid layer frame");
    input = input.substr(0, separator);
  }
  while (!input.empty()) {
    const size_t comma = input.find(',');
    const auto entry = input.substr(0, comma);
    if (entry.size() < 2 || (entry.front() != '+' && entry.front() != '-'))
      throw std::invalid_argument("Invalid layer selection");
    uint64_t handle = 0;
    for (char digit : entry.substr(1)) {
      if (digit < '0' || digit > '9' ||
          handle > (std::numeric_limits<uint64_t>::max() - (digit - '0')) / 10)
        throw std::invalid_argument("Invalid layer handle");
      handle = handle * 10 + (digit - '0');
    }
    result.visibility[handle] = entry.front() == '+';
    if (comma == std::string_view::npos) break;
    input.remove_prefix(comma + 1);
    if (input.empty()) throw std::invalid_argument("Invalid layer selection");
  }
  return result;
}

// JSON UTF-16 escapes keep the JNI NewStringUTF boundary ASCII-only, including
// embedded controls and supplementary characters stored as UTF-16 surrogate pairs.
inline void appendName(std::string& json, const uint16_t* units) {
  static constexpr char hex[] = "0123456789abcdef";
  json += '"';
  while (units && *units) {
    const uint16_t c = *units++;
    if (c >= 32 && c < 127 && c != '"' && c != '\\') {
      json += static_cast<char>(c);
    } else {
      json += "\\u";
      for (int shift = 12; shift >= 0; shift -= 4) json += hex[(c >> shift) & 15];
    }
  }
  json += '"';
}

inline void appendLayerName(std::string& json, const SceneDrawing& dwg, const uint16_t* name) {
  appendName(json, name);
}

// A layer outside this traversal cannot change the emitted order, clipping or snaps.
// The proof is local to this selection. Showing a parent may introduce new children.
inline std::string unusedHandles(const SceneDrawing& dwg,
                                const std::unordered_set<const SceneLayer*>& consulted) {
  std::string result = "[";
  std::unordered_set<uint64_t> seen;
  for (const auto* layer : dwg.layers) {
    if (!layer || !seen.insert(layer->handle).second) return {};
    if (consulted.count(layer) || !layer->handle) continue;
    if (result.size() > 1) result += ',';
    result += "\"" + std::to_string(layer->handle) + "\"";
    // Bound the optional metadata in the isolated decoder reply.
    if (result.size() > 32768) return {};
  }
  return result + "]";
}

inline std::string collectAndApply(SceneDrawing& dwg, const Selection& selection, GpuMaterials& materials) {
  if (selection.gpu) materials.enable(selection.ordered);
  std::string json = "[";
  for (auto* layer : dwg.layers) {
    if (!layer) continue;
    const uint64_t handle = layer->handle;
    // Keep non-point geometry on the reserved layer in its original state.
    // Neither the layer list nor "show all" should expose definition markers.
    if (isDefpoints(dwg, layer)) {
      materials.registerLayer(layer, handle, placementHidden(layer), layer->locked);
      continue;
    }
    const bool visible = !placementHidden(layer);
    if (json.size() > 1) json += ',';
    json += "[\"" + std::to_string(handle) + "\",";
    appendLayerName(json, dwg, layer->name);
    json += visible ? ",true]" : ",false]";

    // This is the decoder's private DWG copy. Resolve visibility once before
    // block capture so entity traversal, proxy records, bounds and snaps agree.
    const auto overrideIt = selection.visibility.find(handle);
    if (overrideIt != selection.visibility.end()) {
      layer->off = !overrideIt->second;
      if (overrideIt->second) {
        layer->frozen = 0;
      }
    }
    materials.registerLayer(layer, handle, placementHidden(layer), layer->locked);
  }
  json += ']';
  return json;
}

}  // namespace cad_layers
