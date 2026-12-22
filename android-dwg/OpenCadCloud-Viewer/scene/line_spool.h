#pragma once
#include <cstdint>
#include <cstring>
#include <istream>
#include <cstdio>
#ifdef __ANDROID__
#include <fcntl.h>
#include <linux/falloc.h>
#include <unistd.h>
#endif
#include <ostream>
#include <stdexcept>
#include <vector>

struct RawLine { double p[4]; uint32_t ink; uint64_t order; };

// Transient, process-local spool. Each frame is independently decodable.
// An unchanged prefix can be skipped only when its IEEE bits match exactly.
namespace line_spool {
constexpr size_t rows = 8192;
constexpr size_t maxBytes = rows * (1 + 4 * sizeof(double) + sizeof(uint32_t) + sizeof(uint64_t));
enum : uint8_t { Start = 1, Ink = 2, Order = 4, Full = 7 };

// Each coordinate inherits high bits from its own start. The two-bit code
// selects a fixed width so the common cases compile to constant-size copies.
inline unsigned endpointCode(double start, double end) {
  uint64_t a,b;
  std::memcpy(&a,&start,8);
  std::memcpy(&b,&end,8);
  const auto diff = a ^ b;
  return !diff ? 3 : diff < (1ULL << 40) ? 2 : diff < (1ULL << 48) ? 1 : 0;
}
inline unsigned width(unsigned code) {
  constexpr unsigned sizes[] = {8,6,5,0};
  return sizes[code];
}
inline void copyLow(void *dest, const void *source, unsigned code) {
#if __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
  dest = static_cast<uint8_t*>(dest) + 8 - width(code);
  source = static_cast<const uint8_t*>(source) + 8 - width(code);
#endif
  switch (code) {
    case 0: std::memcpy(dest,source,8); break;
    case 1: std::memcpy(dest,source,6); break;
    case 2: std::memcpy(dest,source,5); break;
  }
}

// Predict the next endpoint on smooth runs using the fifth finite
// difference of the IEEE bit patterns. All math wraps modulo 2^64.
// The residual is exact even across sign, exponent or discontinuity changes.
struct Prediction {
  struct Point { uint64_t x,y; };
  Point a{},b{},c{},d{},e{};

  static Point bits(const double* p) {
    Point result;
    static_assert(sizeof result == 16);
    std::memcpy(&result,p,16);
    return result;
  }
  Point next() const {
    return {5*(a.x-d.x)+10*(c.x-b.x)+e.x,
            5*(a.y-d.y)+10*(c.y-b.y)+e.y};
  }
  void advance(Point p) { e=d; d=c; c=b; b=a; a=p; }
  static uint64_t zig(uint64_t value) { return (value<<1) ^ -(value>>63); }
  static uint64_t unzig(uint64_t value) { return (value>>1) ^ -(value&1); }
  static unsigned code(uint64_t value) {
    return (value>0xff)+(value>0xffff)+(value>0xffffff);
  }
  // The compact form carries 1..4 little-endian bytes per component.
  // A complete record always has room for eight endpoint bytes in the
  // writer scratch buffer. Only the low sx+sy+2 bytes are serialized.
  static void put(uint8_t* p, uint64_t x, uint64_t y, unsigned sx) {
    auto packed = x | (y << ((sx+1)*8));
#if __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
    packed = __builtin_bswap64(packed);
#endif
    std::memcpy(p,&packed,8);
  }
  static Point get(const uint8_t* p, size_t available, unsigned sx, unsigned sy) {
    uint64_t packed=0;
    // The caller has already checked the logical record length.
    if (available>=8) std::memcpy(&packed,p,8);
    else std::memcpy(&packed,p,available);
#if __BYTE_ORDER__ == __ORDER_BIG_ENDIAN__
    packed = __builtin_bswap64(packed);
#endif
    const unsigned shift=(sx+1)*8;
    return {unzig(packed & (UINT32_MAX >> (24-8*sx))),
            unzig((packed >> shift) & (UINT32_MAX >> (24-8*sy)))};
  }
};

class Writer {
  std::ostream &out;
  std::vector<uint8_t> buffer;
  uint32_t used = 0;
  size_t count = 0;
  RawLine last{};
  Prediction history;
  bool compact = false;
  uint64_t total = 0;

