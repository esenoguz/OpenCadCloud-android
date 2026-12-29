#include "scene/scene.h"
#include "scene/snap_attributes.h"
#include "simple_plan.h"
#include "large_scene.h"
#include "scene/conditional_masks.h"
#include <sys/resource.h>
#ifdef __ANDROID__
#include <sys/mman.h>
#endif
#include <future>
#include <thread>
#include <chrono>
#include "geometry/point_marker.h"
#include "platform_log.h"
#include "scene/render_tiles.h"
#include "scene/direct_sections.h"
#include "scene/layer_visibility.h"

using Clock = std::chrono::steady_clock;

void Scene::drawPoint(CadVector node, Mat m, SceneLayer* layer) {
  snap(m, node.x, node.y, 7, node.z);
  if (cad_layers::isDefpoints(*dwg, layer)) return;
  const auto center = transform(m, node);
  if (!visibleDepth(center)) return;
  const auto& header = *dwg;
  if (point_marker::screenSized(header.pointSize) || header.pointMode == 1) {
    if (!point_marker::supported(header.pointMode)) skipped["POINT_unsupported_mode"]++;
    marker(center.x, center.y, materials.pack(ink));
    return;
  }
  // The symbol is visual only. Keep the original node as its sole snap.
  const bool previous = snapExcluded, crossing = leaderCrossing;
  snapExcluded = true;
  leaderCrossing = false;
  m.x = center.x;
  m.y = center.y;
  m.z = center.z;
  auto stroke = [&](double x, double y, double u, double v) { line(m, x, y, u, v); };
  if (!point_marker::draw(header.pointMode, header.pointSize / 2, stroke))
    skipped["POINT_unsupported_mode"]++;
  snapExcluded = previous;
  leaderCrossing = crossing;
}

// Overlap ordered tile generation with traversal. The reader sees only flushed,
// complete frames. The original spool stays authoritative until the camera and
// every potential late occluder have been checked. No speculative frame is shown.
class EarlyLines {
  using File = std::unique_ptr<FILE,decltype(&std::fclose)>;
  File input{nullptr,std::fclose};
  std::unique_ptr<DirectSections> output;
  std::mutex mutex;
  std::condition_variable changed;
  size_t ready=0;
  uint64_t publishedBytes=0;
#ifdef __ANDROID__
  // Only map the immutable prefix of this private append-only file.
  // The final frame and any unavailable mapping use the ordinary reader.
  struct Window {
    void* data=MAP_FAILED;
    size_t size=0;
    uint64_t base=0;
    ~Window(){ if(data!=MAP_FAILED) munmap(data,size); }
    const uint8_t* frame(int fd,uint64_t offset,uint64_t end){
      if(end<=offset+line_spool::maxBytes+12)return nullptr;
      if(data==MAP_FAILED || offset+line_spool::maxBytes+12>base+size){
        if(data!=MAP_FAILED)munmap(data,size);
        base=offset & ~uint64_t(65535);
        size=std::min<uint64_t>(end-base,16u<<20);
        data=mmap(nullptr,size,PROT_READ,MAP_PRIVATE,fd,base);
        if(data==MAP_FAILED)return nullptr;
      }
      return static_cast<const uint8_t*>(data)+(offset-base);
    }
  };
#endif
  bool closed=false;
  std::future<void> job;

  void run(){
    line_spool::Reader reader;
    size_t done=0;
#ifdef __ANDROID__
    Window window;
    bool seek=false;
#endif
    for(;;){
      std::unique_lock<std::mutex> lock(mutex);
      changed.wait(lock,[&]{return closed || ready>done;});
      const auto limit=ready;
#ifdef __ANDROID__
      const auto bytes=publishedBytes;
#endif
      lock.unlock();
      if(limit==done)break;
      while(done<limit){
        const auto count=std::min(line_spool::rows,limit-done);
        DirectSections::NormalizedLine prior{};
        auto consume=[&](const RawLine& row,bool connected){
          const auto& p=row.p;
          prior=connected ? output->connected(prior,p[2],p[3],row.ink)
                          : output->normalize(p[0],p[1],p[2],p[3],row.ink);
          output->line(prior);
        };
#ifdef __ANDROID__
        const auto offset=reader.consumed();
        const auto* frame=window.frame(fileno(input.get()),offset,bytes);
        if(frame && reader.visitMapped(frame,window.base+window.size-offset,count,consume)){
          seek=true;
          mappedRows+=count;
          done+=count;
          continue;
        }
        if(seek && fseeko(input.get(),offset,SEEK_SET))
          throw std::runtime_error("Temporary line seek failed");
        seek=false;
#endif
        reader.visit(input.get(),count,consume);
        done+=count;
      }
    }
  }
  // Skip entire disjoint groups. Replay only the few frames with a
  // possible mask intersection and reject any change to either endpoint.
  bool unchanged(const std::string& path,const Scene& scene,const CadMaskIndex& index){
    if(scene.masks.empty())return true;
    const auto& groups=scene.packedLines.coverage();
    if(groups.size()!=(ready+line_spool::groupRows-1)/line_spool::groupRows)return false;
    // Use a separate open file description. Seeking on the streaming
    // reader would invalidate its position and stdio read-ahead.
    File probe(std::fopen(path.c_str(),"rb"),std::fclose);
    if(!probe)return false;
    const auto& offsets=scene.packedLines.frameStarts;
    line_spool::Reader reader;
    std::vector<size_t> ids;
    size_t checked=0;
    for(const auto& g:groups){
      const size_t start=checked;
      checked+=line_spool::groupRows;
      if(!index.intersects(g.l,g.b,g.r,g.t,g.order))continue;
      const auto frame=start/line_spool::rows;
      const auto first=frame*line_spool::rows;
      if (std::fseek(probe.get(),long(offsets.at(frame)),SEEK_SET)!=0)return false;
      bool valid=true;
      size_t row=first;
      reader.visit(probe.get(),std::min(line_spool::rows,ready-first),[&](const RawLine& line,bool){
        const size_t i=row++;
        if(!valid || i<start || i>=checked)return;
        const auto& p=line.p;
        index.candidates(std::min(p[0],p[2]),std::min(p[1],p[3]),
                         std::max(p[0],p[2]),std::max(p[1],p[3]),line.order,ids);
        for(auto id:ids){
          const Edge2 edge{p[0],p[1],p[2],p[3]};
          const auto parts=scene.masks[id].clip.line(edge);
          if(parts.size()!=1 || std::memcmp(&edge,&parts.front(),sizeof(edge)) ||
             cad_layers::removedPart(edge,parts)){
            valid=false;
            return;
          }
        }
      });
      if(!valid)return false;
    }
    return true;
  }
 public:
  size_t mappedRows=0;
  bool attempted=false;
  size_t firstRows=0;
  void publish(const std::string& raw,const char* path,Scene& scene,
               double x,double y,double scale,size_t count){
    if(!attempted){
      attempted=true;
      firstRows=count;
      input.reset(std::fopen(raw.c_str(),"rb"));
      if(!input)return;
      output=std::make_unique<DirectSections>(path,x,y,scale,true);
      output->useStableOrder(true);
      try { job=std::async(std::launch::async,[this]{run();}); }
      catch(const std::system_error&){output.reset();input.reset();return;}
    }
    if(!job.valid())return;
    std::lock_guard<std::mutex> lock(mutex);
    publishedBytes=scene.packedLines.bytes();
    ready=count;
    changed.notify_one();
  }
  void close(){
    std::lock_guard<std::mutex> lock(mutex);
    closed=true;
    changed.notify_one();
  }
  ~EarlyLines(){close();if(job.valid())job.wait();}
  DirectSections* verified(const std::string& path,bool fixed,const Scene& scene,const CadMaskIndex& index){
    if(!job.valid())return nullptr;
    if(fixed && ready==scene.segments && unchanged(path,scene,index))return output.get();
    join();
    output.reset();
    return nullptr;
  }
  void join(){
    if(job.valid())job.get();
    input.reset();
  }
};

