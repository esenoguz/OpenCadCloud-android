#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <string>
#include <string_view>
#include <vector>
#if !defined(_WIN32)
#include <sys/mman.h>
#include <unistd.h>
#endif

// Optional cache for a single drawing and font revision. The broker provides
// an immutable input and a separate unpublished output. Keys are opaque bytes.
class OutlineCache {
  static_assert(sizeof(float) == 4);
  static constexpr size_t maxBytes = 32u * 1024 * 1024;
  static constexpr size_t maxKey = 256u * 1024;
  static constexpr size_t maxEntries = 65536;
  static constexpr char magic[] = "OCCOUT01";
  static constexpr size_t prefix = sizeof(magic) - 1;
  // Native-endian records: key bytes, float count, key, then packed floats.
  // Only finish() appends the commit trailer (length, count, checksum).
  static constexpr size_t header = 8, trailer = 16;
  static constexpr uint64_t seed = 0x4f43434f55543031ULL;
  const unsigned char* data = nullptr;
  size_t length = 0;
  std::vector<uint32_t> offsets;
#if defined(_WIN32)
  std::vector<unsigned char> hostBytes;
#endif
  FILE* output = nullptr;
  uint32_t written = 0, count = 0;
  uint64_t checksum = seed;

  template<class T>
  static T load(const unsigned char* p) noexcept {
    // Keys can have odd lengths. No alignment is assumed anywhere on disk.
    T v;
    std::memcpy(&v, p, sizeof(v));
    return v;
  }

  // Non-cryptographic corruption check, processing one word at a time.
  static uint64_t update(uint64_t h, const void* bytes, size_t size) noexcept {
    const auto* p = static_cast<const unsigned char*>(bytes);
    constexpr uint64_t m = 0xc6a4a7935bd1e995ULL;
    h ^= size * m;
    while (size >= 8) {
      uint64_t k = load<uint64_t>(p) * m;
      h = (h ^ ((k ^ (k >> 47)) * m)) * m;
      p += 8;
      size -= 8;
    }
    while (size--) h = (h ^ *p++) * m;
    h = (h ^ (h >> 47)) * m;
    return h ^ (h >> 47);
  }

  static bool sane(const unsigned char* p, size_t floats) noexcept {
    // NativeText.OutlineBuffer: four bounds followed by complete edges
    // (start XY, end XY, ACI or encoded true color, binary fill flag).
    if (floats < 10 || (floats - 4) % 6) return false;
    auto value = [&](size_t i) { return load<float>(p + i * sizeof(float)); };
    for (size_t i = 0; i < 4; ++i)
      if (!std::isfinite(value(i))) return false;
    if (value(0) > value(2) || value(1) > value(3)) return false;
    for (size_t i = 4; i < floats; i += 6) {
      for (size_t j = 0; j < 4; ++j)
        if (!std::isfinite(value(i + j))) return false;
      const float color = value(i + 4), filled = value(i + 5);
      if (!(color >= -16777216.f && color <= 255.f) || std::trunc(color) != color ||
          !(filled == 0.f || filled == 1.f)) return false;
    }
    return true;
  }

  std::string_view keyAt(uint32_t offset) const noexcept {
    return {reinterpret_cast<const char*>(data + offset + header), load<uint32_t>(data + offset)};
  }

  bool read(FILE* file) {
    if (std::fseek(file, 0, SEEK_END)) return false;
    const long end = std::ftell(file);
    if (end <= long(prefix + trailer) || end > long(maxBytes)) return false;
    length = size_t(end);
#if defined(_WIN32)
    // Portable host tests have no POSIX file mappings.
    hostBytes.resize(length);
    if (std::fseek(file, 0, SEEK_SET) ||
        std::fread(hostBytes.data(), 1, length, file) != length) return false;
    data = hostBytes.data();
#else
    void* mapping = mmap(nullptr, length, PROT_READ, MAP_PRIVATE, fileno(file), 0);
    if (mapping == MAP_FAILED) return false;
    data = static_cast<const unsigned char*>(mapping);
#endif
    if (std::memcmp(data, magic, prefix)) return false;
    const size_t stop = length - trailer;
    const auto entries = load<uint32_t>(data + stop + 4);
    if (load<uint32_t>(data + stop) != stop || !entries || entries > maxEntries) return false;

    uint64_t digest = seed;
    size_t at = prefix;
    offsets.reserve(entries);
    for (uint32_t i = 0; i < entries; ++i) {
      if (stop - at < header) return false;
      const auto keySize = load<uint32_t>(data + at);
      const auto floats = load<uint32_t>(data + at + 4);
      if (!keySize || keySize > maxKey || keySize > stop - at - header) return false;
      const size_t start = at + header + keySize;
      if (floats > (stop - start) / sizeof(float) || !sane(data + start, floats)) return false;
      offsets.push_back(uint32_t(at));
      digest = update(digest, data + at, header);
      digest = update(digest, data + at + header, keySize);
      digest = update(digest, data + start, floats * sizeof(float));
      at = start + floats * sizeof(float);
    }
    if (at != stop || digest != load<uint64_t>(data + stop + 8)) return false;
    std::sort(offsets.begin(), offsets.end(),
              [&](uint32_t a, uint32_t b) { return keyAt(a) < keyAt(b); });
    // A label may recur after eviction from the short-lived in-memory cache.
    // Reject conflicting definitions instead of picking an arbitrary one.
    for (size_t i = 1; i < offsets.size(); ++i) {
      const auto a = offsets[i - 1], b = offsets[i];
      if (keyAt(a) != keyAt(b)) continue;
      const auto n = load<uint32_t>(data + a + 4);
      const auto skip = header + keyAt(a).size();
      if (n != load<uint32_t>(data + b + 4) ||
          std::memcmp(data + a + skip, data + b + skip, n * sizeof(float))) return false;
    }
    return true;
  }

