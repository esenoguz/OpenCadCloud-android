#include "scene/scene.h"
#include "scene/conditional_masks.h"
#include <sys/resource.h>
#include <future>
#include <thread>
#include <chrono>
#include "geometry/point_marker.h"
#include "geometry/proxy_stream.h"
#include "platform_log.h"
#include "reader/reader_paging.h"
#include "reader/source_archive.h"
extern "C" {
#include "reader/lazy_records.h"
}
#include "scene/render_tiles.h"
#include "scene/direct_sections.h"
#include "scene/layer_visibility.h"

using Clock = std::chrono::steady_clock;

void Scene::entity(Dwg_Object *o, Mat m, uint32_t blockColor, Dwg_Object_LAYER *inherited) {
  if ((++visited & 4095) == 0)
    cg_arena_cool();
  if (!o || o->supertype != DWG_SUPERTYPE_ENTITY || !o->tio.entity)
    return;
  // Recursive block cycles are rejected separately; execution time is monitored by the service.
  struct SnapScope {
    bool &value;
    bool previous;
    ~SnapScope() { value = previous; }
  } snapScope{snapExcluded, snapExcluded};
  if (o->fixedtype == DWG_TYPE_LEADER || o->fixedtype == DWG_TYPE_MULTILEADER ||
      o->fixedtype == DWG_TYPE_TEXT || o->fixedtype == DWG_TYPE_MTEXT || o->fixedtype == DWG_TYPE_ATTRIB ||
      o->fixedtype == DWG_TYPE_ATTDEF || o->fixedtype == DWG_TYPE_HATCH ||
      (o->fixedtype >= DWG_TYPE_DIMENSION_ORDINATE && o->fixedtype <= DWG_TYPE_DIMENSION_DIAMETER))
    snapExcluded = true;
  SnapScope crossingScope{leaderCrossing, leaderCrossing};
  if (o->fixedtype == DWG_TYPE_LEADER || o->fixedtype == DWG_TYPE_MULTILEADER ||
      (o->fixedtype >= DWG_TYPE_DIMENSION_ORDINATE && o->fixedtype <= DWG_TYPE_DIMENSION_DIAMETER))
    leaderCrossing = true;
  if (o->fixedtype == DWG_TYPE_TEXT || o->fixedtype == DWG_TYPE_MTEXT || o->fixedtype == DWG_TYPE_ATTRIB ||
      o->fixedtype == DWG_TYPE_ATTDEF || o->fixedtype == DWG_TYPE_HATCH)
    leaderCrossing = false;
  auto e = o->tio.entity;
  if (e->invisible) {
    skipped["hidden_entity"]++;
    return;
  }
  auto lo = dwg_ref_object(dwg, e->layer);
  auto layer = lo && lo->fixedtype == DWG_TYPE_LAYER ? lo->tio.object->tio.LAYER : nullptr;
  layer = placementLayer(layer, inherited, inherited && zeroLayer(layer));
  // Off/frozen layers and invisible INSERT parents never produce geometry,
  // fills or snap points; layer 0 inherits the containing INSERT layer above.
  if (layer) consultedLayers.insert(layer);
  if (placementHidden(layer)) {
    skipped["hidden_layer"]++;
    return;
  }
  cad_layers::GpuMaterials::Scope layerScope(materials, layer);
  ink = resolve(e->color, layer ? resolve(layer->color, 0x1ffffff, 0x1ffffff) : 0x1ffffff, blockColor);
  // Preserve the DWG weight index through nested INSERTs (29 layer, 30 block).
  unsigned weight = e->linewt & 31u;
  if (weight == 29)
    weight = layer ? (layer->linewt & 31u) : 31u;
  if (weight == 30)
    weight = blockColor >> 27;
  ink = (ink & 0x1ffffffu) | ((weight <= 23 ? weight : 0u) << 27);
  if (inherited || !tagPen(o, layer))
    tagCloud(o, inherited ? nullptr : layer);
  switch (o->fixedtype) {
  case DWG_TYPE_OLE2FRAME:
    ole(e->tio.OLE2FRAME, m);
    break;
  case DWG_TYPE_LEADER:
    leader(e->tio.LEADER, m, layer, blockColor);
    break;
  case DWG_TYPE_MULTILEADER:
    multiLeader(e->tio.MULTILEADER, m, layer, blockColor);
    break;
  case DWG_TYPE_MINSERT:
    multiInsert(o, m, layer, blockColor);
    break;
  case DWG_TYPE__3DFACE: {
    auto p = e->tio._3DFACE;
    face(m, {p->corner1, p->corner2, p->corner3, p->corner4});
    break;
  }
  case DWG_TYPE_TRACE: {
    auto p = e->tio.TRACE;
    if (!validExtrusion(p->extrusion)) {
      skipped["TRACE_invalid_extrusion"]++;
      break;
    }
    auto t = projectedOcs(m, p->extrusion, p->elevation);
    triangle(t, p->corner1.x, p->corner1.y, p->corner2.x, p->corner2.y, p->corner3.x, p->corner3.y);
    triangle(t, p->corner2.x, p->corner2.y, p->corner4.x, p->corner4.y, p->corner3.x, p->corner3.y);
    break;
  }
  case DWG_TYPE_POLYLINE_MESH:
  case DWG_TYPE_POLYLINE_PFACE:
    mesh(o, m);
    break;
  case DWG_TYPE_SPLINE:
    drawSpline(o, m);
    break;
  case DWG_TYPE_MLINE:
    mline(e->tio.MLINE, m, blockColor);
    break;
  case DWG_TYPE_ATTDEF: {
    auto p = e->tio.ATTDEF;
    if (!(p->flags & 2) || (p->flags & 1))
      break;
    singleText(p, "ATTDEF", "default_value", m);
    break;
  }
  case DWG_TYPE_ATTRIB: {
    auto p = e->tio.ATTRIB;
    if (p->flags & 1)
      break;
    singleText(p, "ATTRIB", "text_value", m);
    break;
  }
  case DWG_TYPE_REGION:
  case DWG_TYPE__3DSOLID:
  case DWG_TYPE_BODY: {
    auto solid = e->tio._3DSOLID;

    solidWires(solid, m);
    break;
  }
  case DWG_TYPE_PROXY_ENTITY: {
    auto p = e->tio.PROXY_ENTITY;
    proxy(p->proxy_data, p->proxy_data_size, m, layer, blockColor, p);
    break;
  }
  case DWG_TYPE_WIPEOUT:
    wipeout(e->tio.WIPEOUT, m);
    break;
  case DWG_TYPE_HATCH: {
    const size_t before = segments;
    hatch(e->tio.HATCH, m);
    ++hatchCount;
    hatchLines += segments - before;
    if (!e->tio.HATCH->is_solid_fill)
      patternLines += segments - before;
    break;
  }
  case DWG_TYPE_SOLID: {
    auto p = e->tio.SOLID;
    if (!validExtrusion(p->extrusion)) {
      skipped["SOLID_invalid_extrusion"]++;
      break;
    }
    m = projectedOcs(m, p->extrusion, p->elevation);
    triangle(m, p->corner1.x, p->corner1.y, p->corner2.x, p->corner2.y, p->corner3.x, p->corner3.y);
    triangle(m, p->corner2.x, p->corner2.y, p->corner4.x, p->corner4.y, p->corner3.x, p->corner3.y);
    line(m, p->corner1.x, p->corner1.y, p->corner2.x, p->corner2.y);
    line(m, p->corner3.x, p->corner3.y, p->corner4.x, p->corner4.y);
    break;
  }
  case DWG_TYPE_POINT: {
    const auto point = e->tio.POINT;
    snap(m, point->x, point->y, 7, point->z);
    // Dimension definition nodes remain snappable, without PDMODE symbols.
    if (cad_layers::isDefpoints(*dwg, layer)) break;
    // Marker strokes are visual aids. Only the node itself is selectable.
    snapExcluded = true;
    leaderCrossing = false;
    const auto &header = dwg->header_vars;
    const auto center = transform(m, {point->x, point->y, point->z});
    if (!visibleDepth(center))
      break;
    if (point_marker::screenSized(header.PDSIZE) || header.PDMODE == 1) {
      if (!point_marker::supported(header.PDMODE))
        skipped["POINT_unsupported_mode"]++;
      marker(center.x, center.y, materials.pack(ink));
      break;
    }
    m.x = center.x;
    m.y = center.y;
    m.z = center.z;
    const double radius = header.PDSIZE / 2;
    auto stroke = [&](double x, double y, double u, double v) { line(m, x, y, u, v); };
    if (!point_marker::draw(header.PDMODE, radius, stroke))
      skipped["POINT_unsupported_mode"]++;
    break;
  }
  case DWG_TYPE_TEXT: {
    auto p = e->tio.TEXT;
    singleText(p, "TEXT", "text_value", m);
    break;
  }
  case DWG_TYPE_MTEXT:
    drawMText(e->tio.MTEXT, m, blockColor);
    break;
  case DWG_TYPE_DIMENSION_ORDINATE:
  case DWG_TYPE_DIMENSION_LINEAR:
  case DWG_TYPE_DIMENSION_ALIGNED:
  case DWG_TYPE_DIMENSION_ANG3PT:
  case DWG_TYPE_DIMENSION_ANG2LN:
  case DWG_TYPE_DIMENSION_RADIUS:
  case DWG_TYPE_DIMENSION_DIAMETER:
    drawDimension(reinterpret_cast<Dwg_DIMENSION_common *>(e->tio.DIMENSION_LINEAR), m, layer);
    break;
  case DWG_TYPE_ELLIPSE:
    drawEllipse(e->tio.ELLIPSE, m);
    break;
  case DWG_TYPE_LINE:
    straight3(m, e->tio.LINE->start, e->tio.LINE->end);
    break;
  case DWG_TYPE_CIRCLE:
    drawCircle(e->tio.CIRCLE, m);
    break;
  case DWG_TYPE_ARC:
    drawArc(e->tio.ARC, m);
    break;
  case DWG_TYPE_LWPOLYLINE:
    drawLightPolyline(e->tio.LWPOLYLINE, m);
    break;
  case DWG_TYPE_POLYLINE_3D:
    drawPolyline3D(o, m);
    break;
  case DWG_TYPE_POLYLINE_2D:
    drawPolyline2D(o, m);
    break;
  case DWG_TYPE_INSERT:
    insert(o, m, layer, blockColor);
    break;
  case DWG_TYPE_BLOCK:
  case DWG_TYPE_ENDBLK:
  case DWG_TYPE_SEQEND:
    break;
  case DWG_TYPE_VIEWPORT:
    if (e->entmode == 2 && !e->preview_exists && !e->preview_size && stack.size() == 1) {
      notices["model_viewport_control"]++;
      break;
    }
    [[fallthrough]];
  default:
    if (o->fixedtype == DWG_TYPE_UNKNOWN_ENT && e->preview && e->preview_size == 8 &&
        std::memcmp(e->preview, "\x08\0\0\0\0\0\0\0", 8) == 0) {
      bool emptyView = false;
      for (unsigned i = 0; i < dwg->num_classes; ++i) {
        const auto &cls = dwg->dwg_class[i];
        if (cls.number == o->type && cls.dxfname &&
            !std::strcmp(cls.dxfname, "ACDBVIEWREPBLOCKREFERENCE")) {
          emptyView = true;
          break;
        }
      }
      if (emptyView) {
        notices["empty_drawing_view_reference"]++;
        break;
      }
    }
    if (tchDimension(o, m, layer, blockColor))
      break;
    if (e->preview && e->preview_size &&
        (e->preview_is_proxy || hasSavedGraphics((unsigned char *)e->preview, e->preview_size)))
      proxy((unsigned char *)e->preview, e->preview_size, m, layer, blockColor, e->tio.POINT);
    else {
      std::string name = o->dxfname ? o->dxfname : o->name ? o->name : "unknown";
      if (o->fixedtype == DWG_TYPE_UNKNOWN_ENT) {
        name += "_type_" + std::to_string(o->type);
        for (unsigned k = 0; k < dwg->num_classes; k++)
          if (dwg->dwg_class[k].number == o->type && dwg->dwg_class[k].dxfname) {
            name += "_";
            name += dwg->dwg_class[k].dxfname;
            break;
          }
      }
      for (auto &c : name)
        if (!std::isalnum((unsigned char)c) && c != '_')
          c = '_';
      skipped[name]++;
    }
  }
}

