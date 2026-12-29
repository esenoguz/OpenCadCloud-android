#pragma once
#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include <fstream>
#include "ordered_batch.h"
#include "shared_fill.h"
#include "compact_line.h"
#include <vector>
#include <array>
#include <cmath>
#include <algorithm>
#include <stdexcept>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <unordered_set>
#include <unordered_map>


// One pass from clipped primitives to final vertex sections. Coordinates use a
// provisional frame; a small root transform fits the final visible bounds,
// avoiding another full geometry read/normalize/write pass.
class DirectSections {
 struct Vertex {float x,y;uint32_t color;};
 struct Tile {int32_t level,first,count;float l,b,r,t;};
 struct FillCommand {int32_t instance,first,count;float l,b,r,t;};
 struct Bucket {
  std::vector<Vertex> vertices;
  bool mixed = false;
  uint32_t stroke = 0;
 };
 struct Key {uint32_t p[5];bool operator==(const Key& other)const{return std::equal(p,p+5,other.p);}};
 struct Hash {size_t operator()(const Key& key)const{uint64_t h=1469598103934665603ULL;for(auto v:key.p){h^=v;h*=1099511628211ULL;}return h;}};
 class PreviewSet {
  // Preview coordinates have already been rounded to a binary grid. Keep
  // the emitted floats untouched, including signed zero and endpoint order.
  struct Slot {uint64_t xy; uint32_t color,generation;};
  static_assert(sizeof(Slot)==16);
  std::vector<Slot> slots;
  std::unordered_set<Key,Hash> outside;
  size_t capacity = 524288;
  size_t count=0;uint32_t generation=1;

  bool wide(Vertex p,Vertex q){
   float xy[]{p.x==0?0:p.x,p.y==0?0:p.y,q.x==0?0:q.x,q.y==0?0:q.y};
   Key key{};std::memcpy(key.p,xy,16);key.p[4]=p.color;
   if(!outside.insert(key).second)return false;
   ++count;return true;
  }
  public:
  void limitToTile() { capacity = 4096; }
  bool insert(Vertex p,Vertex q){
   uint64_t xy;
#if defined(__aarch64__)
   const float32x4_t coords={p.x,p.y,q.x,q.y};
   const auto grid=vqmovn_s32(vcvtq_n_s32_f32(coords,12));
   if(!vminvq_u32(vceqq_f32(coords,vcvtq_n_f32_s32(vmovl_s16(grid),12))))return wide(p,q);
   xy=vget_lane_u64(vreinterpret_u64_s16(grid),0);
#else
   int16_t grid[4];int index=0;
   for(float value:{p.x,p.y,q.x,q.y}){
    float scaled=value*4096.f;
    if(!(scaled>=-32768 && scaled<=32767 && scaled==std::trunc(scaled)))return wide(p,q);
    grid[index++]=int16_t(scaled);
   }
   std::memcpy(&xy,grid,8);
#endif
   if(slots.empty()) slots.resize(capacity);
   const uint32_t color = p.color;
   uint64_t h=xy^(uint64_t(color)*0x9e3779b97f4a7c15ULL);
   h^=h>>33;h*=0xff51afd7ed558ccdULL;h^=h>>33;h*=0xc4ceb9fe1a85ec53ULL;h^=h>>33;
   size_t i=h&(slots.size()-1);
   while(slots[i].generation==generation){
    if(slots[i].xy==xy && slots[i].color==color){
     return false;
    }
    i=(i+1)&(slots.size()-1);
   }
   slots[i]={xy,color,generation};++count;return true;
  }
  size_t size()const{return count;}
  void clear(){count=0;outside.clear();if(++generation==0){for(auto& s:slots)s.generation=0;generation=1;}}
 };
 std::array<PreviewSet,2> previews;
 static_assert(sizeof(Vertex)==12&&sizeof(Tile)==28&&sizeof(FillCommand)==28);