  void append(const void *p, size_t n) {
    std::memcpy(buffer.data() + used, p, n);
    used += n;
  }
 public:
  explicit Writer(std::ostream &stream) : out(stream), buffer(maxBytes + sizeof(uint32_t)) {
    used = sizeof(uint32_t);
  }

  void setCompact(bool value) {
    if (count || total) throw std::logic_error("Line storage already started");
    compact = value;
  }
  void push(const RawLine &line) {
    if (compact) encode<true>(line);
    else encode<false>(line);
  }
  // Continue the last edge with its exact endpoint, ink and next order.
  // A new frame must still start with a complete, independently readable row.
  void extend(double u, double v) {
    if (!count || compact) {
      push({{last.p[2], last.p[3], u, v}, last.ink, last.order + 1});
      return;
    }
    const unsigned x=endpointCode(last.p[2],u), y=endpointCode(last.p[3],v);
    buffer[used++]=(x<<3)|(y<<5);
#if __BYTE_ORDER__ == __ORDER_LITTLE_ENDIAN__
    // Every row reserves up to 45 bytes. Overlapping wide stores leave
    // only the chosen low bytes inside the serialized length.
    std::memcpy(buffer.data()+used,&u,8);
    used+=width(x);
    std::memcpy(buffer.data()+used,&v,8);
    used+=width(y);
#else
    copyLow(buffer.data()+used,&u,x);
    used+=width(x);
    copyLow(buffer.data()+used,&v,y);
    used+=width(y);
#endif
    last.p[2]=u;
    last.p[3]=v;
    ++last.order;
    if (++count==rows) flush();
  }
 private:
  template<bool Compact> void encode(const RawLine &line) {
    const uint8_t flags = count == 0 ? Full :
        (std::memcmp(last.p + 2, line.p, 16) ? Start : 0) |
        (line.ink != last.ink ? Ink : 0) |
        (line.order != last.order + 1 ? Order : 0);
    const unsigned x = endpointCode(line.p[0],line.p[2]);
    const unsigned y = endpointCode(line.p[1],line.p[3]);
    const auto point = Prediction::bits(line.p+2);
    const auto predict = history.next();
    if constexpr (Compact) history.advance(point);
    const auto dx = Prediction::zig(point.x-predict.x);
    const auto dy = Prediction::zig(point.y-predict.y);
    // The ordinary form already elides identical coordinates. Prefer it
    // for axis-aligned lines and at every independent frame boundary.
    if (Compact && count>=5 && !(flags & Start) && x!=3 && y!=3 && (dx|dy)<=UINT32_MAX) {
      const auto sx = Prediction::code(dx), sy = Prediction::code(dy);
      buffer[used++] = flags | 128 | (sx<<3) | (sy<<5);
      Prediction::put(buffer.data()+used,dx,dy,sx);
      used += sx+sy+2;
    } else {
      buffer[used++] = flags | (x << 3) | (y << 5);
      if (flags & Start) append(line.p, 16);
      copyLow(buffer.data()+used, line.p+2, x);
      used += width(x);
      copyLow(buffer.data()+used, line.p+3, y);
      used += width(y);
    }
    if (flags & Ink) append(&line.ink, 4);
    if (flags & Order) append(&line.order, 8);
    last = line;
    if (++count == rows) flush();
  }

