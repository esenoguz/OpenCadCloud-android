#pragma once

#include "scene/placement_style.h"
#include "scene/gpu_materials.h"
#include "reader/dwg_arena.h"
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

extern "C" {
char* bit_TV_to_utf8(const char* source, BITCODE_RS codepage);
BITCODE_TU bit_utf8_to_TU(char* source, unsigned quoted);
}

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

inline bool isDefpoints(const Dwg_Data& dwg, const Dwg_Object_LAYER* layer) {
  if (!layer) return false;
  if (dwg.header.version >= R_2007)
    return isDefpointsName(reinterpret_cast<const uint16_t*>(layer->name));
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

inline void appendLayerName(std::string& json, const Dwg_Data& dwg, const char* name) {
  if (!name || dwg.header.version >= R_2007) {
    appendName(json, reinterpret_cast<const uint16_t*>(name));
    return;
  }
  // Pre-2007 TV strings use the drawing code page and can contain \U+ escapes.
  char* utf8 = bit_TV_to_utf8(name, dwg.header.codepage);
  auto units = bit_utf8_to_TU(utf8, 0);
  if (utf8 && utf8 != name) cg_free(utf8);
  appendName(json, reinterpret_cast<const uint16_t*>(units));
  if (units) cg_free(units);
}

// A layer outside this traversal cannot change the emitted order, clipping or snaps.
// The proof is local to this selection. Showing a parent may introduce new children.
inline std::string unusedHandles(const Dwg_Data& dwg,
                                const std::unordered_set<const Dwg_Object_LAYER*>& consulted) {
  std::string result = "[";
  std::unordered_set<uint64_t> seen;
  for (unsigned i = 0; i < dwg.num_objects; ++i) {
    const auto& object = dwg.object[i];
    if (object.fixedtype != DWG_TYPE_LAYER || !object.tio.object) continue;
    const auto* layer = object.tio.object->tio.LAYER;
    if (!seen.insert(object.handle.value).second) return {};
    if (!layer || consulted.count(layer) || !object.handle.value) continue;
    if (result.size() > 1) result += ',';
    result += "\"" + std::to_string(object.handle.value) + "\"";
    // Bound the optional metadata in the isolated decoder reply.
    if (result.size() > 32768) return {};
  }
  return result + "]";
}

inline std::string collectAndApply(Dwg_Data& dwg, const Selection& selection, GpuMaterials& materials) {
  if (selection.gpu) materials.enable(selection.ordered);
  std::string json = "[";
  for (unsigned i = 0; i < dwg.num_objects; ++i) {
    auto& object = dwg.object[i];
    if (object.fixedtype != DWG_TYPE_LAYER || !object.tio.object) continue;
    auto* layer = object.tio.object->tio.LAYER;
    if (!layer) continue;
    const uint64_t handle = object.handle.value;
    // Keep non-point geometry on the reserved layer in its original state.
    // Neither the layer list nor "show all" should expose definition markers.
    if (isDefpoints(dwg, layer)) {
      materials.registerLayer(layer, handle, placementHidden(layer));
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
        if (layer->color.index < 0) layer->color.index = -layer->color.index;
      }
    }
    materials.registerLayer(layer, handle, placementHidden(layer));
  }
  json += ']';
  return json;
}

}  // namespace cad_layers
