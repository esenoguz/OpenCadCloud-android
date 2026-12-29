#include "scene/direct_sections.h"
#include <cassert>
#include <iterator>

// Compare material filtering against a fresh pack after crossing the 4096
// vertex flush threshold. The upper bucket is deliberately filled first.
static std::array<std::vector<unsigned>,3> visibleOrder(const std::string& path, bool emitHidden) {
  DirectSections sections(path,0,0,1,true);
  sections.useStableOrder();
  sections.line(-.8,0,.2,0,1);
  if (emitHidden) {
    for(int i=0; i<2050; ++i) sections.line(-.2,0,.8,0,4);
  }
  sections.line(-.2,0,.8,0,2);
  sections.line(-.2,0,.8,0,3);
  // A repeat above a different foreground color must remain on top.
  sections.line(.8,0,-.2,0,2);
  // Wide inks must never share a packet with thin lines or each other.
  sections.line(-.2,0,.8,0,(12u<<27)|5);
  sections.line(-.2,0,.8,0,(11u<<27)|6);
  sections.line(-.2,0,.8,0,(12u<<27)|5);
  sections.finish(0,0,1);
  std::array<std::vector<unsigned>,3> result;
  std::ifstream index(path+".tileindex",std::ios::binary);
  std::ifstream lines(path+".tiles",std::ios::binary);
  int32_t tile[7];
  while(index.read(reinterpret_cast<char*>(tile),sizeof tile)) {
    lines.seekg(32 + tile[1]*12);
    for(int i=0; i<tile[2]; i+=2) {
      uint32_t edge[6];
      lines.read(reinterpret_cast<char*>(edge),sizeof edge);
      assert(lines && edge[2]==edge[5]);
      const auto id = (edge[2] >> 16) & 255;
      if(id==5 || id==6) assert(tile[2]==2 || (tile[0]==2 && id==5 && tile[2]==4));
      if(id!=4) result.at(tile[0]).push_back(id);
    }
  }
  index.close();
  lines.close();
  for(auto suffix:{".tiles",".fill",".tileindex",".fillorder"}) std::remove((path+suffix).c_str());
  return result;
}

static void writeScene(const char *base,bool parallel) {
  DirectSections sections(base,0,0,1,parallel);
  // Reversed segments, equal rounded endpoints, distinct colors, signed zero,
  // and coordinates outside the signed 16-bit preview grid.
  for(int i=0;i<3;++i) {
    const unsigned color=i==2 ? 0xff0000 : 0x123456;
    sections.line(i==1 ? -0. : 0.,0,1,1,color);
    sections.line(1,1,0,0,color);
    sections.line(10,12,20,23,color);
    sections.line(20,23,10,12,color);
    sections.line(0,0,0.00001,0,color);
  }
  struct Line { double x,y; };
  auto normalize=[&](Line p){ sections.line(p.x,p.y,p.x+1./512,p.y,42); };
  OrderedBatch<Line,decltype(normalize)> visible(parallel,normalize);
  for(int i=0;i<270000;++i){
    double y=(i/1024)/512.;
    double x=(i%1024-512)/512.;
    visible.push({x,y});
  }
  visible.finish();
  // The earlier duplicate should be eligible again after a generation reset.
  sections.line(0,0,1,1,0x123456);
  sections.line(10,12,20,23,0x123456);
  sections.finish(0,0,1);
}

static void checkColors() {
  DirectSections sections("colors",0,0,1,true);
  // Both segment directions, all three detail levels and both endpoint colors.
  sections.line(.5,.5,.25,.25,0x03123456);
  sections.line(.25,.25,.5,.5,0x04654321);
  sections.finish(0,0,1);
  std::ifstream data("colors.tiles",std::ios::binary);
  data.seekg(32);
  for (int level=0;level<3;++level) {
    for (uint32_t color : {0xfc563412u,0xfb214365u}) {
      for (int vertex=0;vertex<2;++vertex) {
        float xy[2];
        uint32_t actual;
        data.read(reinterpret_cast<char*>(xy),sizeof xy);
        data.read(reinterpret_cast<char*>(&actual),sizeof actual);
        bool reversed=level==2 && color==0xfc563412u;
        float expected=(vertex==0) == reversed ? .5f : .25f;
        assert(data && actual==color && xy[0]==expected && xy[1]==expected);
      }
    }
  }
  assert(data.peek()==std::char_traits<char>::eof());
  data.close();
  for (auto suffix:{".tiles",".tileindex",".fill",".fillorder"})
    std::remove((std::string("colors")+suffix).c_str());
}