  void close() noexcept {
    if (output) std::fclose(output);
    output = nullptr;
#if defined(_WIN32)
    std::vector<unsigned char>().swap(hostBytes);
#else
    if (data) munmap(const_cast<unsigned char*>(data), length);
#endif
    data = nullptr;
    length = 0;
    std::vector<uint32_t>().swap(offsets);
    written = count = 0;
    checksum = seed;
  }

public:
  OutlineCache() = default;
  OutlineCache(const OutlineCache&) = delete;
  OutlineCache& operator=(const OutlineCache&) = delete;
  ~OutlineCache() { close(); }

  void open(const std::string& input, const std::string& destination) noexcept {
    close();
    try {
      if (!input.empty()) {
        std::unique_ptr<FILE, decltype(&std::fclose)> file(
            std::fopen((input + ".outlines").c_str(), "rb"), &std::fclose);
        if (file && read(file.get())) return;
        close();
      }
      if (destination.empty()) return;
      output = std::fopen((destination + ".outlines").c_str(), "wb");
      if (output) written = prefix; // Reserve the prefix; leave empty jobs at zero bytes.
    } catch (...) {
      close(); // A failed optimization must never fail DWG rendering.
    }
  }

  bool lookup(const std::string& key, std::vector<float>& result) const noexcept {
    if (!data || key.empty() || key.size() > maxKey) return false;
    const std::string_view wanted(key.data(), key.size());
    const auto pos = std::lower_bound(offsets.begin(), offsets.end(), wanted,
        [&](uint32_t at, std::string_view k) { return keyAt(at) < k; });
    if (pos == offsets.end() || keyAt(*pos) != wanted) return false;
    const auto floats = load<uint32_t>(data + *pos + 4);
    try {
      result.resize(floats);
    } catch (...) {
      return false;
    }
    std::memcpy(result.data(), data + *pos + header + key.size(), floats * sizeof(float));
    return true;
  }

  void remember(const std::string& key, const std::vector<float>& result) noexcept {
    if (!output || count >= maxEntries || key.empty() || key.size() > maxKey) return;
    const auto room = maxBytes - trailer - written;
    if (header + key.size() > room ||
        result.size() > (room - header - key.size()) / sizeof(float)) return;
    if (!sane(reinterpret_cast<const unsigned char*>(result.data()), result.size())) return;
    const uint32_t sizes[] = {uint32_t(key.size()), uint32_t(result.size())};
    const size_t bytes = result.size() * sizeof(float);
    if ((!count && std::fwrite(magic, 1, prefix, output) != prefix) ||
        std::fwrite(sizes, 1, header, output) != header ||
        std::fwrite(key.data(), 1, key.size(), output) != key.size() ||
        std::fwrite(result.data(), 1, bytes, output) != bytes) {
      close();
      return;
    }
    checksum = update(checksum, sizes, header);
    checksum = update(checksum, key.data(), key.size());
    checksum = update(checksum, result.data(), bytes);
    written += uint32_t(header + key.size() + bytes);
    ++count;
  }

  void finish() noexcept {
    if (output && count && !std::ferror(output)) {
      const uint32_t sizes[] = {written, count};
      if (std::fwrite(sizes, 1, sizeof(sizes), output) == sizeof(sizes) &&
          std::fwrite(&checksum, 1, sizeof(checksum), output) == sizeof(checksum))
        std::fflush(output);
    }
    close();
  }
};