 std::array<Bucket,3*32*32> buckets;
 // The low bits prefer the first bucket on ties, as std::max_element did.
 // Keeping the ranks contiguous allows a vectorized maximum reduction.
 static constexpr unsigned bucketMask=4095;
 std::array<uint32_t,3*32*32> ranks{};
 // Scores only increase between flushes. Recompute just the affected
 // 64-cell group when its winning bucket is emptied.
 std::array<uint32_t,48> peaks{};
 size_t uniformPackets=0, mixedPackets=0, pressureFlushes=0;
 std::vector<Tile> tiles;
 bool ordered = false, compactLines = false;
 // Tile data stays contiguous on disk. Only the draw index is reordered.
 std::vector<std::vector<Tile>> spatialOrder;
 // Thick strokes are multiple Vulkan instances. A mixed packet paints
 // the outer rings over unrelated colors according to packet boundaries.
 // Isolate each wide ink and keep ordinary one-pixel lines in one run.
 static uint32_t strokeGroup(uint32_t color) {
  const unsigned weight = (255u - (color >> 24)) >> 3;
  return (weight >= 8 && weight <= 23) || weight == 31 ? color : 0;
 }
 std::vector<Vertex> scratch;
 struct Run { uint32_t stroke; size_t count, offset; };
 std::vector<Run> runs;
 std::unordered_map<uint32_t,size_t> runIds;
 // Reserve most of the one-million-command budget for fills, instances
 // and base tiles even for files that assign a unique color to every edge.
 size_t extraStrokeRuns = 0;
 const std::vector<Vertex>& splitStrokes(const std::vector<Vertex>& v) {
  // Runs already contiguous in the input need only a tile boundary.
  bool regroup = false;
  runs.clear();
  runIds.clear();
  uint32_t last = strokeGroup(v.front().color);
  runs.push_back({last, 2, 0});
  size_t index = 0;
  for(size_t i = 2; i < v.size(); i += 2) {
   const auto stroke = strokeGroup(v[i].color);
   if(stroke != last) {
    if(runs.size() == 1) runIds.emplace(last,0);
    auto slot = runIds.try_emplace(stroke, runs.size());
    if(slot.second) runs.push_back({stroke,0,0});
    else regroup = true;
    index = slot.first->second;
    last = stroke;
   }
   runs[index].count += 2;
   runs[index].offset = i;
  }
  if(runs.size() == 1) return v;
  if(extraStrokeRuns + runs.size() - 1 > 65536) {
   runs.assign(1,Run{0,v.size(),0});
   return v;
  }
  extraStrokeRuns += runs.size() - 1;
  if(!regroup) return v;
  // Preserve the last visible ink for repeated crossings without creating
  // one GPU draw per color transition. offset holds the last pair until
  // the final packet order is known.
  std::sort(runs.begin(),runs.end(),[](const Run& a,const Run& b){
   return a.offset < b.offset;
  });
  for(size_t i=0;i<runs.size();++i) runIds.at(runs[i].stroke)=i;
  size_t end = 0;
  for(auto& run : runs) { run.offset = end; end += run.count; }
  scratch.resize(v.size());
  // Move each contiguous span once. The writer consumes scratch directly.
  for(size_t i=0; i<v.size();) {
   const auto stroke = strokeGroup(v[i].color);
   size_t next = i+2;
   while(next<v.size() && strokeGroup(v[next].color)==stroke) next+=2;
   auto& run = runs[runIds.at(stroke)];
   std::memcpy(scratch.data()+run.offset,v.data()+i,(next-i)*sizeof(Vertex));
   run.offset += next-i;
   i = next;
  }
  return scratch;
 }
 // The last occurrence of an identical opaque edge wins, even if a
 // different color or layer crossed it. Earlier copies in another flush
 // are harmless. Include the material ID so each owner remains switchable.
 void compactPreview(std::vector<Vertex>& vertices, int level) {
  auto& seen = previews[level];
  seen.clear();
  size_t write = vertices.size();
  for(size_t end = vertices.size(); end > 0; end -= 2) {
   const Vertex a = vertices[end-2], b = vertices[end-1];
   if(!seen.insert(a,b)) continue;
   vertices[--write] = b;
   vertices[--write] = a;
  }
  if(write) vertices.erase(vertices.begin(), vertices.begin()+write);
 }
 std::vector<FillCommand> commands;
 std::ofstream lines,fills;
 compact_line::Writer chains;
 std::string path;
 double cx,cy,scale;
 int32_t vertices=0,fillVertices=0;
 size_t buffered=0;
 FillCommand fillRun{-1,0,0,INFINITY,INFINITY,-INFINITY,-INFINITY};
 // Preserve the original command boundaries independently of disk writes.
 static constexpr int fillRunLimit = 384;
 std::array<Vertex,fillRunLimit*32> fillBuffer;
 size_t bufferedFills = 0;
 public:
 static uint32_t rgba(uint32_t ink,bool flags){
  // Alpha low bits retain contrast and snap semantics. Higher bits store
  // inverted lineweight so existing unweighted vertices remain compatible.
  unsigned alpha=(ink&0x1000000)?254:255;
  // Both snap bits together identify tessellated analytic curves.
  if(flags || (ink>>27)>=30)alpha-=((ink>>27)*8)+((ink>>24)&6u);
  return ((ink>>16)&255)|(ink&0xff00)|((ink&255)<<16)|(alpha<<24);
 }
 private:
 template<class Section>
 static void tileBounds(Section& tile, const Vertex* points) {
  int j=0;
#if defined(__aarch64__)
  // Deinterleave four XY pairs per load. Ink bits never enter FP arithmetic.
  static_assert(sizeof(Vertex)==3*sizeof(float));
  if(tile.count>=16) {
   auto l=vdupq_n_f32(INFINITY), b=l, r=vdupq_n_f32(-INFINITY), t=r;
   for(;j+4<=tile.count;j+=4) {
    const auto v=vld3q_f32(reinterpret_cast<const float*>(points+j));
    l=vminnmq_f32(l,v.val[0]); b=vminnmq_f32(b,v.val[1]);
    r=vmaxnmq_f32(r,v.val[0]); t=vmaxnmq_f32(t,v.val[1]);
   }
   const float x0=vminnmvq_f32(l), y0=vminnmvq_f32(b);
   const float x1=vmaxnmvq_f32(r), y1=vmaxnmvq_f32(t);
   // Scalar min/max retains the first sign on tied zero coordinates.
   if(x0==0 || y0==0 || x1==0 || y1==0) j=0;
   else { tile.l=x0; tile.b=y0; tile.r=x1; tile.t=y1; }
  }
#endif
  for(;j<tile.count;++j) {
   const auto& p=points[j];
   tile.l=std::min(tile.l,p.x);tile.b=std::min(tile.b,p.y);
   tile.r=std::max(tile.r,p.x);tile.t=std::max(tile.t,p.y);
  }
 }
 void flush(int id){auto& v=buckets[id].vertices;if(v.empty())return;
  buffered -= v.size();
  if(ordered && id < 2048) compactPreview(v, id/1024);
  if(int64_t(vertices)+v.size()>(INT32_MAX-32)/12)throw std::runtime_error("Vertex section file exceeds supported size");
  const bool split = ordered && buckets[id].mixed;
  if(split) ++mixedPackets;
  else {
   ++uniformPackets;
   runs.assign(1, Run{0,v.size(),0});
  }
  const auto& output = split ? splitStrokes(v) : v;
  int first = 0;
  for(const auto& run : runs) {
   Tile tile{id/1024,vertices+first,int32_t(run.count),INFINITY,INFINITY,-INFINITY,-INFINITY};
   tileBounds(tile,output.data()+first);
   if(ordered) spatialOrder[id].push_back(tile);
   else tiles.push_back(tile);
   first += tile.count;
  }
  if(compactLines) {
   char encoded[2048*compact_line::disk];
   const auto size=chains.encode(encoded,output.data(),output.size()/2);
   lines.write(encoded,size);
  } else lines.write(reinterpret_cast<const char*>(output.data()),output.size()*sizeof(Vertex));
  if(!lines)throw std::runtime_error("Tile write failed");
  vertices+=v.size();
  v.clear();
  auto& peak = peaks[id/64];
  const bool refresh = peak == ranks[id];
  ranks[id] = 0;
  if(refresh) {
   auto begin = ranks.begin() + id/64*64;
   peak = *std::max_element(begin,begin+64);
  }

 }
 // Compute the tile on the producer. The ordered writer only mutates buckets.
 static int bucketId(int level,Vertex a,Vertex b){
#if defined(__aarch64__)
  // Evaluate both midpoint coordinates in double, with the same power-of-two
  // scaling and truncation as the scalar tile selector.
  const float64x2_t sum = vaddq_f64(float64x2_t{a.x,a.y},float64x2_t{b.x,b.y});
  const auto cell = vaddq_f64(vmulq_n_f64(sum,8.),vdupq_n_f64(16.));
  const auto index = vqmovn_u64(vcvtq_u64_f64(vminq_f64(cell,vdupq_n_f64(31.))));
  return level*1024+int(index[1]*32+index[0]);
#else
  const int x=int(std::clamp(((double(a.x)+b.x)*.25+.5)*32,0.0,31.0));
  const int y=int(std::clamp(((double(a.y)+b.y)*.25+.5)*32,0.0,31.0));
  return level*1024+y*32+x;
#endif
 }
 // Endpoints always share the same color, including rounded LOD edges.
 struct Pair {
  float x,y,u,v;
  uint32_t color;
  int bucket;
  Pair(int level,Vertex a,Vertex b)
      :x(a.x),y(a.y),u(b.x),v(b.y),color(a.color),bucket(bucketId(level,a,b)){}
 };
 static_assert(sizeof(Pair)==24);
 // A contiguous run may stop only before a bucket change or a flush.
 // No intervening bucket observes the intermediate scores.
 void appendRun(const Pair* pairs,size_t count){
  while(count){
   const int id=pairs->bucket;
   auto& bucket=buckets[id];
   auto& v=bucket.vertices;
   const size_t limit=std::min({count,(4096-v.size())/2,(524288-buffered)/2});
   size_t take=1;
   while(take<limit && pairs[take].bucket==id) ++take;
   const size_t start=v.size();
   if(start+2*take>v.capacity())
    v.reserve(std::min<size_t>(4096,std::max({start+2*take,size_t(64),start*2})));
   if(ordered && !start){
    bucket.stroke=strokeGroup(pairs->color);
    bucket.mixed=false;
   }
   v.resize(start+2*take);
   auto dst=v.data()+start;
   for(size_t i=0;i<take;++i){
    const auto& p=pairs[i];
    if(ordered && strokeGroup(p.color)!=bucket.stroke)bucket.mixed=true;
    *dst++={p.x,p.y,p.color};
    *dst++={p.u,p.v,p.color};
   }
   pairs+=take;
   count-=take;
   buffered+=2*take;
   if(v.size()>=4096)flush(id);
   else {
    ranks[id]=(uint32_t(v.size())<<12)|(bucketMask-id);
    peaks[id/64]=std::max(peaks[id/64],ranks[id]);
   }
   if(buffered>=524288){
    ++pressureFlushes;
    const auto largest=*std::max_element(peaks.begin(),peaks.end());
    flush(int(bucketMask-(largest&bucketMask)));
   }
  }
 }
 shared_fill::Writer bands;
 void writeFillBuffer(bool finalBatch=false){
  if(!bufferedFills)return;
  static_assert(sizeof(Vertex) * 3 == compact_fill::gpu);
  std::array<char,fillRunLimit*32/3*compact_fill::disk> encoded;
  size_t count=bufferedFills/3;
  if(compactLines && !finalBatch) count-=count%shared_fill::group;
  size_t bytes=count*compact_fill::disk;
  if(compactLines) bytes=bands.encode(encoded.data(),fillBuffer.data(),count);
  else compact_fill::pack(encoded.data(),fillBuffer.data(),count);
  fills.write(encoded.data(),bytes);
  if(!fills)throw std::runtime_error("Fill write failed");
  bufferedFills-=3*count;
  if(bufferedFills) std::memmove(fillBuffer.data(),fillBuffer.data()+3*count,bufferedFills*sizeof(Vertex));
 }
 void flushFill(){
  if(!fillRun.count)return;
  tileBounds(fillRun,fillBuffer.data()+bufferedFills);
  bufferedFills+=fillRun.count;
  commands.push_back(fillRun);
  fillRun={-1,fillVertices,0,INFINITY,INFINITY,-INFINITY,-INFINITY};
  if(bufferedFills+fillRunLimit>fillBuffer.size())writeFillBuffer();
 }
 private:
 struct Writer {
  DirectSections* owner;
  void operator()(const Pair& pair)const{owner->appendRun(&pair,1);}
  void operator()(const Pair* input,size_t count)const{owner->appendRun(input,count);}
 };
 // Declared last so an exceptional exit joins before destroying any storage.
 OrderedBatch<Pair,Writer> batches;
 public:
 void useStableOrder(bool compact = false) {
  compactLines = compact;
  ordered = true;
  spatialOrder.resize(buckets.size());
  for(auto& preview : previews) preview.limitToTile();
 }
 void finishLines() {
  batches.finish();
  if(!ordered || spatialOrder.empty()) return;
  for(int id=0; id<int(buckets.size()); ++id) flush(id);
  for(const auto& cell : spatialOrder)
   tiles.insert(tiles.end(), cell.begin(), cell.end());
  spatialOrder.clear();
 }
 std::string packetReport()const{
  return R"(,"uniformPackets":)"+std::to_string(uniformPackets)+
         R"(,"mixedPackets":)"+std::to_string(mixedPackets)+
         R"(,"pressureFlushes":)"+std::to_string(pressureFlushes)+
         R"(,"inkSaved":)"+std::to_string(bands.inkSaved)+
         R"(,"edgeSaved":)"+std::to_string(bands.edgeSaved)+
         R"(,"writerWaitMs":)"+std::to_string(batches.waitMs());
 }
 DirectSections(const std::string& name,double x,double y,double s,bool parallel=false):path(name),cx(x),cy(y),scale(s),batches(parallel,Writer{this}){
  lines.open(path+".tiles.part",std::ios::binary);fills.open(path+".fill.part",std::ios::binary);
  char header[32]{};lines.write(header,32);fills.write(header,4);
  if(!lines||!fills)throw std::runtime_error("Cannot initialize section storage");
 }
 struct NormalizedLine { float x,y,u,v; uint32_t color; };
 NormalizedLine normalize(double x,double y,double u,double v,uint32_t ink)const{
  const auto color=rgba(ink,true);
#if defined(__aarch64__)
  // Keep the same double subtraction/division and one conversion to float.
  const float64x2_t center={cx,cy}, divisor=vdupq_n_f64(scale);
  const auto first=vcvt_f32_f64(vdivq_f64(vsubq_f64(float64x2_t{x,y},center),divisor));
  const auto last=vcvt_f32_f64(vdivq_f64(vsubq_f64(float64x2_t{u,v},center),divisor));
  return {first[0],first[1],last[0],last[1],color};
#else
  return {float((x-cx)/scale),float((y-cy)/scale),float((u-cx)/scale),float((v-cy)/scale),color};
#endif
 }
 NormalizedLine connected(const NormalizedLine& prior,double u,double v,uint32_t ink)const{
#if defined(__aarch64__)
  const auto end=vcvt_f32_f64(vdivq_f64(vsubq_f64(float64x2_t{u,v},float64x2_t{cx,cy}),vdupq_n_f64(scale)));
  return {prior.u,prior.v,end[0],end[1],rgba(ink,true)};
#else
  return {prior.u,prior.v,float((u-cx)/scale),float((v-cy)/scale),rgba(ink,true)};
#endif
 }
 void line(double x,double y,double u,double v,uint32_t ink){
  line(normalize(x,y,u,v,ink));
 }
#if defined(__aarch64__)
 private:
 // Cursor belongs to the single preview producer. Integer keys distinguish
 // both signs of zero and preserve the pre-sort endpoint order.
 uint64_t previousStart=0, previousEnd=0;
 float32x4_t roundedStart{},roundedEnd{};
 bool havePrevious=false;
 public:
#endif
 void line(const NormalizedLine& edge){
  Vertex a{edge.x,edge.y,edge.color},b{edge.u,edge.v,edge.color};
#if defined(__aarch64__)
  const float32x4_t endpoints={a.x,a.y,b.x,b.y};
#endif
  batches.push({2,a,b});
  // Full detail and the selection index still receive this exact edge.
  // Most dense strokes occupy a single cell in BOTH previews. Check both
  // grids independently: a fine cell can straddle a coarse rounding boundary.
#if defined(__aarch64__)
  const auto bits=vreinterpretq_u64_f32(endpoints);
  const auto grid=float32x4_t{512.f,512.f,4096.f,4096.f};
  auto rounded=[&](float32x2_t point) {
   return vrndaq_f32(vmulq_f32(vcombine_f32(point,point),grid));
  };
  const auto start=havePrevious && bits[0]==previousEnd ? roundedEnd :
                   havePrevious && bits[0]==previousStart ? roundedStart : rounded(vget_low_f32(endpoints));
  const auto end=havePrevious && bits[1]==previousEnd ? roundedEnd : rounded(vget_high_f32(endpoints));
  previousStart=bits[0];previousEnd=bits[1];havePrevious=true;
  roundedStart=start;roundedEnd=end;
  const auto collapsed=vceqq_f32(start,end);
  if(vminvq_u32(collapsed)) return;
#endif
  for(int level=0;level<2;level++){float resolution=level?4096:512;auto p=a,q=b;
#if defined(__aarch64__)
   // FRINTA rounds halfway values away from zero, like std::round.
   const auto pair=level ? vcombine_f32(vget_high_f32(start),vget_high_f32(end))
                         : vcombine_f32(vget_low_f32(start),vget_low_f32(end));
   const auto rounded=vmulq_n_f32(pair,1.f/resolution);
   p.x=rounded[0];p.y=rounded[1];q.x=rounded[2];q.y=rounded[3];
#else
   p.x=std::round(p.x*resolution)/resolution;p.y=std::round(p.y*resolution)/resolution;q.x=std::round(q.x*resolution)/resolution;q.y=std::round(q.y*resolution)/resolution;
#endif
   if(p.x==q.x&&p.y==q.y)continue;
   if(p.x>q.x||(p.x==q.x&&p.y>q.y))std::swap(p,q);
   if(ordered || previews[level].insert(p,q))batches.push({level,p,q});
   // Bound preview dedup memory. Full-detail vertices above are never deduplicated.
   if(!ordered && previews[level].size()>262144)previews[level].clear();
  }
 }
 void triangle(const double* p,uint32_t ink){
  if(int64_t(fillVertices)+3>(INT32_MAX-4)/12)throw std::runtime_error("Fill section file exceeds supported size");
  const auto color=rgba(ink,false);
  auto* dst=fillBuffer.data()+bufferedFills+fillRun.count;
  for(int i=0;i<3;i++){
#if defined(__aarch64__)
   const auto xy=vsubq_f64(vld1q_f64(p+2*i),float64x2_t{cx,cy});
   const auto point=vcvt_f32_f64(vdivq_f64(xy,vdupq_n_f64(scale)));
   dst[i]={point[0],point[1],color};
#else
   dst[i]={float((p[i*2]-cx)/scale),float((p[i*2+1]-cy)/scale),color};
#endif
  }
  fillRun.count+=3;
  fillVertices+=3;
  if(fillRun.count==fillRunLimit)flushFill();
 }
 void instance(int index){flushFill();commands.push_back({index,0,0,0,0,0,0});}
 void finish(double finalX,double finalY,double finalScale){
  finishLines();
  for(int id=0;id<int(buckets.size());id++)flush(id);
  flushFill();
  writeFillBuffer(true);
  if(!bands.pages.empty())
   fills.write(reinterpret_cast<const char*>(bands.pages.data()),bands.pages.size()*sizeof(shared_fill::Page));

  int32_t header[]{0x43475431,2,vertices,int32_t(tiles.size())};float frame[]{float(scale/finalScale),float((cx-finalX)/finalScale),float((cy-finalY)/finalScale)};
  if(!chains.pages.empty()) {
   lines.write(reinterpret_cast<const char*>(chains.pages.data()),chains.pages.size()*sizeof(compact_line::Page));
   lines.write(reinterpret_cast<const char*>(&chains.count),4);
  }
  lines.seekp(0);lines.write((char*)header,sizeof(header));lines.write((char*)frame,sizeof(frame));const int32_t layout=compactLines ? 22 : 0;
  lines.write(reinterpret_cast<const char*>(&layout),4);
  fills.seekp(0);
  // Negative vertex count tags the compact layout. Draw indices stay in vertices.
  // Counts are multiples of three. Remainder one marks the shared-edge footer.
  const int32_t tag = -fillVertices - int(!bands.pages.empty());
  fills.write(reinterpret_cast<const char*>(&tag),4);
  std::ofstream index(path+".tileindex.part",std::ios::binary),order(path+".fillorder.part",std::ios::binary);
  index.write((char*)tiles.data(),tiles.size()*sizeof(Tile));order.write((char*)commands.data(),commands.size()*sizeof(FillCommand));
  lines.flush();fills.flush();index.flush();order.flush();
  lines.close();fills.close();index.close();order.close();
  if(!lines||!fills||!index||!order)throw std::runtime_error("Section storage full");
  for(auto suffix:{".tiles",".fill",".tileindex",".fillorder"})if(std::rename((path+suffix+".part").c_str(),(path+suffix).c_str()))throw std::runtime_error("Cannot commit sections");
 }
};