 public:
  void flush() {
    if (!count) return;
    const uint32_t length = used - sizeof(uint32_t);
    std::memcpy(buffer.data(), &length, sizeof length);
    out.write(reinterpret_cast<const char*>(buffer.data()), used);
    if (!out) throw std::runtime_error("Temporary geometry write failed; check free storage");
    total += used;
    used = sizeof(uint32_t);
    count = 0;
  }
  uint64_t bytes() const { return total; }
};

class Reader {
  std::vector<uint8_t> buffer;
 public:
  explicit Reader(bool compact = false) : buffer(maxBytes), compact(compact) {}
  void read(std::istream &input, RawLine *dest, size_t count) {
    unpack([&](void *p, size_t n) { return bool(input.read(static_cast<char*>(p), n)); }, dest, count);
  }
  void read(FILE *input, RawLine *dest, size_t count) {
    unpack([&](void *p, size_t n) { return std::fread(p, 1, n, input) == n; }, dest, count);
  }
  uint64_t consumed() const { return total; }
 private:
  uint64_t total = 0;
  const bool compact;
  template<class Read> void unpack(Read input, RawLine *dest, size_t count) {
    if (compact) decode<true>(input,dest,count);
    else decode<false>(input,dest,count);
  }
  template<bool Compact, class Read> void decode(Read input, RawLine *dest, size_t count) {
    uint32_t length = 0;

    if (!input(&length, sizeof length) || !count || count > rows || length > count * 45 || length < count + 28)
      throw std::runtime_error("Invalid geometry frame");

    if (!input(buffer.data(), length)) throw std::runtime_error("Temporary geometry read failed");
    const auto *p = buffer.data(), *end = p + length;
    RawLine last{};
    Prediction history;
    for (size_t i = 0; i < count; ++i) {
      if (p == end) throw std::runtime_error("Missing geometry record");
      const auto flags = *p++;
      const unsigned x = (flags >> 3) & 3, y = (flags >> 5) & 3;
      if (!Compact && (flags & 128)) throw std::runtime_error("Unexpected prediction");
      const bool predicted = Compact && (flags & 128);
      const int need = (predicted ? x+y+2 : width(x)+width(y)) +
                       ((flags & Start) ? 16 : 0) + ((flags & Ink) ? 4 : 0) +
                       ((flags & Order) ? 8 : 0);
      if ((predicted && (i<5 || (flags & Start))) || (!i && (flags & Full) != Full) || end - p < need)
        throw std::runtime_error("Invalid geometry record");
      if (flags & Start) {
        std::memcpy(last.p, p, 16);
        p += 16;
      } else std::memcpy(last.p, last.p + 2, 16);
      if (predicted) {
        auto point = history.next();
        auto residual = Prediction::get(p,end-p,x,y);
        point.x += residual.x;
        point.y += residual.y;
        p += x+y+2;
        std::memcpy(last.p+2,&point,16);
      } else {
        std::memcpy(last.p + 2, last.p, 16);
        copyLow(last.p+2, p, x);
        p += width(x);
        copyLow(last.p+3, p, y);
        p += width(y);
      }
      if constexpr (Compact) history.advance(Prediction::bits(last.p+2));
      if (flags & Ink) {
        std::memcpy(&last.ink, p, 4);
        p += 4;
      }
      if (flags & Order) {
        std::memcpy(&last.order, p, 8);
        p += 8;
      } else ++last.order;
      dest[i] = last;
    }
    if (p != end) throw std::runtime_error("Extra geometry bytes");
    total += sizeof length + length;
  }
};
#ifdef __ANDROID__
// Only for the private, single-pass raw spool. The broker duplicates a
// writable memfd for RAM scratch. Ordinary read-only disk files stay intact.
class ReclaimPrefix {
  static constexpr uint64_t chunk = 8u << 20;
  int fd = -1;
  uint64_t released = 0;
 public:
  explicit ReclaimPrefix(FILE *input) {
    const int candidate = fileno(input);
    if ((fcntl(candidate, F_GETFL) & O_ACCMODE) == O_RDWR &&
        fcntl(candidate, F_GET_SEALS) >= 0) fd = candidate;
  }
  void advance(uint64_t consumed) {
    const auto end = consumed / chunk * chunk;
    if (fd < 0 || end <= released) return;
    // Never punch unread bytes. Unsupported kernels keep the normal lifetime.
    if (fallocate(fd, FALLOC_FL_PUNCH_HOLE | FALLOC_FL_KEEP_SIZE, released, end - released))
      fd = -1;
    else released = end;
  }
  uint64_t bytes() const { return released; }
};
#endif
}
