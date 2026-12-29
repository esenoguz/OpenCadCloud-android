#include "scene/line_spool.h"
#include <cassert>
#include <sys/syscall.h>
#include <sys/stat.h>
#include <sstream>

int main() {
  for(bool compact : {false,true}) {
    std::ostringstream a,b;
    line_spool::Writer full(a),connected(b);
    full.setCompact(compact);
    connected.setCompact(compact);
    RawLine edge{{1.,-0.,0.,-1.},9,UINT64_MAX-5};
    for(size_t i=0;i<2*line_spool::rows+37;++i) {
      edge.p[0]=edge.p[2];
      edge.p[1]=edge.p[3];
      edge.p[2]=i%11==0 ? -0. : (i%3==0 ? edge.p[0] : double(i)/7);
      edge.p[3]=i%7==0 ? edge.p[1] : -1.+i*1e-10;
      ++edge.order;
      if(i%123==0) {
        edge.ink++;
        edge.order+=10;
        edge.p[0]=3.;
        connected.push(edge);
      } else connected.extend(edge.p[2],edge.p[3]);
      full.push(edge);
    }
    full.flush();
    connected.flush();
    assert(a.str()==b.str());
    std::istringstream stream(a.str());
    line_spool::Reader reader(compact);
    RawLine previous{};
    size_t visited = 0;
    for (size_t count : {line_spool::rows, line_spool::rows, size_t(37)}) {
      size_t index = 0;
      reader.visit(stream, count, [&](const RawLine& row, bool joined) {
        assert(joined == (index != 0 && !std::memcmp(previous.p + 2, row.p, 16)));
        previous = row;
        ++visited;
        ++index;
      });
    }
    assert(visited == 2 * line_spool::rows + 37);
  }
  using line_spool::Prediction;
  for (uint64_t n : {0ULL,1ULL,2ULL,255ULL,256ULL,65535ULL,65536ULL,
                     16777215ULL,16777216ULL,4294967295ULL}) {
    const auto code = Prediction::code(n);
    for (unsigned y=0; y<4; ++y) {
      uint8_t data[8]{};
      const uint64_t m=UINT32_MAX >> (24-8*y);
      Prediction::put(data,n,m,code);
      const auto length=code+y+2;
      for (unsigned i=length; i<8; ++i) data[i]=255;
      for (unsigned available : {length,8u}) {
        const auto d=Prediction::get(data,available,code,y);
        assert(Prediction::zig(d.x)==n && Prediction::zig(d.y)==m);
      }
    }
  }
  // A linear run in bit space is predicted exactly after five points.
  // Exercise all signed residual widths and ordinary fallbacks as well.
  {
    std::ostringstream stream;
    line_spool::Writer packed(stream);
    packed.setCompact(true);
    std::vector<RawLine> rows;
    uint64_t state=7;
    for (size_t i=0; i<line_spool::rows*2+73; ++i) {
      RawLine row{};
      if (i) std::memcpy(row.p,rows.back().p+2,16);
      uint64_t point[2]{0x4020000000000000ULL+100000*i,
                        0xbff8123456789000ULL-24791*i};
      if (i%109>=60) {
        for (auto& coord : point) {
          state=state*6364136223846793005ULL+1;
          coord^=state >> ((i%8)*8);
        }
      }
      std::memcpy(row.p+2,point,16);
      row.ink=uint32_t(i/7);
      row.order=i>17 ? i-18 : UINT64_MAX-17+i;
      packed.push(row);
      rows.push_back(row);
    }
    packed.flush();
    auto bytes=stream.str();
    // First row is 1+28+8+8, then four rows of 1+5+5.
    const size_t firstPredicted=4+45+4*11;
    assert(uint8_t(bytes.at(firstPredicted))==128);
    std::istringstream in(bytes);
    line_spool::Reader reader(true);
    std::vector<RawLine> out(line_spool::rows);
    bool rejectedMode=false;
    try {
      std::istringstream incompatible(bytes);
      line_spool::Reader().read(incompatible,out.data(),out.size());
    } catch (const std::runtime_error&) { rejectedMode=true; }
    assert(rejectedMode);
    for (size_t i=0; i<rows.size(); i+=out.size()) {
      const auto n=std::min(out.size(),rows.size()-i);
      reader.read(in,out.data(),n);
      for (size_t j=0;j<n;++j) {
        auto& row=rows[i+j];
        assert(!std::memcmp(row.p,out[j].p,32));
        assert(row.ink==out[j].ink && row.order==out[j].order);
      }
    }
    for (const size_t at : {size_t(4+45),firstPredicted}) {
      auto damaged=bytes;
      damaged[at]=char(at==firstPredicted ? 129 : 128);
      std::istringstream bad(damaged);
      bool rejected=false;
      try { reader.read(bad,out.data(),out.size()); }
      catch(const std::runtime_error&) { rejected=true; }
      assert(rejected);
    }
  }
  for (unsigned i=0; i<=64; ++i) {
    const uint64_t bits = i ? 1ULL << (i-1) : 0;
    double end;
    std::memcpy(&end,&bits,8);
    auto code = line_spool::endpointCode(0.0,end);
    assert(line_spool::width(code) == (!i ? 0 : i<=40 ? 5 : i<=48 ? 6 : 8));
    double result = 0.0;
    line_spool::copyLow(&result,&end,code);
    assert(!memcmp(&end,&result,8));
  }
  // Cross all endpoint widths on the last row of a short frame. The
  // remaining bytes in the reused reader buffer belong to an older frame.
  {
    line_spool::Reader reader;
    for (unsigned x : {51,44,32,0}) for (unsigned y : {51,44,32,0}) {
      RawLine a{{0.,0.,-0.,2.},7,1};
      RawLine b{{a.p[2],a.p[3],a.p[2],a.p[3]},7,2};
      unsigned j=2;
      for (unsigned bit : {x,y}) {
        uint64_t word;
        std::memcpy(&word,&b.p[j],8);
        if (bit) word ^= (1ULL<<bit) | 123;
        std::memcpy(&b.p[j++],&word,8);
      }
      std::ostringstream out;
      line_spool::Writer writer(out);
      writer.push(a);
      writer.push(b);
      writer.flush();
      std::istringstream in(out.str());
      RawLine result[2];
      reader.read(in,result,2);
      assert(!std::memcmp(result[1].p,b.p,sizeof b.p));
      assert(result[1].ink==7 && result[1].order==2);
    }
  }
  // A run of exact repeats is the minimum valid frame size.
  {
    std::ostringstream stream;
    line_spool::Writer minimum(stream);
    RawLine repeat{{-0.0,42,-0.0,42},13,0};
    for (size_t i=0;i<line_spool::rows;i++) {
      repeat.order = i;
      minimum.push(repeat);
    }
    assert(stream.str().size() == sizeof(uint32_t) + 28 + line_spool::rows);
    std::istringstream input(stream.str());
    std::vector<RawLine> result(line_spool::rows);
    line_spool::Reader().read(input,result.data(),result.size());
    for (size_t i=0;i<result.size();i++) {
      assert(!memcmp(repeat.p,result[i].p,sizeof repeat.p));
      assert(result[i].ink == 13 && result[i].order == i);
    }
  }
  std::ostringstream output;
  line_spool::Writer writer(output);
  std::vector<RawLine> source;
  RawLine line{{0,0,1,-0.0}, 42, 0};
  for (int i = 0; i < 2 * int(line_spool::rows) + 17; ++i) {
    line.p[0] = i % 7 ? line.p[2] : -i;
    line.p[1] = i % 11 ? line.p[3] : 0.0;
    line.p[2] = i / 3.0;
    line.p[3] = i % 4 ? -0.0 : 1e14;
    if (i % 9 == 0) line.ink ^= 0x06001234u;
    if (i % 13 == 0) line.order = (uint64_t(i) << 34);
    else ++line.order;
    writer.push(line);
    source.push_back(line);
  }
  writer.flush();
  assert(output.str().size() == writer.bytes());
  std::istringstream input(output.str());
  line_spool::Reader reader;
  std::vector<RawLine> dest(line_spool::rows);
  for (size_t i = 0; i < source.size(); i += dest.size()) {
    auto count = std::min(dest.size(), source.size() - i);
    reader.read(input, dest.data(), count);
    for (size_t j = 0; j < count; ++j) {
      auto& a = source[i+j];
      auto& b = dest[j];
      assert(!std::memcmp(a.p, b.p, sizeof a.p) && a.ink == b.ink && a.order == b.order);
    }
  }
  assert(reader.consumed() == output.str().size());
#ifdef __ANDROID__
  int fd = syscall(SYS_memfd_create, "spool-test", 3U);
  assert(fd >= 0);
  FILE *file = fdopen(fd, "w+b");
  const auto data = output.str();
  for (int k = 0; k < 100; ++k)
    assert(fwrite(data.data(), 1, data.size(), file) == data.size());
  rewind(file);
  struct stat before{}, after{};
  assert(!fstat(fd, &before));
  line_spool::Reader second;
  line_spool::ReclaimPrefix reclaim(file);
  for (int k = 0; k < 100; ++k) {
    for (size_t i = 0; i < source.size(); i += dest.size()) {
      const auto count = std::min(dest.size(), source.size() - i);
      second.read(file, dest.data(), count);
      reclaim.advance(second.consumed());
      for (size_t j = 0; j < count; ++j) {
        auto &a = source[i+j], &b = dest[j];
        assert(!memcmp(a.p,b.p,sizeof a.p) && a.ink == b.ink && a.order == b.order);
      }
    }
  }
  assert(!fstat(fd, &after) && before.st_size == after.st_size);
  assert(reclaim.bytes() >= (16u << 20) && after.st_blocks < before.st_blocks);
  fclose(file);
#endif
  auto fail = [&](std::string bytes) {
    std::istringstream broken(bytes);
    try { reader.read(broken, dest.data(), dest.size()); }
    catch (const std::runtime_error&) { return; }
    assert(false);
  };
  fail(output.str().substr(0, 4000));
  auto bytes = output.str();
  bytes[4] = 0;
  fail(bytes);
  bytes[4] = char(255);
  fail(bytes);
  std::memset(bytes.data(), 255, 4);
  fail(bytes);
  output.setstate(std::ios::badbit);
  writer.push(line);
  try { writer.flush(); }
  catch (const std::runtime_error&) { return 0; }
  assert(false);
}