std::string cadDecode(CadEngineHost& host, const char*, const char* out, int64_t sceneBytes,
                      int64_t, bool parallel, const char* layerOverrides, std::vector<uint8_t> planBytes,
                      const uint8_t* largeData, size_t largeSize) {
 SceneDrawing dwg={};std::string result;
 const std::string raw=std::string(out)+".raw",phase=std::string(out)+".phase",visible=std::string(out)+".visible",visibleFill=std::string(out)+".visiblefill";
 auto stage=[&](const char* name){std::ofstream p(phase);p<<name;__android_log_print(ANDROID_LOG_INFO,"OpenCadCloudStage","%s",name);};
 try{
  const auto selection = cad_layers::parse(layerOverrides);
  if (planBytes.empty() && !largeData) throw std::invalid_argument("ACadRust model packet required");
  auto t=Clock::now();
  stage("decode");
  rusage readerStart{},readerEnd{};
  getrusage(RUSAGE_THREAD,&readerStart);
  SimplePlan plan;
  // The block index is released before the snap worker starts.
  const bool blockView = largeData != nullptr;
  std::optional<LargeScene> large;
  if (largeData) {
    large.emplace(largeData, largeSize);
    large->prepare(dwg);
  } else {
    plan = SimplePlan::parse(planBytes);
    std::vector<uint8_t>().swap(planBytes);
    plan.prepare(dwg);
  }
  __android_log_print(ANDROID_LOG_INFO,"OccReader","reader=ACadRust");
  auto decoded=Clock::now();
  getrusage(RUSAGE_THREAD,&readerEnd);
  auto cpuMicros=[](const rusage& r){return int64_t(r.ru_utime.tv_sec+r.ru_stime.tv_sec)*1000000+r.ru_utime.tv_usec+r.ru_stime.tv_usec;};
  const auto readerCpuMs=(cpuMicros(readerEnd)-cpuMicros(readerStart))/1000;
  stage("geometry");
  Scene scene{};
  const auto layerList = cad_layers::collectAndApply(dwg, selection, scene.materials);
  const uint64_t currentLayerId = dwg.currentLayer;
  scene.host=&host;scene.oleImageBudget=std::max<int64_t>(0,sceneBytes)/4;scene.fills.open(std::string(out)+".fillspool");scene.maxSegments=(INT32_MAX-8)/24;scene.templateBudget=host.templateCacheBytes(std::max<int64_t>(0,sceneBytes)/8);scene.dwg=&dwg;

  // Keep the text instancing cutoff stable across ordinary RAM fluctuations.
  // Device-class ceiling, no upfront allocation. Under memory pressure the
  // smaller scene allowance always wins, even if strokes need to be tiled.
  if (large && sceneBytes >= 512LL * 1024 * 1024) {
    // Allow another half template pool, less one sixteenth for transient
    // allocations. Keep the same cutoff on both sides of small RAM changes.
    const size_t deviceLimit = scene.templateBudget + scene.templateBudget / 2
                               - scene.templateBudget / 16;
    const auto allowance = std::min<size_t>(sceneBytes / 8, deviceLimit);
    // Prefer consistent glyph placement over optional CPU fill retention.
    // Repartition the same combined allowance, including for volatile opens.
    const auto combined = allowance + allowance / 3;
    scene.extraTextBudget = combined >= deviceLimit ? deviceLimit : allowance;
    scene.localFillBudget = combined - scene.extraTextBudget;
  }
  scene.reserveLargeSnapBuffer=sizeof(void*)==8&&sceneBytes>=1024LL*1024*1024;
  if (blockView && scene.reserveLargeSnapBuffer) {
    // Reserve address space only after the drawing proves dense. Physical
    // storage is touched on demand, within one fifth of the scene allowance.
    scene.primaryBudget = std::clamp<size_t>(sceneBytes / 5 / sizeof(Snap) - Scene::recoveredLimit,
                                            2 * Scene::primaryLimit, Scene::maxPrimary);
  }
  // Use at most 1/32 of the scene allowance. Only the large read-only
  // path may grow beyond the original queue, and only as curves arrive.
  const auto curveBytes = std::clamp<int64_t>(sceneBytes / 32, 0, (large ? 40 : 8) * 1024 * 1024);
  scene.curveLimit = curveBytes / sizeof(Scene::OrderedCurve);
  // The broker uses the same storage class for both private scratch streams.
  // Reserve predictive coding for RAM-backed opens.
  const bool compactLines=scene.fills.memoryBacked();
  scene.packedLines.setCompact(compactLines);
  scene.packedLines.trackCoverage(blockView && sceneBytes>=128LL*1024*1024);
  scene.spool.open(raw,std::ios::binary);if(!scene.spool)throw std::runtime_error("Cannot create temporary geometry");
  EarlyLines early;
  if(large && parallel && selection.ordered && !compactLines &&
     sceneBytes>=512LL*1024*1024 && std::thread::hardware_concurrency()>=6 &&
     (selection.fixedFrame() || large->camera)){
    const bool fixed=selection.fixedFrame();
    const double x=fixed ? selection.cx : large->camera->x;
    const double y=fixed ? selection.cy : large->camera->y;
    const double span=fixed ? selection.scale : large->camera->halfSpan;
    scene.packedLines.onFrames=[&,fixed,x,y,span](size_t count){
      if(count<1048576)return;
      // Bounds only grow. Start preparing lines as soon as a saved view
      // becomes possible. verified() still requires the final frame and masks.
      if(!early.attempted && !fixed &&
         (scene.directFillCount()>count || !std::isfinite(span) || !std::isfinite(x) || !std::isfinite(y) || span<=1e-9 ||
          std::max(scene.maxx-scene.minx,scene.maxy-scene.miny)<=span*4))return;
      early.publish(raw,out,scene,x,y,span,count);
    };
  }
  if (large) large->draw(scene);
  else plan.draw(scene);
  const auto unusedLayers = cad_layers::unusedHandles(dwg, scene.consultedLayers);
  scene.consultedLayers.clear();
  if (large) __android_log_print(ANDROID_LOG_INFO,"OccGeometry",
      "sharedEndpoints=%llu queuedCurves=%zu beforeExportDroppedCurves=%llu",
      (unsigned long long)scene.sharedEndpoints, scene.curves.size(), (unsigned long long)scene.droppedCurves);
  CadMaskIndex maskIndex(scene.masks);
  for(auto& instance:scene.instances){
   if(!maskIndex.intersects(instance.l,instance.b,instance.r,instance.t,instance.order))continue;
   scene.order=instance.order;
   for (const auto& line : instance.mesh->lines)
     scene.emitLine(instance.m, line.x, line.y, line.u, line.v, line.color);
   instance.sharedLines=false;
   instance.sharedFills=false;
  }
  scene.prepareMarkers(maskIndex);
  scene.packedLines.flush();
  scene.spool.close();
  if(!scene.spool)throw std::runtime_error("Temporary geometry close failed");
  if(early.attempted)scene.packedLines.onFrames(scene.segments);
  scene.packedLines.onFrames={};
  early.close();
  auto traversed=Clock::now();
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","spoolBytes=%llu fillBytes=%llu",(unsigned long long)scene.packedLines.bytes(),(unsigned long long)scene.fills.bytes());
  __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudStage","rawLines=%zu rawFills=%zu visited=%u bounds=%g,%g,%g,%g",scene.segments,scene.directFillCount(),scene.visited,scene.minx,scene.miny,scene.maxx,scene.maxy);
  const bool noGeometry = scene.segments == 0 && scene.instances.empty() &&
                          scene.directFillCount() == 0 && scene.oleImages.empty();
  // A verified empty OCC1 model can start a drawing. Never treat an unsupported
  // import or failed traversal as a successfully decoded blank file.
  const bool blankPlan = plan.isBlankAuthored();
  const bool blankExternal = large ? large->isBlankExternal() : plan.isBlankExternal();
  if (noGeometry && !blankPlan && !blankExternal && !scene.skipped.count("hidden_layer"))
    throw std::runtime_error("No supported model-space geometry (prototype subset)");
  if (blankPlan) {
    // A canvas in drawing units, without adding model entities or snap targets.
    scene.minx = scene.miny = -500;
    scene.maxx = scene.maxy = 500;
  } else if (noGeometry) {
    // An empty external model also retains its original extents. Give the layer panel
    // a stable initial view even when there is no visible geometry to fit.
    const auto& low = dwg.extentMin;
    const auto& high = dwg.extentMax;
    if (low.x <= high.x && low.y <= high.y &&
        std::max({std::abs(low.x), std::abs(low.y), std::abs(high.x), std::abs(high.y)}) <= 1e15 &&
        std::max(high.x - low.x, high.y - low.y) > 1e-9) {
      scene.minx = low.x;
      scene.miny = low.y;
      scene.maxx = high.x;
      scene.maxy = high.y;
    } else {
      scene.minx = scene.miny = blankExternal ? -500 : -1;
      scene.maxx = scene.maxy = blankExternal ? 500 : 1;
    }
  }
  if(scene.segments==0&&!scene.instances.empty()){scene.minx=scene.instances[0].l;scene.miny=scene.instances[0].b;scene.maxx=scene.instances[0].r;scene.maxy=scene.instances[0].t;}
  for(auto& i:scene.instances){scene.minx=std::min(scene.minx,i.l);scene.miny=std::min(scene.miny,i.b);scene.maxx=std::max(scene.maxx,i.r);scene.maxy=std::max(scene.maxy,i.t);}
  for(auto& image:scene.oleImages)for(auto& poly:image.polygons)for(auto p:poly){scene.minx=std::min(scene.minx,p.x);scene.miny=std::min(scene.miny,p.y);scene.maxx=std::max(scene.maxx,p.x);scene.maxy=std::max(scene.maxy,p.y);}
  double cx=(scene.minx+scene.maxx)/2,cy=(scene.miny+scene.maxy)/2,scale=std::max({scene.maxx-scene.minx,scene.maxy-scene.miny,1e-9})/2;
  // A distant object can shrink a whole sheet to a few pixels. Accept a
  // tighter working view only when it contains actual drawing features.
  const double viewTwist = large ? large->viewTwist : 0.;
  bool savedView = false;
  auto useWorkingView = [&](double x, double y, double halfSpan) {
    if (!std::isfinite(halfSpan) || halfSpan <= 1e-9 || scale <= halfSpan * 2 ||
        !std::isfinite(x) || !std::isfinite(y)) return false;
    // Preserve the existing large-scene fast path, including scenes without
    // point candidates. A saved center can also lie in a sheet's blank margin.
    const bool inside = x >= scene.minx && x <= scene.maxx &&
                        y >= scene.miny && y <= scene.maxy;
    if (!inside || scale <= halfSpan * 8) {
      const auto nearView = [&](const Snap& p) {
        return std::abs(p.x - x) <= halfSpan && std::abs(p.y - y) <= halfSpan;
      };
      if (std::none_of(scene.snaps.begin(), scene.snaps.end(), nearView)) return false;
    }
    cx = x;
    cy = y;
    scale = halfSpan;
    return true;
  };
  if (selection.fixedFrame()) {
    cx = selection.cx;
    cy = selection.cy;
    scale = selection.scale;
  } else if (const auto& v = large ? large->camera : plan.savedCamera()) {
    savedView = useWorkingView(v->x, v->y, v->halfSpan);
  }
  const auto templateCount=scene.templates.size();
  const auto templateHits=scene.templateHits;
  const auto textTemplateHits=scene.textTemplateHits;
  scene.textTemplates.clear();
  scene.textMeshes.clear();
  scene.templates.clear();
  scene.leafBlocks.clear();
  const auto units=dwg.units;
  scene.dwg=nullptr;
  scene.materials.finishLayerTraversal();
  dwg.layers.clear();
  const std::string reuseReport=large ? large->reuseReport() : "";
  large.reset();
  plan = SimplePlan{};

  auto released=Clock::now();
  stage("cache");
  const bool pipeline=parallel && scene.segments>=262144 && sceneBytes>=64*1024*1024 &&
      std::thread::hardware_concurrency()>=2;
  // Snap export can overlap fill and tile construction. Report its own elapsed
  // worker time, read only after the worker joins. These stages are not additive.
  double snapMs=0;
  Clock::time_point snapClosed, sortEnded;
  auto filterPoints=[&](){
   if (!scene.masks.empty()) {
     size_t kept = 0;
     std::vector<size_t> pointMasks;
     const auto last = maskIndex.lastOrder();
     // Tiny text masks often cover only a few labels in a multi-sheet drawing.
     // Outside their union, keep coordinates and the existing material verbatim.
     double l=INFINITY,b=INFINITY,r=-INFINITY,t=-INFINITY;
     const bool sparse = scene.masks.size() <= 16;
     if (sparse) for (const auto& mask : scene.masks) {
       l=std::min(l,mask.clip.l); b=std::min(b,mask.clip.b);
       r=std::max(r,mask.clip.r); t=std::max(t,mask.clip.t);
     }
     for (auto& p : scene.snaps) {
       if (sparse && (p.order>=last || p.x<l || p.x>r || p.y<b || p.y>t)) {
         if (&scene.snaps[kept] != &p) scene.snaps[kept] = p;
         ++kept;
         continue;
       }
       const auto material = uint32_t(p.kind) >> 3;
       if (material) {
         auto color = material - 1;
         if (!cad_layers::maskedPoint(scene.materials, color, scene.masks, maskIndex,
                                      {p.x,p.y}, p.order, pointMasks)) continue;
         p.kind = int((color + 1) << 3) | (p.kind & 7);
       } else if (maskIndex.hides({p.x,p.y}, p.order, pointMasks)) continue;
       if (&scene.snaps[kept] != &p) scene.snaps[kept] = p;
       ++kept;
     }
     scene.snaps.resize(kept);
   }
  };
  auto sortPoints=[&](){
   // Keep auxiliary cut heights apart from actual features even when
   // they occupy the same XY on the same material.
   auto isCut = [](const Snap& p) { return (p.kind & 7) == cutHeightKind; };
   auto less=[&](const Snap& a,const Snap& b){
     if (a.x != b.x) return a.x < b.x;
     if (a.y != b.y) return a.y < b.y;
     if (isCut(a) != isCut(b)) return isCut(a);
     return a.kind < b.kind;
   };
   auto begin=scene.snaps.begin(), end=scene.snaps.end();
   auto middle=begin;
   // Partition only on the primary sort key. Equal XY groups never straddle
   // workers, and the existing ambiguity/compaction pass runs once after join.
   if (parallel && blockView && scene.snaps.size() >= 2000000 &&
       !scene.masks.empty() && (savedView || selection.fixedFrame()) &&
       std::thread::hardware_concurrency() >= 6) {
     std::array<double,129> samples;
     for (size_t i=0;i<samples.size();++i)
       samples[i]=scene.snaps[i*scene.snaps.size()/samples.size()].x;
     std::sort(samples.begin(),samples.end());
     const double pivot=samples[samples.size()/2];
     if (samples.front()<pivot)
       middle=std::partition(begin,end,[pivot](const Snap& p){return p.x<pivot;});
   }
   if (middle!=begin && middle!=end) {
     std::future<void> left;
     try {
       left=std::async(std::launch::async,[=]{std::sort(begin,middle,less);});
     } catch (const std::system_error&) {
       std::sort(begin,middle,less);
     }
     std::sort(middle,end,less);
     if (left.valid()) left.get();
   } else std::sort(begin,end,less);
   // Height ambiguity only applies within a visibility group. A hidden layer
   // must not erase a distinct visible point's Z at the same XY.
   size_t kept=0;
   for(size_t i=0,j;i<scene.snaps.size();i=j){
    auto& a=scene.snaps[i];
    j=i+1;
    while(j<scene.snaps.size() && scene.snaps[j].x==a.x && scene.snaps[j].y==a.y &&
          (scene.snaps[j].kind >> 3) == (a.kind >> 3) && isCut(scene.snaps[j]) == isCut(a)){
     if(!(std::abs(a.z-scene.snaps[j].z)<1e-8))a.z=NAN;
     ++j;
    }
    // Retain the first representative of each kind in this visibility
    // group. Compaction never writes beyond the current read position.
    const bool ambiguous=!std::isfinite(a.z);
    for(size_t k=i;k<j;++k){
     auto& point=scene.snaps[k];
     if(k!=i && scene.snaps[kept-1].kind==point.kind) continue;
     if(ambiguous && k!=i)point.z=NAN;
     if(kept!=k)scene.snaps[kept]=point;
     ++kept;
    }
   }
   scene.snaps.resize(kept);
  };
  double prepareMs = 0;
  std::ofstream sf;
  auto writePoints=[&](){
   struct SnapRecord { float x,y; int32_t kind; unsigned char z[8]; };
   static_assert(sizeof(SnapRecord)==20);
   // XYZ3 preserves the point and curve strides. Curve material IDs form a
   // trailing array of little-endian uint32s in the same clipped curve order.
   // Keep the point quotas intact. Only curves may use the remaining file space.
   constexpr size_t baseLimit = 48000000, headerBytes = 12;
   // XYZ6/7 store each normalized coordinate once as a double, with the
   // original packed kind and unmodified elevation. No float XY appendix.
   struct BlockPoint { double x,y; int32_t kind; unsigned char z[8]; };
   constexpr size_t blockStride = 28;
   static_assert(offsetof(BlockPoint, z) == 20);
   constexpr size_t blockLimit = 208000000;
   static_assert(headerBytes + (Scene::maxPrimary + Scene::recoveredLimit) * blockStride +
                 404000 * 92 <= blockLimit);
   const size_t fileLimit = blockView ? blockLimit : baseLimit;
   static_assert(headerBytes + (2 * Scene::primaryLimit + Scene::recoveredLimit) * sizeof(SnapRecord)
                 <= baseLimit);
   const auto pointCount = static_cast<uint32_t>(scene.snaps.size());
   uint32_t curveCount = 0;
   sf.open(std::string(out)+".snap",std::ios::binary);
   // ACadRust scenes retain double XY for exact snaps at large world coordinates.
   const size_t curveBytes = sizeof(SnapCurve) + (selection.gpu ? sizeof(uint32_t) : 0);
   SnapAttributes attributes;
   const bool indexed=blockView && attributes.prepare(scene.snaps);
   const bool prefixes=indexed && attributes.plan(scene.snaps,cx,cy,scale);
   sf.write(prefixes ? (selection.gpu ? "XYZB" : "XYZA") :
            indexed ? (selection.gpu ? "XYZ9" : "XYZ8") :
            blockView ? (selection.gpu ? "XYZ7" : "XYZ6") :
                        (selection.gpu ? "XYZ5" : "XYZ4"), 4);
   sf.write(reinterpret_cast<const char *>(&pointCount), sizeof(pointCount));
   sf.write(reinterpret_cast<const char *>(&curveCount), sizeof(curveCount));
   const size_t pointBytes = size_t(pointCount) * (blockView ? blockStride : sizeof(SnapRecord));
   if (pointBytes > fileLimit - headerBytes) throw std::runtime_error("Snap limit exceeded");
   // Keep the logical point budget unchanged so the same curves are retained.
   if (indexed) {
     attributes.write(sf,scene.snaps,cx,cy,scale);
     if(!sf) throw std::runtime_error("Indexed snap write failed");
     std::vector<Snap>().swap(scene.snaps);
   } else if (blockView) {
     std::array<unsigned char, blockStride * 1024> batch;
     size_t used = 0;
     for (const auto& p : scene.snaps) {
       BlockPoint record{(p.x-cx)/scale, (p.y-cy)/scale, int32_t(p.kind), {}};
       std::memcpy(record.z, &p.z, 8);
       std::memcpy(batch.data() + used, &record, blockStride);
       used += blockStride;
       if (used == batch.size()) {
         sf.write(reinterpret_cast<const char*>(batch.data()), used);
         used = 0;
       }
     }
     if (used) sf.write(reinterpret_cast<const char*>(batch.data()), used);
     if (!sf) throw std::runtime_error("Block snap write failed");
     std::vector<Snap>().swap(scene.snaps);
     __android_log_print(ANDROID_LOG_INFO, "OccGeometry",
         "snapPoints=%u pointBytes=%zu primaryBudget=%zu", pointCount, pointBytes, scene.primaryBudget);
   } else {
     std::array<SnapRecord,1024> records;
     size_t used=0;
     auto flush=[&]{
      sf.write(reinterpret_cast<const char*>(records.data()),used*sizeof(SnapRecord));
      if(!sf)throw std::runtime_error("Snap write failed");
      used=0;
     };
     for(const auto& p:scene.snaps){
      records[used]={float((p.x-cx)/scale),float((p.y-cy)/scale),int32_t(p.kind),{}};
      memcpy(records[used++].z,&p.z,sizeof(double));
      if(used==records.size())flush();
     }
     if(used)flush();
     for (const auto& p : scene.snaps) {
       double xy[] = {(p.x-cx)/scale, (p.y-cy)/scale};
       sf.write(reinterpret_cast<const char*>(xy), sizeof(xy));
     }
   }
   const size_t remaining = fileLimit - headerBytes - pointBytes;
   const auto capacity = blockView ? std::min<size_t>(404000, remaining / curveBytes) : remaining / curveBytes;
   return capacity;
  };
  size_t preparedCapacity = 0;
  bool pointsWritten = false;
  std::future<void> pointsJob;
  auto writeSnaps=[&](){
   const bool prepared = pointsJob.valid();
   if (prepared) pointsJob.get();
   const auto snapStart=Clock::now();
   if (!prepared) {
     filterPoints();
     sortPoints();
   }
   const size_t capacity = pointsWritten ? preparedCapacity : writePoints();
   uint32_t curveCount = scene.writeCurves(sf, maskIndex, cx, cy, scale, capacity);
   // Wipeouts can split one arc into multiple records. Patch the actual count
   // after the single export pass without keeping another copy in memory.
   sf.seekp(8, std::ios::beg);
   sf.write(reinterpret_cast<const char *>(&curveCount), sizeof(curveCount));
   sf.close();
   if(!sf)throw std::runtime_error("Snap close failed");
   snapClosed=Clock::now();
   snapMs=prepareMs+std::chrono::duration<double,std::milli>(Clock::now()-snapStart).count();
  };
  // Respect the available scene budget and reserve two slots for snaps and sections.
  const unsigned cores=std::max(1u,std::thread::hardware_concurrency());
  const unsigned workers=parallel?std::min(cores,sceneBytes>=256LL*1024*1024?4u:sceneBytes>=96LL*1024*1024?3u:sceneBytes>=32LL*1024*1024?2u:1u):1u;
  uint64_t recolorBytes=0;
  auto writeBlocks=[&](){recolorBytes=writeBlockInstances(std::string(out)+".blocks",scene.instances,cx,cy,scale,workers>=4);};
  // With a saved viewport the final transform is already known. Once the
  // line scratch is released, overlap independent snap and mesh output with
  // ordered fills. Neither worker touches the reader or the fill stream.
  const unsigned prepareThreads=std::min(3u,workers);
  std::future<void> snapsJob,blocksJob;
  const bool fixedFrame = savedView || selection.fixedFrame();
  // Unmasked block scenes with a saved frame have no remaining coordinate
  // or material changes. Sort their points while normalizing the line spool.
  if (blockView && fixedFrame && scene.masks.empty() && workers >= 4 &&
      scene.snaps.size() >= 262144)
    snapsJob = std::async(std::launch::async, writeSnaps);
  else if (blockView && !scene.masks.empty() && workers >= 4 &&
           scene.snaps.size() >= 262144 && scene.segments >= 1048576) {
    // Resolve material dependencies on the producer in the original point
    // order. With a fixed frame the point stream is independent too.
    // Curves still wait for fill materials and join the same stream later.
    const auto start = Clock::now();
    filterPoints();
    pointsJob = std::async(std::launch::async, [&,start,fixedFrame] {
      sortPoints();
      sortEnded=Clock::now();
      const size_t sortedCount = scene.snaps.size();
      if (fixedFrame) {
        preparedCapacity = writePoints();
        pointsWritten = true;
      }
      prepareMs = std::chrono::duration<double,std::milli>(Clock::now()-start).count();
      __android_log_print(ANDROID_LOG_INFO,"OccGeometry","preparedPoints=%zu prepareMs=%.1f",
                          sortedCount,prepareMs);
    });
  }
  auto* built=early.verified(raw,fixedFrame,scene,maskIndex);
  const bool streamed=bool(built);
  std::unique_ptr<DirectSections> regular;
  if(!built){
    regular=std::make_unique<DirectSections>(out,cx,cy,scale,pipeline);
    built=regular.get();
    if(selection.ordered)built->useStableOrder(true);
  }
  auto& sections=*built;
  double left=INFINITY,bottom=INFINITY,right=-INFINITY,top=-INFINITY;
  auto include=[&](double x,double y){left=std::min(left,x);bottom=std::min(bottom,y);right=std::max(right,x);top=std::max(top,y);};
  for(auto& i:scene.instances)if(i.sharedLines||i.sharedFills){include(i.l,i.b);include(i.r,i.t);}
  for (const auto& image : scene.oleImages) for (const auto& poly : image.polygons) {
    // Raster data has no material index. Its own layers and later masks
    // intersecting its bounds still require rebuilding the clipped image.
    if (poly.empty()) continue;
    double l = poly[0].x, r = l, b = poly[0].y, t = b;
    for (auto p : poly) {
      l = std::min(l, p.x); r = std::max(r, p.x);
      b = std::min(b, p.y); t = std::max(t, p.y);
    }
    const auto ids = maskIndex.candidates(l, b, r, t, image.order);
    for (auto id : ids) scene.materials.requireDecode(scene.masks[id].dependency);
    for (auto& part : maskIndex.fillFor(poly, ids)) for (auto p : part) include(p.x, p.y);
  }
  size_t emitted=streamed?scene.segments:0,coveredRows=0;
  long long producerWait=0;
  std::vector<size_t> maskIds;
  const auto lastMask=maskIndex.lastOrder();
  if(!streamed){
    std::unique_ptr<FILE,decltype(&std::fclose)> inputGeometry(std::fopen(raw.c_str(),"rb"),std::fclose);
    if(!inputGeometry)throw std::runtime_error("Temporary geometry open failed");
#ifdef __ANDROID__
    line_spool::ReclaimPrefix reclaim(inputGeometry.get());
#endif
    // Keep mask clipping on the producer. One ordered consumer owns preview
    // deduplication and feeds the existing tile writer without reordering edges.
    using VisibleLine=DirectSections::NormalizedLine;
    auto queueLine=[&](const VisibleLine& line){sections.line(line);};
    const bool splitLines=pipeline && sceneBytes>=128LL*1024*1024 &&
        scene.segments>=1048576 && std::thread::hardware_concurrency()>=4;
    OrderedBatch<VisibleLine,decltype(queueLine)> visible(splitLines,queueLine);
    line_spool::Reader packedReader(compactLines);
    VisibleLine prior{};
    bool intact=false;
    // Only the geometry producer uses this buffer. The ordered writer receives values.
    size_t readRows=0;
    const auto& groups=scene.packedLines.coverage();
    bool maskFree=false;
    auto consumeLine = [&](const RawLine& row, bool connected) {
      if(!groups.empty() && readRows++%line_spool::groupRows==0){
        const auto& g=groups.at((readRows-1)/line_spool::groupRows);
        maskFree=!maskIndex.intersects(g.l,g.b,g.r,g.t,g.order);
        if(maskFree) coveredRows+=std::min(line_spool::groupRows,scene.segments-(readRows-1));
      }
      const auto& q = row.p;
      // No later mask can cover a stroke beyond lastMask. Avoid constructing
      // bounds and traversing the mask tree in that part of the drawing.
      if (!maskFree && row.order < lastMask) {
        maskIndex.candidates(std::min(q[0],q[2]),std::min(q[1],q[3]),
                             std::max(q[0],q[2]),std::max(q[1],q[3]),row.order,maskIds);
      }
      if (maskFree || row.order >= lastMask || maskIds.empty()) {
        prior = connected && intact ? sections.connected(prior,q[2],q[3],row.ink)
                                    : sections.normalize(q[0],q[1],q[2],q[3],row.ink);
        visible.push(prior);
        if (!fixedFrame) { include(q[0],q[1]); include(q[2],q[3]); }
        intact = true;
        ++emitted;
        return;
      }
      // A clipped or hidden endpoint is not a valid start for the next row.
      intact = false;
      auto emit = [&](Edge2 e, uint32_t color, bool primary) {
        visible.push(sections.normalize(e.x,e.y,e.u,e.v,color));
        if (!fixedFrame && primary) { include(e.x,e.y); include(e.u,e.v); }
        ++emitted;
      };
      cad_layers::maskedLine(scene.materials, row.ink, scene.masks, maskIds, maskIndex,
                             Edge2{q[0],q[1],q[2],q[3]}, emit);
    };
    for(size_t base=0;base<scene.segments;base+=line_spool::rows){
      const auto count=std::min(line_spool::rows,scene.segments-base);
      packedReader.visit(inputGeometry.get(),count,consumeLine);
#ifdef __ANDROID__
      reclaim.advance(packedReader.consumed());
#endif
    }
#ifdef __ANDROID__
    __android_log_print(ANDROID_LOG_INFO,"OccGeometry","reclaimedBytes=%llu",(unsigned long long)reclaim.bytes());
#endif
    __android_log_print(ANDROID_LOG_INFO,"OccGeometry","maskFreeRows=%zu",coveredRows);
    visible.finish();
    producerWait=visible.waitMs();
  }
  if(!streamed){
    sections.finishLines();
    std::remove(raw.c_str());
  }
  auto normalized=Clock::now();
  if(fixedFrame && !compactLines && prepareThreads>=2){
   // Conditional fills and snaps intern entries into the same palette.
   // Defer masked snap export until after the last fill, alongside tile output.
   if(prepareThreads==3 && !snapsJob.valid() && (!selection.gpu || scene.masks.empty()))
     snapsJob=std::async(std::launch::async,writeSnaps);
   blocksJob=std::async(std::launch::async,writeBlocks);
  }
  uint64_t fillCount=0,sharedFillCount=0,textFaces=0;
  auto writeFill=[&](const FilledTriangle& f,bool maskFree){
   if(maskFree || f.order >= lastMask){
    const auto& p=f.p;
    if(std::abs(clipCross({p[0],p[1]},{p[2],p[3]},{p[4],p[5]}))<1e-15)return;
    textFaces+=f.text;
    sections.triangle(p,f.ink);
    if(!fixedFrame){include(p[0],p[1]);include(p[2],p[3]);include(p[4],p[5]);}
    ++fillCount;
    return;
   }
   auto emit = [&](ClipPoint a, ClipPoint b, ClipPoint c, uint32_t color, bool primary) {
     if (std::abs(clipCross(a,b,c)) < 1e-15) return;
     double vertices[]{a.x,a.y,b.x,b.y,c.x,c.y};
     textFaces += f.text;
     sections.triangle(vertices,color);
     if (!fixedFrame && primary) { include(a.x,a.y); include(b.x,b.y); include(c.x,c.y); }
     ++fillCount;
   };
   const auto& p = f.p;
   const auto l = std::min({p[0],p[2],p[4]}), b = std::min({p[1],p[3],p[5]});
   const auto r = std::max({p[0],p[2],p[4]}), t = std::max({p[1],p[3],p[5]});
   const ClipPoint v0{p[0],p[1]}, v1{p[2],p[3]}, v2{p[4],p[5]};
   maskIndex.candidates(l,b,r,t,f.order,maskIds);
   if (maskIds.empty()) {
     emit(v0,v1,v2,f.ink,true);
     return;
   }
   cad_layers::maskedTriangle(scene.materials, f.ink, scene.masks, maskIds, maskIndex, v0, v1, v2, emit);
  };
  // Adjacent faces often form a single glyph or hatch. A mask missing the
  // union at the earliest paint order cannot affect any face in this batch.
  std::array<FilledTriangle,64> pendingFills;
  size_t pendingCount=0;
  uint64_t maskFreeFaces=0;
  auto flushPendingFills=[&](){
   if(!pendingCount)return;
   double l=INFINITY,b=INFINITY,r=-INFINITY,t=-INFINITY;
   auto earliest=pendingFills.front().order;
   for(size_t i=0;i<pendingCount;++i){
    const auto& face=pendingFills[i];
    earliest=std::min(earliest,face.order);
    for(int j=0;j<6;j+=2){
     l=std::min(l,face.p[j]); r=std::max(r,face.p[j]);
     b=std::min(b,face.p[j+1]); t=std::max(t,face.p[j+1]);
    }
   }
   const bool maskFree=!maskIndex.intersects(l,b,r,t,earliest);
   if(maskFree)maskFreeFaces+=pendingCount;
   for(size_t i=0;i<pendingCount;++i)writeFill(pendingFills[i],maskFree);
   pendingCount=0;
  };
  auto fill=[&](const FilledTriangle& f){
   if(!pendingCount && f.order>=lastMask){
    writeFill(f,true);
    return;
   }
   pendingFills[pendingCount++]=f;
   if(pendingCount==pendingFills.size())flushPendingFills();
  };
  std::vector<size_t> fillInstances;for(size_t i=0;i<scene.instances.size();i++)if(!scene.instances[i].mesh->fills.empty())fillInstances.push_back(i);
  std::stable_sort(fillInstances.begin(),fillInstances.end(),[&](size_t a,size_t b){return scene.instances[a].fillOrder<scene.instances[b].fillOrder;});
  std::unordered_map<const BlockTemplate*,size_t> textFaceCounts;
  auto emitInstance=[&](size_t id){auto& i=scene.instances[id];
   if(i.sharedFills&&std::abs(i.m.a*i.m.d-i.m.b*i.m.c)>1e-15){
    flushPendingFills();
    auto [it,first]=textFaceCounts.try_emplace(i.mesh.get(),0);
    if(first)for(const auto &face:i.mesh->fills)it->second+=face.text;
    textFaces+=it->second;
    sections.instance(id);fillCount+=i.mesh->fills.size();sharedFillCount+=i.mesh->fills.size();}
   else{uint64_t order=i.fillOrder;for(auto f:i.mesh->fills){for(int k=0;k<3;k++){double x=f.p[k*2],y=f.p[k*2+1];f.p[k*2]=i.m.a*x+i.m.c*y+i.m.x;f.p[k*2+1]=i.m.b*x+i.m.d*y+i.m.y;}f.order=order++;fill(f);}}
  };
  size_t next=0;
  auto consumeFill=[&](const FilledTriangle& f){
    while(next<fillInstances.size() && scene.instances[fillInstances[next]].fillOrder<f.order)
      emitInstance(fillInstances[next++]);
    fill(f);
  };
  // Merge shared local geometry on the decoding thread. Only the writer
  // mutates material and mask state. The original order spans both sources.
  auto decodeFills = [&](auto&& emit) {
    if (scene.localFills.empty()) {
      scene.fills.consume(emit);
      return;
    }
    size_t localIndex = 0;
    auto expandBefore = [&](uint64_t limit) {
      while (localIndex < scene.localFills.size() && scene.localFills[localIndex].start < limit) {
        const auto &run = scene.localFills[localIndex++];
        const auto &m = run.matrix;
        uint64_t order = run.start;
        for (auto f : *run.faces) {
          for (int k=0;k<6;k+=2) {
            const double x=f.p[k], y=f.p[k+1];
            f.p[k]=m.a*x+m.c*y+m.x;
            f.p[k+1]=m.b*x+m.d*y+m.y;
          }
          f.order=order++;
          f.ink=run.ink;
          emit(f);
        }
      }
    };
    scene.fills.consume([&](const FilledTriangle& f) {
      expandBefore(f.order);
      emit(f);
    });
    expandBefore(UINT64_MAX);
  };
  if(workers>=4 && cores>=6 && scene.directFillCount()>=524288 && !streamed){
    OrderedBatch<FilledTriangle,decltype(consumeFill)> writer(true,consumeFill);
    decodeFills([&](const FilledTriangle& f){writer.push(f);});
    writer.finish();
  }else decodeFills(consumeFill);
  scene.localFills.clear();
  while(next<fillInstances.size())emitInstance(fillInstances[next++]);
  flushPendingFills();
  auto filled=Clock::now();
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","maskFreeFaces=%llu",(unsigned long long)maskFreeFaces);
  // Fill and line streams own disjoint buffers. Only resolve stroke order
  // after both producers have stopped changing the material palette.
  if(streamed){
    early.join();
    sections.finishLines();
    std::remove(raw.c_str());
  }
  auto joined=Clock::now();
  if(!fixedFrame && std::isfinite(left)){cx=(left+right)/2;cy=(bottom+top)/2;scale=std::max({right-left,top-bottom,1e-9})/2;}

  const bool emptyScene = !emitted && !fillCount && scene.oleImages.empty() &&
      std::none_of(scene.instances.begin(), scene.instances.end(), [](const auto& instance) {
        return instance.sharedLines && !instance.mesh->lines.empty();
      });
  if (emptyScene) {
    // The retained renderer requires a draw command. Three identical vertices
    // produce no fragments, bounds changes, snap records or model primitives.
    const double placeholder[] = {cx, cy, cx, cy, cx, cy};
    sections.triangle(placeholder, scene.materials.pack(0));
  }

  stage("tiles");
  if(prepareThreads==3 && !snapsJob.valid())snapsJob=std::async(std::launch::async,writeSnaps);
  if(prepareThreads>=2 && !blocksJob.valid())blocksJob=std::async(std::launch::async,writeBlocks);
  if(!snapsJob.valid())writeSnaps();
  if(!blocksJob.valid())writeBlocks();
  sections.finish(cx,cy,scale);
  if(snapsJob.valid())snapsJob.get();
  if(blocksJob.valid())blocksJob.get();
  scene.writeOleImages(std::string(out)+".images",cx,cy,scale,maskIndex);
  uint64_t n=emitted*4,fn=fillCount*3;
  std::ofstream marker(out,std::ios::binary);
  int32_t zero=0;
  marker.write(reinterpret_cast<const char*>(&zero),sizeof(zero));
  // A buffered write may only report exhausted storage on close.
  marker.close();
  if(!marker)throw std::runtime_error("Cannot commit scene marker");
  std::ostringstream scaleText;scaleText<<std::setprecision(17)<<scale;
  auto end=Clock::now();auto ms=[](auto a,auto b){return std::chrono::duration_cast<std::chrono::milliseconds>(b-a).count();};
  result="{\"readerCpuMs\":"+std::to_string(readerCpuMs)+",\"readerMajorFaults\":"+std::to_string(readerEnd.ru_majflt-readerStart.ru_majflt)+",\"readerMinorFaults\":"+std::to_string(readerEnd.ru_minflt-readerStart.ru_minflt)+",\"readerInputBlocks\":"+std::to_string(readerEnd.ru_inblock-readerStart.ru_inblock)+",\"savedWorkingView\":"+std::string(savedView?"true":"false")+",\"sharedBlockInstances\":"+std::to_string(scene.instances.size())+",\"sharedBlockSegments\":"+std::to_string([&](){size_t n=0;for(auto& i:scene.instances)if(i.sharedLines)n+=i.mesh->lines.size();return n;}())+",\"sharedFillTriangles\":"+std::to_string(sharedFillCount)+",\"readerArenaBytes\":0,\"pagedReaderBytes\":0,\"maskCount\":"+std::to_string(scene.masks.size())+",\"clippedInserts\":"+std::to_string(scene.clippedInserts)+",\"textCacheHits\":"+std::to_string(textTemplateHits)+
      ",\"labelMs\":"+std::to_string(scene.labelNs/1000000)+
      ",\"outlineMs\":"+std::to_string(scene.outlineNs/1000000)+
      ",\"textFillMs\":"+std::to_string(scene.textFillNs/1000000)+
      ",\"hatchMs\":"+std::to_string(scene.hatchNs/1000000)+
      ",\"clippedFaces\":"+std::to_string(scene.clippedFaces)+
      ",\"directFaces\":"+std::to_string(scene.directFaces)+",\"fillTriangles\":"+std::to_string(fn/3)+",\"textOutlines\":"+std::to_string(scene.textCount)+",\"fontFallback\":"+(scene.textCount?std::string("true"):std::string("false"))+",\"blockTemplates\":"+std::to_string(templateCount)+",\"blockCacheHits\":"+std::to_string(templateHits)+",\"decodeMs\":"+std::to_string(ms(t,decoded))+",\"geometryMs\":"+std::to_string(ms(decoded,end))+",\"segments\":"+std::to_string(n/4)+",\"readerFlags\":0,\"traversalMs\":"+std::to_string(ms(decoded,traversed))+",\"releaseMs\":"+std::to_string(ms(traversed,released))+",\"normalizeMs\":"+std::to_string(ms(released,normalized))+",\"snapMs\":"+std::to_string(snapMs)+",\"fillMs\":"+std::to_string(ms(normalized,filled))+",\"tilesMs\":"+std::to_string(ms(joined,end))+",\"skipped\":{";
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","workerLimit=%u textFaces=%llu otherFaces=%llu",workers,(unsigned long long)textFaces,(unsigned long long)(fillCount-textFaces));
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","pipeline=%d hatches=%zu hatchLines=%zu patternLines=%zu rawLines=%zu",int(pipeline),scene.hatchCount,scene.hatchLines,scene.patternLines,scene.segments);
  bool first=true;for(auto& p:scene.skipped){if(!first)result+=",";first=false;result+="\""+p.first+"\":"+std::to_string(p.second);}result+="},\"modelScale\":"+scaleText.str()+",\"insunits\":"+std::to_string(units)+"}";
  if(!scene.cloudSlots.empty() || !scene.penHandles.empty()){
   result.pop_back();
   result+=",\"markupSlots\":{";
   bool comma=!scene.penHandles.empty();
   if(comma)result+="\"PEN\":32767";
   for(const auto& slot:scene.cloudSlots){
    char key[32];
    snprintf(key,sizeof(key),"%llX",(unsigned long long)slot.first);
    if(comma)result+=",";
    result+="\""+std::string(key)+"\":"+std::to_string(slot.second);
    comma=true;
   }
   result+="}}";
  }
  if (!scene.penHandles.empty()) {
   result.pop_back();
   result+=",\"penHandles\":[";
   for(auto handle:scene.penHandles){
     if(result.back()!='[')result+=",";
     result+=std::to_string(handle);
   }
   result+="]}";
  }
  if (!scene.notices.empty()) {
   result.pop_back();
   result += ",\"notices\":{";
   bool comma = false;
   for (const auto& entry : scene.notices) {
    if (comma) result += ",";
    result += "\"" + entry.first + "\":" + std::to_string(entry.second);
    comma = true;
   }
   result += "}}";
  }
  result.pop_back();
  result += reuseReport + sections.packetReport();
  result += R"(,"recolorBytes":)" + std::to_string(recolorBytes);
  result += R"(,"textAllowanceBytes":)" + std::to_string(scene.extraTextBudget);
  result += R"(,"groupedFaces":)" + std::to_string(scene.groupedFaces);
  result += R"(,"mappedRows":)" + std::to_string(early.mappedRows);
  result += R"(,"earlyStartRows":)" + std::to_string(early.firstRows);
  result += R"(,"lineJoinMs":)" + std::to_string(ms(filled,joined));
  result += R"(,"snapLeadMs":)" + std::to_string(ms(snapClosed,end));
  if (sortEnded!=Clock::time_point{})
    result += R"(,"sortLeadMs":)" + std::to_string(ms(sortEnded,normalized));
  result += R"(,"maskFreeRows":)" + std::to_string(coveredRows);
  result += R"(,"fillReclaimedBytes":)" + std::to_string(scene.fills.reclaimedBytes());
  result += R"(,"spoolBytes":)" + std::to_string(scene.packedLines.bytes());
  result += R"(,"connectedEdges":)" + std::to_string(scene.sharedEndpoints);
  result += R"(,"producerWaitMs":)" + std::to_string(producerWait);
  result += R"(,"streamedLines":)" + std::to_string(streamed?1:early.attempted?-1:0);
  result += R"(,"compactLines":)" + std::to_string(compactLines);
  result += R"(,"localFaces":)" + std::to_string(scene.localFaces);
  result += R"(,"boundsReuse":)" + std::to_string(scene.boundsVerticesSaved);
  result += R"(,"textMeshHits":)" + std::to_string(scene.textMeshHits);
  result += R"(,"textMeshCandidates":)" + std::to_string(scene.textMeshCandidates);
  result += ",\"droppedSnaps\":" + std::to_string(scene.droppedSnaps);
  result += ",\"layers\":";
  result += layerList;
  if (!unusedLayers.empty()) result += ",\"unusedLayers\":" + unusedLayers;
  if (currentLayerId) result += ",\"currentLayerId\":\"" + std::to_string(currentLayerId) + "\"";
  scene.materials.appendJson(result);
  if (selection.ordered) result += ",\"orderedGpu\":true";
  result += emptyScene ? ",\"emptyScene\":true" : ",\"emptyScene\":false";
  result += ",\"droppedCurves\":" + std::to_string(scene.droppedCurves) + "}";
  bool nativeComplete=true;for(const auto& item:scene.skipped)if(item.second&&item.first!="hidden_entity"&&item.first!="hidden_layer")nativeComplete=false;
  std::ostringstream origin;origin<<",\"nativeComplete\":"<<(nativeComplete?"true":"false");origin<<std::setprecision(17)<<",\"viewTwist\":"<<viewTwist<<",\"modelOriginX\":"<<cx<<",\"modelOriginY\":"<<cy;result.pop_back();result+=origin.str();result+=",\"readerSpilledBytes\":0,\"prepareThreads\":"+std::to_string(prepareThreads)+"}";
 }catch(const std::exception& e){result="{\"error\":\""+std::string(e.what())+"\"}";}
 std::remove(raw.c_str());std::remove(phase.c_str());std::remove(visible.c_str());std::remove(visibleFill.c_str());return result;
}
