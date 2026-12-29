#pragma once
#include "line_spool.h"
#include <algorithm>
#include <string>
#include <unistd.h>

struct FilledTriangle {double p[6];uint32_t ink;bool text=false;uint64_t order=0;};

// Single-pass scratch, never part of the on-disk scene format. Each frame
// starts with a zero predictor and holds at most 4096 * 64 payload bytes.
class FillSpool {
  static constexpr size_t rows = 4096;
  static constexpr size_t header = sizeof(uint32_t);
  FILE* stream = nullptr;
  std::vector<uint8_t> buffer;
  size_t count = 0, used = header;
  uint64_t written = 0, reclaimed = 0;
  FilledTriangle previous{};

  void flush() {
    if (used == header) return;
    const uint32_t length = used - header;
    std::memcpy(buffer.data(), &length, header);
    if (std::fwrite(buffer.data(), 1, used, stream) != used)
      throw std::runtime_error("Temporary fill write failed");
    written += used;
    used = header;
    previous = {};
  }

 public:
  FillSpool() = default;
  FillSpool(const FillSpool&) = delete;
  FillSpool& operator=(const FillSpool&) = delete;
  ~FillSpool() { if (stream) std::fclose(stream); }

  void open(const std::string& path) {
    std::string name = path + "-XXXXXX";
    int fd = mkstemp(name.data());
    if (fd < 0) throw std::runtime_error("Cannot create temporary fills");
    unlink(name.c_str());
    stream = fdopen(fd, "w+b");
    if (!stream) {
      close(fd);
      throw std::runtime_error("Cannot open temporary fills");
    }
  }
  bool memoryBacked() const {
#ifdef __ANDROID__
    return stream && fcntl(fileno(stream), F_GET_SEALS) >= 0;
#else
    return false;
#endif
  }
  uint64_t reclaimedBytes() const { return reclaimed; }
  size_t size() const { return count; }
  uint64_t bytes() const { return written + (used > header ? used : 0); }

  void push_back(const FilledTriangle& face) {
    // Padding permits a full unaligned read even at the last short coordinate.
    if (buffer.empty()) buffer.resize(header + rows * 64 + sizeof(uint64_t));
    auto* cursor = buffer.data() + used;
    auto* codes = cursor;
    cursor += 4;
    for (int v=0; v<3; ++v) {
      const auto* point = face.p + 2*v;
      // Preserve the exact vertex order, even when a shared edge reverses.
      int match = 0;
      while (match < 3 && std::memcmp(point, previous.p + 2*match, 16)) ++match;
      if (match < 3) {
        codes[v] = 16 + match;
        continue;
      }
      const auto* base = v ? point-2 : previous.p;
      codes[v] = 0;
      for (int axis=0; axis<2; ++axis) {
        const auto code = line_spool::endpointCode(base[axis], point[axis]);
        codes[v] |= code << (2*axis);
#if __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
        // Like the line spool, store one full double and commit only the
        // selected low bytes. Even the last store ends within the 52-byte
        // coordinate section of the 64-byte worst-case record.
        std::memcpy(cursor, point+axis, sizeof(double));
#else
        line_spool::copyLow(cursor, point+axis, code);
#endif
        cursor += line_spool::width(code);
      }
    }
    codes[3] = unsigned(face.text) | (face.ink != previous.ink ? 2 : 0) |
               (face.order != previous.order+1 ? 4 : 0);
    if (codes[3]&2) { std::memcpy(cursor, &face.ink, 4); cursor += 4; }
    if (codes[3]&4) { std::memcpy(cursor, &face.order, 8); cursor += 8; }
    used = cursor-buffer.data();
    previous = face;
    if (++count % rows == 0) flush();
  }

  template<class Emit> void consume(Emit emit) {
    flush();
    if (std::fflush(stream) || std::fseek(stream, 0, SEEK_SET))
      throw std::runtime_error("Cannot rewind temporary fills");
#ifdef __ANDROID__
    line_spool::ReclaimPrefix reclaim(stream);
    uint64_t consumed = 0;
#endif
    for (size_t done=0; done<count;) {
      const auto batch = std::min(count-done, rows);
      uint32_t length;
      if (std::fread(&length, header, 1, stream) != 1 || length < batch*4 ||
          length > batch*64 || std::fread(buffer.data(), 1, length, stream) != length)
        throw std::runtime_error("Invalid temporary fill frame");
      const auto* cursor = buffer.data();
      auto take = [&](size_t n) {
        if (n > length - size_t(cursor-buffer.data()))
          throw std::runtime_error("Short temporary fill record");
        const auto* data = cursor;
        cursor += n;
        return data;
      };
      previous = {};
      for (size_t i=0; i<batch; ++i) {
        const auto* codes = take(4);
        FilledTriangle face;
        for (int v=0; v<3; ++v) {
          auto* point = face.p + 2*v;
          if (codes[v] > 18) throw std::runtime_error("Invalid temporary fill vertex");
          if (codes[v] >= 16) {
            std::memcpy(point, previous.p + 2*(codes[v]-16), 16);
            continue;
          }
          const auto* base = v ? point-2 : previous.p;
          for (int axis=0; axis<2; ++axis) {
            const unsigned code = (codes[v] >> (2*axis)) & 3;
            const auto* src = take(line_spool::width(code));
#if __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
            // The predictor supplies the unchanged high bits. Mask all bytes
            // beyond the validated payload, including any padding.
            constexpr uint64_t low[] = {UINT64_MAX, 0xffffffffffffULL, 0xffffffffffULL, 0};
            uint64_t prior, bits;
            std::memcpy(&prior, base+axis, 8);
            std::memcpy(&bits, src, 8);
            bits = (bits & low[code]) | (prior & ~low[code]);
            std::memcpy(point+axis, &bits, 8);
#else
            std::memcpy(point+axis, base+axis, 8);
            line_spool::copyLow(point+axis, src, code);
#endif
          }
        }
        if (codes[3] > 7) throw std::runtime_error("Invalid temporary fill metadata");
        face.text = codes[3]&1;
        face.ink = previous.ink;
        face.order = previous.order+1;
        if (codes[3]&2) std::memcpy(&face.ink, take(4), 4);
        if (codes[3]&4) std::memcpy(&face.order, take(8), 8);
        emit(face);
        previous = face;
      }
      if (cursor != buffer.data()+length) throw std::runtime_error("Extra temporary fill data");
#ifdef __ANDROID__
      // Only release fully decoded frames. The emitter owns its queued copies.
      consumed += header + length;
      reclaim.advance(consumed);
      reclaimed = reclaim.bytes();
#endif
      done += batch;
    }
    // The RAM broker holds a duplicate until the entire job completes.
    if (ftruncate(fileno(stream), 0)) throw std::runtime_error("Cannot release temporary fills");
  }
};
