#pragma once
#include <cstdint>
#include <cstring>
#include <thread>
#include <system_error>
#include <vector>
#include <algorithm>
#include "preview_grid.h"
#include "../scene/shared_fill.h"

// Single-use plan for non-overlapping writes into host-coherent Vulkan memory.
// No worker touches JNI or Vulkan. The calling JNI frame owns the buffer array
// and stays alive through finish(), including when setup throws.
class GeometryUpload {
  struct Span { char *dest; const char *source; size_t size; bool packed; bool fills = false; const compact_line::Reader* lines=nullptr; size_t first=0; const shared_fill::Reader* bands=nullptr; };
  std::vector<Span> jobs;
  size_t total = 0;
  size_t split = 0;
  std::thread worker, second;

  void copy(size_t first, size_t end) noexcept {
    for (size_t i=first; i<end; ++i) {
      const auto &s = jobs[i];
      if (s.bands) s.bands->expand(s.dest,s.first,s.size/36);
      else if (s.fills) compact_fill::expand(s.dest, s.source, s.size / compact_fill::gpu);
      else if (s.lines && s.packed) preview_grid::pairedPreview(s.dest,*s.lines,s.first,s.size);
      else if (s.lines) s.lines->decode(s.dest,s.first,s.size/24);
      else if (s.packed) preview_grid::pack(s.dest, s.source, s.size);
      else std::memcpy(s.dest, s.source, s.size);
    }
  }
 public:
  void add(char *dest, const void *source, size_t length, bool packed = false) {
    // Keep 12-byte source vertices and 8-byte destinations aligned.
    constexpr size_t chunk = 12 * 81920;
    // Bound descriptors even when a scene contains many instanced meshes.
    if (jobs.size() >= 16384) {
      if (packed) preview_grid::pack(dest,source,length);
      else if (length) std::memcpy(dest,source,length);
      return;
    }
    for (size_t at=0; at<length; at+=chunk)
      jobs.push_back({dest+(packed ? at/12*8 : at), static_cast<const char*>(source)+at,
                      std::min(chunk,length-at), packed});
    total += length;
  }
  void addLines(char *dest, const compact_line::Reader& lines, size_t first, size_t length, bool packed) {
    constexpr size_t chunk = 24 * 40960;
    for (size_t at=0; at<length; at+=chunk)
      jobs.push_back({dest+(packed ? at/12*8 : at), nullptr,
                      std::min(chunk,length-at), packed, false, &lines, first+at/24});
    total += length;
  }
  void addFills(char *dest, const void *source, size_t length, const shared_fill::Reader* reader=nullptr) {
    constexpr size_t chunk = compact_fill::gpu * 24576;
    auto *src = static_cast<const char *>(source);
    for (size_t at=0; at<length; at+=chunk)
      jobs.push_back({dest+at, reader ? src : src+at/compact_fill::gpu*compact_fill::disk,
                      std::min(chunk,length-at), false, true, nullptr, at/36, reader});
    total += length;
  }
  bool start() {
    if (total < 16u * 1024 * 1024 || std::thread::hardware_concurrency() < 2) return false;
    // Assign consecutive destination ranges. Adjacent small writes on
    // different cores would compete for the same cache lines and pages.
    size_t bytes = 0;
    while (bytes < total / 2) bytes += jobs[split++].size;
    try { worker = std::thread([this] { copy(0, split); }); }
    catch (const std::system_error&) { split = 0; return false; }
    if (total >= 64u * 1024 * 1024 && std::thread::hardware_concurrency() >= 4) {
      try { second = std::thread([this] { copy(split, jobs.size()); }); }
      catch (const std::system_error&) { /* finish handles the remaining spans */ }
    }
    return true;
  }
  void finish() {
    if (second.joinable()) second.join();
    else copy(split, jobs.size());
    if (worker.joinable()) worker.join();
  }
  ~GeometryUpload() {
    if (second.joinable()) second.join();
    if (worker.joinable()) {
      worker.join();
    }
  }
};
