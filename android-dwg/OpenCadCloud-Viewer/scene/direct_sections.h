#pragma once
#if defined(__aarch64__)
#include <arm_neon.h>
#endif
#include <fstream>
#include "ordered_batch.h"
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
#include "gpu_materials.h"

// One pass from clipped primitives to final vertex sections. Coordinates use a
// provisional frame; a small root transform fits the final visible bounds,
// avoiding another full geometry read/normalize/write pass.
class DirectSections {
 struct Vertex {float x,y;uint32_t color;};
 struct Tile {int32_t level,first,count;float l,b,r,t;};
 struct FillCommand {int32_t instance,first,count;float l,b,r,t;};
 struct Bucket {std::vector<Vertex> vertices;};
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
 std::vector<Tile> tiles;
 bool ordered = false;
 // Tile data stays contiguous on disk. Only the draw index is reordered.
 struct StrokeTile { Tile tile; uint32_t stroke; };
 std::vector<std::vector<StrokeTile>> spatialOrder;
 const cad_layers::GpuMaterials* palette = nullptr;
 // Thick strokes are multiple Vulkan instances. A mixed packet paints
 // the outer rings over unrelated colors according to packet boundaries.
 // Isolate each wide ink and keep ordinary one-pixel lines in one run.
 static uint32_t strokeGroup(uint32_t color) {
  const unsigned weight = (255u - (color >> 24)) >> 3;
  return (weight >= 8 && weight <= 23) || weight == 31 ? color : 0;
 }
 uint32_t strokeOrder(uint32_t color) const {
  if(!color) return 0;
  const auto id = ((color & 255) << 16) | (color & 0xff00) | ((color >> 16) & 255);
  const auto rgb = palette ? palette->originalInk(id) : id;
  return (~color & 0xff000000u) | rgb;
 }
 std::vector<Vertex> scratch;
 struct Run { uint32_t stroke; size_t count, offset; };
 std::vector<Run> runs;
 std::unordered_map<uint32_t,size_t> runIds;
 // Reserve most of the one-million-command budget for fills, instances
 // and base tiles even for files that assign a unique color to every edge.
 size_t extraStrokeRuns = 0;
 void splitStrokes(std::vector<Vertex>& v) {
  runs.clear();
  runIds.clear();
  uint32_t last = strokeGroup(v.front().color);
  runs.push_back({last, 2, 0});
  size_t index = 0;
  for(size_t i = 2; i < v.size(); i += 2) {
   const auto stroke = strokeGroup(v[i].color);
   if(stroke != last) {
    if(runs.size() == 1) runIds.emplace(last,0);
    auto slot = runIds.emplace(stroke, runs.size());
    if(slot.second) runs.push_back({stroke,0,0});
    index = slot.first->second;
    last = stroke;
   }
   runs[index].count += 2;
  }
  if(runs.size() == 1) return;
  if(extraStrokeRuns + runs.size() - 1 > 65536) {
   runs.assign(1,Run{0,v.size(),0});
   return;
  }
  extraStrokeRuns += runs.size() - 1;
  size_t end = 0;
  for(auto& run : runs) { run.offset = end; end += run.count; }
  scratch.resize(v.size());
  for(size_t i=0; i<v.size(); i+=2) {
   auto& run = runs[runIds.at(strokeGroup(v[i].color))];
   scratch[run.offset++] = v[i];
   scratch[run.offset++] = v[i+1];
  }
  std::copy(scratch.begin(),scratch.end(),v.begin());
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
 std::string path;
 double cx,cy,scale;
 int32_t vertices=0,fillVertices=0;
 size_t buffered=0;
 FillCommand fillRun{-1,0,0,INFINITY,INFINITY,-INFINITY,-INFINITY};
 // One ordered draw command per write, including short runs before inserts.
 std::array<Vertex,384> fillBuffer;
 public:
 static uint32_t rgba(uint32_t ink,bool flags){
  // Alpha low bits retain contrast and snap semantics. Higher bits store
  // inverted lineweight so existing unweighted vertices remain compatible.
  unsigned alpha=(ink&0x1000000)?254:255;
  if(flags || (ink>>27)>=30)alpha-=((ink>>27)*8)+((ink&0x2000000)?2:(ink&0x4000000)?4:0);
  return ((ink>>16)&255)|(ink&0xff00)|((ink&255)<<16)|(alpha<<24);
 }
 private:
 void flush(int id){auto& v=buckets[id].vertices;if(v.empty())return;
  buffered -= v.size();
  if(ordered && id < 2048) compactPreview(v, id/1024);
  if(int64_t(vertices)+v.size()>(INT32_MAX-32)/12)throw std::runtime_error("Vertex section file exceeds supported size");
  if(ordered) splitStrokes(v);
  else runs.assign(1,Run{0,v.size(),0});
  int first = 0;
  for(const auto& run : runs) {
   Tile tile{id/1024,vertices+first,int32_t(run.count),INFINITY,INFINITY,-INFINITY,-INFINITY};
   for(int j=0; j<tile.count; ++j) {
    auto p=v[first+j];
    tile.l=std::min(tile.l,p.x);tile.b=std::min(tile.b,p.y);
    tile.r=std::max(tile.r,p.x);tile.t=std::max(tile.t,p.y);
   }
   if(ordered) spatialOrder[id].push_back({tile,run.stroke});
   else tiles.push_back(tile);
   first += tile.count;
  }
  lines.write((char*)v.data(),v.size()*sizeof(Vertex));
  if(!lines)throw std::runtime_error("Tile write failed");
  vertices+=v.size();v.clear();ranks[id]=0;

 }
 void append(int level,Vertex a,Vertex b){
  int x=int(std::clamp(((double(a.x)+b.x)*.25+.5)*32,0.0,31.0)),y=int(std::clamp(((double(a.y)+b.y)*.25+.5)*32,0.0,31.0));
  int id=level*1024+y*32+x;auto& v=buckets[id].vertices;v.push_back(a);v.push_back(b);buffered+=2;
  if(v.size()>=4096)flush(id);
  else ranks[id]=(uint32_t(v.size())<<12)|(bucketMask-id);
  if(buffered>=524288){
   uint32_t largest=0;
   for(auto rank:ranks)largest=std::max(largest,rank);
   flush(int(bucketMask-(largest&bucketMask)));
  }
 }
 void flushFill(){
  if(!fillRun.count)return;
  fills.write(reinterpret_cast<const char*>(fillBuffer.data()),fillRun.count*sizeof(Vertex));
  if(!fills)throw std::runtime_error("Fill write failed");
  commands.push_back(fillRun);
  fillRun={-1,fillVertices,0,INFINITY,INFINITY,-INFINITY,-INFINITY};
 }
 private:
 // Endpoints always share the same color, including rounded LOD edges.
 struct Pair {
  float x,y,u,v;
  uint32_t color;
  int level;
  Pair(int level,Vertex a,Vertex b)
      :x(a.x),y(a.y),u(b.x),v(b.y),color(a.color),level(level){}
 };
 static_assert(sizeof(Pair)==24);
 struct Writer {
  DirectSections* owner;
  void operator()(const Pair& pair)const{owner->append(pair.level,{pair.x,pair.y,pair.color},{pair.u,pair.v,pair.color});}
 };
 // Declared last so an exceptional exit joins before destroying any storage.
 OrderedBatch<Pair,Writer> batches;
 public:
 void useStableOrder(const cad_layers::GpuMaterials* materials = nullptr) {
  palette = materials;
  ordered = true;
  spatialOrder.resize(buckets.size());
  for(auto& preview : previews) preview.limitToTile();
 }
 void finishLines() {
  batches.finish();
  if(!ordered || spatialOrder.empty()) return;
  // All line materials are now immutable until fill and snap export begins.
  for(int id=0; id<int(buckets.size()); ++id) flush(id);
  for(auto& cell : spatialOrder) {
   for(auto& entry : cell) entry.stroke = strokeOrder(entry.stroke);
   std::stable_sort(cell.begin(),cell.end(),[](const StrokeTile& a, const StrokeTile& b) {
    return a.stroke < b.stroke;
   });
   for(auto& entry : cell) tiles.push_back(entry.tile);
  }
  spatialOrder.clear();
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
 void line(double x,double y,double u,double v,uint32_t ink){
  line(normalize(x,y,u,v,ink));
 }
 void line(const NormalizedLine& edge){
  Vertex a{edge.x,edge.y,edge.color},b{edge.u,edge.v,edge.color};
#if defined(__aarch64__)
  const float32x4_t endpoints={a.x,a.y,b.x,b.y};
#endif
  batches.push({2,a,b});
  for(int level=0;level<2;level++){float resolution=level?4096:512;auto p=a,q=b;
#if defined(__aarch64__)
   // FRINTA rounds halfway values away from zero, like std::round.
   const auto rounded=vmulq_n_f32(vrndaq_f32(vmulq_n_f32(endpoints,resolution)),1.f/resolution);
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
  for(int i=0;i<3;i++){
   auto& vertex=fillBuffer[fillRun.count++];
   vertex={float((p[i*2]-cx)/scale),float((p[i*2+1]-cy)/scale),color};
   fillRun.l=std::min(fillRun.l,vertex.x);
   fillRun.b=std::min(fillRun.b,vertex.y);
   fillRun.r=std::max(fillRun.r,vertex.x);
   fillRun.t=std::max(fillRun.t,vertex.y);
  }
  fillVertices+=3;
  if(fillRun.count==fillBuffer.size())flushFill();
 }
 void instance(int index){flushFill();commands.push_back({index,0,0,0,0,0,0});}
 void finish(double finalX,double finalY,double finalScale){
  finishLines();
  for(int id=0;id<int(buckets.size());id++)flush(id);flushFill();

  int32_t header[]{0x43475431,2,vertices,int32_t(tiles.size())};float frame[]{float(scale/finalScale),float((cx-finalX)/finalScale),float((cy-finalY)/finalScale)};
  lines.seekp(0);lines.write((char*)header,sizeof(header));lines.write((char*)frame,sizeof(frame));fills.seekp(0);fills.write((char*)&fillVertices,4);
  std::ofstream index(path+".tileindex.part",std::ios::binary),order(path+".fillorder.part",std::ios::binary);
  index.write((char*)tiles.data(),tiles.size()*sizeof(Tile));order.write((char*)commands.data(),commands.size()*sizeof(FillCommand));
  lines.flush();fills.flush();index.flush();order.flush();
  lines.close();fills.close();index.close();order.close();
  if(!lines||!fills||!index||!order)throw std::runtime_error("Section storage full");
  for(auto suffix:{".tiles",".fill",".tileindex",".fillorder"})if(std::rename((path+suffix+".part").c_str(),(path+suffix).c_str()))throw std::runtime_error("Cannot commit sections");
 }
};