std::string cadDecode(CadEngineHost& host, const char* in, const char* out, int64_t sceneBytes,
                      int64_t readerBytes, bool parallel, const char* layerOverrides) {
 Dwg_Data dwg={};std::string result;
 const std::string raw=std::string(out)+".raw",phase=std::string(out)+".phase",visible=std::string(out)+".visible",visibleFill=std::string(out)+".visiblefill";
 auto stage=[&](const char* name){std::ofstream p(phase);p<<name;__android_log_print(ANDROID_LOG_INFO,"OpenCadCloudStage","%s",name);};
 try{
  const auto selection = cad_layers::parse(layerOverrides);
  auto t=Clock::now();cg_reader_paging_path(out);cg_arena_ram_first(readerBytes>0);cg_arena_limit(readerBytes>0?readerBytes:std::max<int64_t>(0,sceneBytes)*2);if(!cg_arena_begin(out))throw std::runtime_error("Cannot create reader working storage");stage("decode");
  rusage readerStart{},readerEnd{};getrusage(RUSAGE_THREAD,&readerStart);
  cg_archive_input(in);
  int error=dwg_read_file(in,&dwg);auto decoded=Clock::now();__android_log_print(ANDROID_LOG_INFO,"OpenCadCloudLazy","eed=%zu unknown=%zu retainedBytes=%zu",cg_lazy_eed_count(),cg_lazy_unknown_count(),cg_lazy_source_bytes());getrusage(RUSAGE_THREAD,&readerEnd);
  auto cpuMicros=[](const rusage& r){return int64_t(r.ru_utime.tv_sec+r.ru_stime.tv_sec)*1000000+r.ru_utime.tv_usec+r.ru_stime.tv_usec;};
  const auto readerCpuMs=(cpuMicros(readerEnd)-cpuMicros(readerStart))/1000;
  if(error>=DWG_ERR_CRITICAL)throw std::runtime_error("DWG decode failed: "+std::to_string(error));
  stage("geometry");
  Scene scene{};
  const auto layerList = cad_layers::collectAndApply(dwg, selection, scene.materials);
  const auto currentLayer = dwg.header_vars.CLAYER;
  const uint64_t currentLayerId = currentLayer ? currentLayer->absolute_ref : 0;
  scene.host=&host;scene.oleImageBudget=std::max<int64_t>(0,sceneBytes)/4;scene.fills.open(std::string(out)+".fillspool");scene.maxSegments=(INT32_MAX-8)/24;scene.templateBudget=host.templateCacheBytes(std::max<int64_t>(0,sceneBytes)/8);scene.dwg=&dwg;

  scene.reserveLargeSnapBuffer=sizeof(void*)==8&&sceneBytes>=1024LL*1024*1024;
  // Optional curve metadata stays small even on devices with a large scene budget.
  const auto curveBytes = std::clamp<int64_t>(sceneBytes / 32, 0, 8 * 1024 * 1024);
  scene.curveLimit = curveBytes / sizeof(Scene::OrderedCurve);
  // The broker uses the same storage class for both private scratch streams.
  // Reserve predictive coding for RAM-backed opens.
  const bool compactLines=scene.fills.memoryBacked();
  scene.packedLines.setCompact(compactLines);
  scene.spool.open(raw,std::ios::binary);if(!scene.spool)throw std::runtime_error("Cannot create temporary geometry");
  auto* model=dwg_model_space_object(&dwg);
#ifdef __ANDROID__
  // This read-only traversal uses the resolved entity handles and object_map.
  // Only discard the bulk resolution vector after all reader workers joined.
  // Never free its elements, or touch a reader that still needs resolution.
  if(model && !dwg.dirty_refs && !dwg.object_ordered_ref && dwg.object_ref &&
     dwg.num_object_refs>=131072 && cg_arena_owns(dwg.object_ref)){
    const size_t bytes=size_t(dwg.num_object_refs)*sizeof(*dwg.object_ref);
    cg_free(dwg.object_ref);
    dwg.object_ref=nullptr;
    dwg.num_object_refs=0;
    __android_log_print(ANDROID_LOG_INFO,"OccGeometry","resolvedVectorBytes=%zu",bytes);
  }
#endif
  scene.block(model,{});
  const auto unusedLayers = cad_layers::unusedHandles(dwg, scene.consultedLayers);
  scene.consultedLayers.clear();
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","nestedHatchHits=%zu",scene.hatchReuse.hits);
  __android_log_print(ANDROID_LOG_INFO,"OccNest","splineHits=%zu segments=%zu bytes=%zu",
    scene.nestedSpline.hits,scene.nestedSpline.reusedSegments,scene.nestedSpline.bytes());
  scene.nestedSpline.clear();
  scene.hatchReuse.clear();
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
  auto traversed=Clock::now();
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","spoolBytes=%llu fillBytes=%llu",(unsigned long long)scene.packedLines.bytes(),(unsigned long long)scene.fills.bytes());
  __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudStage","rawLines=%zu rawFills=%zu visited=%u bounds=%g,%g,%g,%g",scene.segments,scene.fills.size(),scene.visited,scene.minx,scene.miny,scene.maxx,scene.maxy);
  const bool noGeometry = scene.segments == 0 && scene.instances.empty() &&
                          scene.fills.size() == 0 && scene.oleImages.empty();
  if (noGeometry && !scene.skipped.count("hidden_layer"))
    throw std::runtime_error("No supported model-space geometry (prototype subset)");
  if (noGeometry) {
    // A drawing may start with every populated layer off. Give the layer panel
    // a stable initial view even when there is no visible geometry to fit.
    const auto& low = dwg.header_vars.EXTMIN;
    const auto& high = dwg.header_vars.EXTMAX;
    if (low.x <= high.x && low.y <= high.y &&
        std::max({std::abs(low.x), std::abs(low.y), std::abs(high.x), std::abs(high.y)}) <= 1e15 &&
        std::max(high.x - low.x, high.y - low.y) > 1e-9) {
      scene.minx = low.x;
      scene.miny = low.y;
      scene.maxx = high.x;
      scene.maxy = high.y;
    } else {
      scene.minx = scene.miny = -1;
      scene.maxx = scene.maxy = 1;
    }
  }
  if(scene.segments==0&&!scene.instances.empty()){scene.minx=scene.instances[0].l;scene.miny=scene.instances[0].b;scene.maxx=scene.instances[0].r;scene.maxy=scene.instances[0].t;}
  for(auto& i:scene.instances){scene.minx=std::min(scene.minx,i.l);scene.miny=std::min(scene.miny,i.b);scene.maxx=std::max(scene.maxx,i.r);scene.maxy=std::max(scene.maxy,i.t);}
  for(auto& image:scene.oleImages)for(auto& poly:image.polygons)for(auto p:poly){scene.minx=std::min(scene.minx,p.x);scene.miny=std::min(scene.miny,p.y);scene.maxx=std::max(scene.maxx,p.x);scene.maxy=std::max(scene.maxy,p.y);}
  double cx=(scene.minx+scene.maxx)/2,cy=(scene.miny+scene.maxy)/2,scale=std::max({scene.maxx-scene.minx,scene.maxy-scene.miny,1e-9})/2;
  // Keep every entity, but avoid fitting isolated remote objects when the DWG
  // carries a valid top-down saved working view. This changes only the camera.
  bool savedView=false;double viewX=0,viewY=0,viewScale=0;
  if (selection.fixedFrame()) {
    cx = selection.cx;
    cy = selection.cy;
    scale = selection.scale;
  }
  for(unsigned j=0;!selection.fixedFrame() && j<dwg.num_objects;j++){auto& object=dwg.object[j];if(object.fixedtype!=DWG_TYPE_VPORT)continue;auto p=object.tio.object->tio.VPORT;
   if(!p||!p->name)continue;bool active=dwg.header.version>=R_2007?((uint16_t*)p->name)[0]=='*':p->name[0]=='*';
   double size=std::max(p->VIEWSIZE,p->view_width)/2;
   if(active&&std::isfinite(size)&&size>1e-9&&scale>size*8&&std::abs(p->VIEWDIR.x)<1e-10&&std::abs(p->VIEWDIR.y)<1e-10&&p->VIEWDIR.z>0&&std::abs(p->VIEWTWIST)<1e-10){
    viewX=p->VIEWCTR.x+p->view_target.x;viewY=p->VIEWCTR.y+p->view_target.y;viewScale=size;
    savedView=std::isfinite(viewX)&&std::isfinite(viewY)&&viewX>=scene.minx&&viewX<=scene.maxx&&viewY>=scene.miny&&viewY<=scene.maxy;if(savedView){cx=viewX;cy=viewY;scale=viewScale;break;}
   }
  }
  // All pinned reader allocations, including strdup names, belong to the arena.
  // Geometry now owns value copies; release pages in bulk without revisiting
  // millions of cold CAD fields solely to free them. This decoder process exits
  // after delivering its result and never reuses the invalidated Dwg_Data.
  const auto templateCount=scene.templates.size();const auto templateHits=scene.templateHits;const auto textTemplateHits=scene.textTemplateHits;scene.textTemplates.clear();scene.textMeshes.clear();scene.templates.clear();scene.leafBlocks.clear();const auto units=dwg.header_vars.INSUNITS;const auto arenaBytes=cg_arena_bytes();const auto spilledBytes=cg_arena_spilled();cg_arena_end();dwg={};scene.dwg=nullptr;auto released=Clock::now();stage("cache");
  // Only copied geometry crosses worker boundaries after reader teardown.
  const bool pipeline=parallel && scene.segments>=262144 && sceneBytes>=64*1024*1024 &&
      std::thread::hardware_concurrency()>=2;
  DirectSections sections(out,cx,cy,scale,pipeline);
  if (selection.ordered) sections.useStableOrder(&scene.materials);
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
  size_t emitted=0;std::unique_ptr<FILE,decltype(&std::fclose)> inputGeometry(std::fopen(raw.c_str(),"rb"),std::fclose);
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
  std::vector<RawLine> rows(line_spool::rows);
  for(size_t base=0;base<scene.segments;base+=rows.size()){
   auto count=std::min(rows.size(),scene.segments-base);packedReader.read(inputGeometry.get(),rows.data(),count);
#ifdef __ANDROID__
   reclaim.advance(packedReader.consumed());
#endif
   for(size_t i=0;i<count;i++){auto& row=rows[i];auto& q=row.p;
    auto emit = [&](Edge2 e, uint32_t color, bool primary) {
      visible.push(sections.normalize(e.x,e.y,e.u,e.v,color));
      if (primary) { include(e.x,e.y); include(e.u,e.v); }
      ++emitted;
    };
    const Edge2 edge{q[0],q[1],q[2],q[3]};
    const auto l = std::min(q[0],q[2]), b = std::min(q[1],q[3]);
    const auto r = std::max(q[0],q[2]), t = std::max(q[1],q[3]);
    if (!maskIndex.intersects(l,b,r,t,row.order)) {
      emit(edge, row.ink, true);
      continue;
    }
    const auto ids = maskIndex.candidates(l,b,r,t,row.order);
    cad_layers::maskedLine(scene.materials, row.ink, scene.masks, ids, maskIndex, edge, emit);
   }
  }
#ifdef __ANDROID__
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","reclaimedBytes=%llu",(unsigned long long)reclaim.bytes());
#endif
  visible.finish();
  sections.finishLines();
  inputGeometry.reset();std::remove(raw.c_str());auto normalized=Clock::now();
  // Snap export can overlap fill and tile construction. Report its own elapsed
  // worker time, read only after the worker joins. These stages are not additive.
  double snapMs=0;
  auto writeSnaps=[&](){
   const auto snapStart=Clock::now();
   if (!scene.masks.empty()) {
     size_t kept = 0;
     for (auto& p : scene.snaps) {
       const auto material = uint32_t(p.kind) >> 3;
       if (material) {
         auto color = material - 1;
         if (!cad_layers::maskedPoint(scene.materials, color, scene.masks, maskIndex,
                                      {p.x,p.y}, p.order)) continue;
         p.kind = int((color + 1) << 3) | (p.kind & 7);
       } else if (maskIndex.hides({p.x,p.y}, p.order)) continue;
       scene.snaps[kept++] = p;
     }
     scene.snaps.resize(kept);
   }
   std::sort(scene.snaps.begin(),scene.snaps.end(),[](const Snap& a,const Snap& b){return a.x!=b.x?a.x<b.x:(a.y!=b.y?a.y<b.y:a.kind<b.kind);});
   // Height ambiguity only applies within a visibility group. A hidden layer
   // must not erase a distinct visible point's Z at the same XY.
   for(size_t i=0,j;i<scene.snaps.size();i=j){
    auto& a=scene.snaps[i];
    j=i+1;
    while(j<scene.snaps.size() && scene.snaps[j].x==a.x && scene.snaps[j].y==a.y &&
          (scene.snaps[j].kind >> 3) == (a.kind >> 3)){
     if(!(std::abs(a.z-scene.snaps[j].z)<1e-8))a.z=NAN;
     ++j;
    }
    if(!std::isfinite(a.z))for(size_t k=i+1;k<j;++k)scene.snaps[k].z=NAN;
   }
   scene.snaps.erase(std::unique(scene.snaps.begin(),scene.snaps.end(),[](const Snap& a,const Snap& b){return a.x==b.x&&a.y==b.y&&a.kind==b.kind;}),scene.snaps.end());
   struct SnapRecord { float x,y; int32_t kind; unsigned char z[8]; };
   static_assert(sizeof(SnapRecord)==20);
   // XYZ3 preserves the point and curve strides. Curve material IDs form a
   // trailing array of little-endian uint32s in the same clipped curve order.
   // Keep the point quotas intact. Only curves may use the remaining file space.
   constexpr size_t fileLimit = 48000000, headerBytes = 12;
   static_assert(headerBytes + (2 * Scene::primaryLimit + Scene::recoveredLimit) * sizeof(SnapRecord)
                 <= fileLimit);
   const auto pointCount = static_cast<uint32_t>(scene.snaps.size());
   uint32_t curveCount = 0;
   std::ofstream sf(std::string(out)+".snap",std::ios::binary);
   sf.write(selection.gpu ? "XYZ3" : "XYZ2", 4);
   sf.write(reinterpret_cast<const char *>(&pointCount), sizeof(pointCount));
   sf.write(reinterpret_cast<const char *>(&curveCount), sizeof(curveCount));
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
   const size_t remaining = fileLimit - headerBytes - pointCount * sizeof(SnapRecord);
   const size_t curveBytes = sizeof(SnapCurve) + (selection.gpu ? sizeof(uint32_t) : 0);
   curveCount = scene.writeCurves(sf, maskIndex, cx, cy, scale, remaining / curveBytes);
   // Wipeouts can split one arc into multiple records. Patch the actual count
   // after the single export pass without keeping another copy in memory.
   sf.seekp(8, std::ios::beg);
   sf.write(reinterpret_cast<const char *>(&curveCount), sizeof(curveCount));
   sf.close();
   if(!sf)throw std::runtime_error("Snap close failed");
   snapMs=std::chrono::duration<double,std::milli>(Clock::now()-snapStart).count();
  };
  // Respect the available scene budget and reserve two slots for snaps and sections.
  const unsigned cores=std::max(1u,std::thread::hardware_concurrency());
  const unsigned workers=parallel?std::min(cores,sceneBytes>=256LL*1024*1024?4u:sceneBytes>=96LL*1024*1024?3u:sceneBytes>=32LL*1024*1024?2u:1u):1u;
  auto writeBlocks=[&](){writeBlockInstances(std::string(out)+".blocks",scene.instances,cx,cy,scale,workers>=4);};
  // With a saved viewport the final transform is already known. Once the
  // line scratch is released, overlap independent snap and mesh output with
  // ordered fills. Neither worker touches the reader or the fill stream.
  const unsigned prepareThreads=std::min(3u,workers);
  std::future<void> snapsJob,blocksJob;
  const bool fixedFrame = savedView || selection.fixedFrame();
  if(fixedFrame && !compactLines && prepareThreads>=2){
   // Conditional fills and snaps intern entries into the same palette.
   // Defer masked snap export until after the last fill, alongside tile output.
   if(prepareThreads==3 && (!selection.gpu || scene.masks.empty()))
     snapsJob=std::async(std::launch::async,writeSnaps);
   blocksJob=std::async(std::launch::async,writeBlocks);
  }
  uint64_t fillCount=0,sharedFillCount=0,textFaces=0;
  const bool directFill=fixedFrame && scene.masks.empty();
  auto fill=[&](const FilledTriangle& f){
   // The saved frame fixes the transform. Without masks the original vertex
   // order can be streamed directly, keeping the same degeneracy threshold.
   if(directFill){
    const auto& p=f.p;
    if(std::abs(clipCross({p[0],p[1]},{p[2],p[3]},{p[4],p[5]}))<1e-15)return;
    textFaces+=f.text;
    sections.triangle(p,f.ink);
    ++fillCount;
    return;
   }
   auto emit = [&](ClipPoint a, ClipPoint b, ClipPoint c, uint32_t color, bool primary) {
     if (std::abs(clipCross(a,b,c)) < 1e-15) return;
     double vertices[]{a.x,a.y,b.x,b.y,c.x,c.y};
     textFaces += f.text;
     sections.triangle(vertices,color);
     if (primary) { include(a.x,a.y); include(b.x,b.y); include(c.x,c.y); }
     ++fillCount;
   };
   const auto& p = f.p;
   const auto l = std::min({p[0],p[2],p[4]}), b = std::min({p[1],p[3],p[5]});
   const auto r = std::max({p[0],p[2],p[4]}), t = std::max({p[1],p[3],p[5]});
   const ClipPoint v0{p[0],p[1]}, v1{p[2],p[3]}, v2{p[4],p[5]};
   if (!maskIndex.intersects(l,b,r,t,f.order)) {
     emit(v0,v1,v2,f.ink,true);
     return;
   }
   const auto ids = maskIndex.candidates(l,b,r,t,f.order);
   cad_layers::maskedTriangle(scene.materials, f.ink, scene.masks, ids, maskIndex, v0, v1, v2, emit);
  };
  std::vector<size_t> fillInstances;for(size_t i=0;i<scene.instances.size();i++)if(!scene.instances[i].mesh->fills.empty())fillInstances.push_back(i);
  std::stable_sort(fillInstances.begin(),fillInstances.end(),[&](size_t a,size_t b){return scene.instances[a].fillOrder<scene.instances[b].fillOrder;});
  auto emitInstance=[&](size_t id){auto& i=scene.instances[id];
   if(i.sharedFills&&std::abs(i.m.a*i.m.d-i.m.b*i.m.c)>1e-15){for(const auto &face:i.mesh->fills)textFaces+=face.text;sections.instance(id);fillCount+=i.mesh->fills.size();sharedFillCount+=i.mesh->fills.size();}
   else{uint64_t order=i.fillOrder;for(auto f:i.mesh->fills){for(int k=0;k<3;k++){double x=f.p[k*2],y=f.p[k*2+1];f.p[k*2]=i.m.a*x+i.m.c*y+i.m.x;f.p[k*2+1]=i.m.b*x+i.m.d*y+i.m.y;}f.order=order++;fill(f);}}
  };
  size_t next=0;scene.fills.consume([&](const FilledTriangle& f){while(next<fillInstances.size()&&scene.instances[fillInstances[next]].fillOrder<f.order)emitInstance(fillInstances[next++]);fill(f);});while(next<fillInstances.size())emitInstance(fillInstances[next++]);
  auto filled=Clock::now();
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
  uint64_t n=emitted*4,fn=fillCount*3;std::ofstream marker(out,std::ios::binary);int32_t zero=0;marker.write((char*)&zero,4);if(!marker)throw std::runtime_error("Cannot commit scene marker");marker.close();
  std::ostringstream scaleText;scaleText<<std::setprecision(17)<<scale;
  auto end=Clock::now();auto ms=[](auto a,auto b){return std::chrono::duration_cast<std::chrono::milliseconds>(b-a).count();};
  result="{\"readerCpuMs\":"+std::to_string(readerCpuMs)+",\"readerMajorFaults\":"+std::to_string(readerEnd.ru_majflt-readerStart.ru_majflt)+",\"readerMinorFaults\":"+std::to_string(readerEnd.ru_minflt-readerStart.ru_minflt)+",\"readerInputBlocks\":"+std::to_string(readerEnd.ru_inblock-readerStart.ru_inblock)+",\"savedWorkingView\":"+std::string(savedView?"true":"false")+",\"sharedBlockInstances\":"+std::to_string(scene.instances.size())+",\"sharedBlockSegments\":"+std::to_string([&](){size_t n=0;for(auto& i:scene.instances)if(i.sharedLines)n+=i.mesh->lines.size();return n;}())+",\"sharedFillTriangles\":"+std::to_string(sharedFillCount)+",\"readerArenaBytes\":"+std::to_string(arenaBytes)+",\"pagedReaderBytes\":"+std::to_string(cg_paged_bytes())+",\"maskCount\":"+std::to_string(scene.masks.size())+",\"clippedInserts\":"+std::to_string(scene.clippedInserts)+",\"textCacheHits\":"+std::to_string(textTemplateHits)+",\"fillTriangles\":"+std::to_string(fn/3)+",\"textOutlines\":"+std::to_string(scene.textCount)+",\"fontFallback\":"+(scene.textCount?std::string("true"):std::string("false"))+",\"blockTemplates\":"+std::to_string(templateCount)+",\"blockCacheHits\":"+std::to_string(templateHits)+",\"decodeMs\":"+std::to_string(ms(t,decoded))+",\"geometryMs\":"+std::to_string(ms(decoded,end))+",\"segments\":"+std::to_string(n/4)+",\"readerFlags\":"+std::to_string(error)+",\"traversalMs\":"+std::to_string(ms(decoded,traversed))+",\"releaseMs\":"+std::to_string(ms(traversed,released))+",\"normalizeMs\":"+std::to_string(ms(released,normalized))+",\"snapMs\":"+std::to_string(snapMs)+",\"fillMs\":"+std::to_string(ms(normalized,filled))+",\"tilesMs\":"+std::to_string(ms(filled,end))+",\"skipped\":{";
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
  std::ostringstream origin;origin<<",\"nativeComplete\":"<<(nativeComplete?"true":"false");origin<<std::setprecision(17)<<",\"modelOriginX\":"<<cx<<",\"modelOriginY\":"<<cy;result.pop_back();result+=origin.str();result+=",\"readerSpilledBytes\":"+std::to_string(spilledBytes)+",\"prepareThreads\":"+std::to_string(prepareThreads)+"}";
 }catch(const std::exception& e){result="{\"error\":\""+std::string(e.what())+"\"}";}
 cg_arena_end();std::remove(raw.c_str());std::remove(phase.c_str());std::remove(visible.c_str());std::remove(visibleFill.c_str());return result;
}