static void checkIndependentRounding() {
  DirectSections sections("rounding",0,0,1,true);
  // Either grid can collapse an edge. The coarse midpoint lies exactly on
  // a fine grid point, so checking only the finer resolution would lose it.
  sections.line(7./8192,0,8./8192,0,0x11);
  sections.line(0,0,1./8192,0,0x22);
  sections.line(-0.,0,1./16384,0,0x33);
  sections.finish(0,0,1);
  std::ifstream data("rounding.tiles",std::ios::binary);
  data.seekg(32);
  // Tile order is coarse, fine, then all three full-detail edges.
  for (uint32_t color : {0x11u,0x22u,0x11u,0x22u,0x33u}) {
    for (int i=0;i<2;++i) {
      data.seekg(8,std::ios::cur);
      uint32_t actual;
      data.read(reinterpret_cast<char*>(&actual),sizeof actual);
      assert(data && actual==(0xff000000u | (color<<16)));
    }
  }
  assert(data.peek()==std::char_traits<char>::eof());
  data.close();
  for(auto suffix:{".tiles",".tileindex",".fill",".fillorder"})
    std::remove((std::string("rounding")+suffix).c_str());
}

int main() {
  {
    std::vector<uint32_t> input;
    for(uint32_t i=0;i<135;++i) {
      uint32_t ink=0xff000000u+i/43;
      input.insert(input.end(),{i,i==19?0u:0x80000000u,ink,i+1,0x80000000u,ink});
    }
    compact_line::Writer writer;
    std::vector<uint8_t> bytes(135*20);
    auto size=writer.encode(bytes.data(),input.data(),53);
    size+=writer.encode(bytes.data()+size,input.data()+53*6,82);
    bytes.resize(size);
    auto* index=reinterpret_cast<uint8_t*>(writer.pages.data());
    bytes.insert(bytes.end(),index,index+writer.pages.size()*sizeof(compact_line::Page));
    auto* total=reinterpret_cast<uint8_t*>(&writer.count);
    bytes.insert(bytes.end(),total,total+4);
    compact_line::Reader reader;
    assert(bytes.size()<135*20 && reader.open(bytes.data(),bytes.size()));
    for(size_t i=0;i<135;++i) for(size_t n=1;n<=135-i;++n) {
      assert(reader.open(bytes.data(),bytes.size(),i,n));
      std::vector<uint32_t> out(n*6);
      reader.decode(out.data(),i,n);
      assert(!memcmp(out.data(),input.data()+i*6,n*24));
      uint32_t largest=0;
      reader.inks(i,n,[&](const uint8_t* s){
        uint32_t ink;
        memcpy(&ink,s+8,4);
        largest=std::max(largest,ink);
        return true;
      });
      assert(largest==out.back());
    }
    bytes[size+4]|=1;
    assert(!reader.open(bytes.data(),bytes.size()));
  }
  {
    // Cross page boundaries, partial visibility ranges, reversed signs of zero,
    // alternating polygon/strip layouts and a non-sharing material change.
    std::vector<uint32_t> input;
    for(uint32_t i=0;i<67;++i) {
      const uint32_t a=i+1,b=i+2,c=i+3,d=i+4,y=0x80000000u,z=i+10,k=0xff000000u+i;
      input.insert(input.end(),{a,y,k,b,y,k,c,z,k});
      if(i%3==0) input.insert(input.end(),{b,y,k,d,z,k,c,z,k});
      else if(i%3==1) input.insert(input.end(),{a,y,k,c,z,k,d,y,k});
      else input.insert(input.end(),{b,0,k+1,d,z,k+1,c,z,k+1});
      if(i%7==0) input.insert(input.end(),{c,z,k,d,y,k,a,y,k});
    }
    for(uint32_t i=0;i<64;++i) {
      const uint32_t k=i<40?11:i;
      input.insert(input.end(),{1,i,k,2,i,k,1,i+1,k,2,i,k,2,i+1,k,1,i+1,k});
    }
    size_t n=input.size()/9;
    shared_fill::Writer writer;
    std::vector<uint8_t> bytes(n*28);
    bytes.resize(writer.encode(bytes.data(),input.data(),n));
    auto* footer=reinterpret_cast<uint8_t*>(writer.pages.data());
    bytes.insert(bytes.end(),footer,footer+writer.pages.size()*sizeof(shared_fill::Page));
    shared_fill::Reader reader;
    assert(bytes.size()<n*28 && reader.open(bytes.data(),bytes.size(),n));
    for(size_t i=0;i<n;++i) for(size_t count=1;count<=n-i;++count) {
      std::vector<uint32_t> out(count*9);
      reader.expand(out.data(),i,count);
      assert(!memcmp(out.data(),input.data()+i*9,count*36));
    }
    assert(!reader.open(bytes.data(),bytes.size()-1,n));
  }
  for(size_t n : {1,2,3,4,5,2048}) {
    std::vector<uint32_t> src(n*6), disk(n*5), restored(n*6);
    for(size_t i=0;i<src.size();++i) src[i]=uint32_t(i*2654435761u);
    src[1]=0x80000000u;
    for(size_t i=0;i<n;++i) src[i*6+5]=src[i*6+2];
    compact_line::pack(disk.data(),src.data(),n);
    compact_line::expand(restored.data(),disk.data(),n);
    assert(src==restored);
  }
  // Exercise the vector loop and all scalar tails with different ink IDs,
  // signed zeros and arbitrary coordinate bit patterns.
  for (size_t n : {4, 5, 6, 7, 4096}) {
    std::vector<uint32_t> src(n*9), packed(n*7), result(n*9);
    for (size_t i=0;i<src.size();++i) src[i]=uint32_t(i*2654435761u);
    src[1]=0x80000000u;
    for (size_t i=0;i<n;++i) src[i*9+8]=src[i*9+5]=src[i*9+2];
    compact_fill::pack(packed.data(),src.data(),n);
    compact_fill::expand(result.data(),packed.data(),n);
    assert(src==result);
  }
  {
    DirectSections s("joined", -75848.92411573694, 24011.40097279747, 5183.149769786161);
    for (double v : {0., -0., 1.25, -1e-12, 1e10, -75848.92411573694}) {
      const auto previous = s.normalize(3., 7., v, -v, 1);
      const auto next = s.connected(previous, -v, v, 4);
      const auto expected = s.normalize(v, -v, -v, v, 4);
      assert(!std::memcmp(&next, &expected, sizeof(next)));
    }
  }
  auto order = visibleOrder("ordered",true);
  assert(order == visibleOrder("filtered",false));
  assert(order[0] == std::vector<unsigned>({1,3,2,6,5}));
  assert(order[1] == order[0]);
  assert(order[2] == std::vector<unsigned>({1,2,3,2,6,5,5}));
  {
    DirectSections scene("runs",0,0,1,false);
    for(int i=0;i<132;i++){
      if(i==130)scene.instance(8);
      double p[]={double(i),1,2,3,4,5};
      scene.triangle(p,0x123456);
    }
    scene.finish(0,0,1);
    std::ifstream data("runs.fill",std::ios::binary);
    int count=0;
    data.read(reinterpret_cast<char*>(&count),4);
    assert(count==-396);
    for(int i=0;i<132;i++){
      char encoded[28], expanded[36];
      data.read(encoded, sizeof encoded);
      compact_fill::expand(expanded, encoded, 1);
      const float expected[]{float(i),1,2,3,4,5};
      for (unsigned j=0;j<3;++j) {
        assert(data && !memcmp(expanded+12*j, expected+2*j, 8));
        assert(!memcmp(expanded+12*j+8,encoded+8,4));
      }
    }
    std::ifstream order("runs.fillorder",std::ios::binary);
    for(int vertices:{384,6,0,6}){
      int32_t command[7];
      order.read(reinterpret_cast<char*>(command),sizeof command);
      assert(order && command[2]==vertices && command[0]==(vertices ? -1 : 8));
    }
  }
  checkIndependentRounding();
  checkColors();
  // A regular file cannot be used as a directory. Fail before processing
  // geometry, including when a writer thread has already started.
  std::ofstream("invalid-dir").close();
  for(bool parallel : {false,true}) {
    bool rejected=false;
    try { DirectSections invalid("invalid-dir/scene",0,0,1,parallel); }
    catch(const std::runtime_error&) { rejected=true; }
    assert(rejected);
  }
  std::remove("invalid-dir");
  // Failure must propagate across both queue boundaries without hanging.
  bool failed=false;
  try {
    auto reject=[](int i){ if(i==16385) throw std::runtime_error("full"); };
    OrderedBatch<int,decltype(reject)> writer(true,reject);
    auto forward=[&](int i){ writer.push(i); };
    OrderedBatch<int,decltype(forward)> producer(true,forward);
    for(int i=0;i<100000;++i) producer.push(i);
    producer.finish();
    writer.finish();
  } catch(const std::runtime_error&){ failed=true; }
  assert(failed);
  writeScene("serial",false);
  writeScene("threaded",true);
  for(const char *suffix:{".tiles",".tileindex",".fill",".fillorder"}) {
    auto a=std::string("serial")+suffix,b=std::string("threaded")+suffix;
    std::ifstream first(a,std::ios::binary),second(b,std::ios::binary);
    assert(first && second);
    if(std::string(suffix)==".tiles") {
      int32_t header[4]{};
      first.read(reinterpret_cast<char*>(header),sizeof header);
      assert(header[2]==2*(270017+2*270006));
      first.seekg(0);
    }
    char x[16384],y[16384];
    do {
      first.read(x,sizeof x); second.read(y,sizeof y);
      assert(first.gcount()==second.gcount() && !memcmp(x,y,first.gcount()));
    }while(first && second);
    assert(first.eof() && second.eof());
    first.close(); second.close();
    std::remove(a.c_str()); std::remove(b.c_str());
  }
}
