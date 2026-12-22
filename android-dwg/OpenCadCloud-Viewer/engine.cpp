// Keep clipping, tessellation and degenerate-face decisions consistent across
// ARM64 and x86_64. An implicit fused multiply-add changes near-zero tests.
#if defined(__clang__)
#pragma clang fp contract(off)
#endif
#include <sys/resource.h>
#include <future>
#include <array>
#include <thread>
#include "engine_host.h"
#include "geometry/snap_geometry.h"
#include "../OpenCadCloud-core/geometry.h"
namespace geo = opencadcloud::core;
#include "platform_log.h"
#include "reader/dwg_arena.h"
#include "scene/fill_spool.h"
#include "reader/reader_paging.h"
#include "reader/source_archive.h"
extern "C" {
#include "reader/lazy_records.h"
}
#include "scene/render_tiles.h"
#include "scene/direct_sections.h"
#include "geometry/polygon_fill.h"
#include "geometry/hatch_pattern.h"
#include "geometry/spline_geometry.h"
#include "geometry/nested_spline.h"
#include "geometry/cad_projection.h"
#include "geometry/cad_clip.h"
#include "geometry/cad_masks.h"
#include "geometry/cad_transform.h"
#include "text/text_placement.h"
#include "geometry/proxy_stream.h"
#include "geometry/cad_sab.h"
#include "images/cad_ole.h"
#include "text/cad_tch_layout.h"
#include "images/cad_emf.h"
#include "images/cad_bitmap.h"
#include "geometry/cad_fit.h"
#include "geometry/leader_geometry.h"
#include <chrono>
#include <vector>
#include <map>
#include <deque>
#include <set>
#include <string>
#include <fstream>
#include <sstream>
#include <iomanip>
#include <cmath>
#include <algorithm>
#include <stdexcept>
#include <cstdio>
#include <tuple>
#include <memory>
#include <cstring>
extern "C" {
#include "dwg.h"
#include "dwg_api.h"
#include "codepages.h"
char *bit_convert_TU(const BITCODE_TU);
}
#include "scene/placement_style.h"
using Clock=std::chrono::steady_clock;
#include "scene/line_spool.h"
#include "geometry/arc_directions.h"
struct RenderVertex {float x,y;uint32_t rgba;};
static_assert(sizeof(RenderVertex)==12);
struct Snap {double x,y;int kind;bool supplemental;uint64_t order;double z;};
struct CachedLine {double x,y,u,v;uint32_t color;};

struct BlockTemplate {std::vector<CachedLine> lines;std::vector<Snap> snaps;std::vector<FilledTriangle> fills;std::map<std::string,int> skipped;};
struct TextTemplate {std::vector<float> outline;std::vector<FilledTriangle> fills;};
#include "scene/block_capture.h"
#include "scene/block_instances.inc"
#include "geometry/hatch_reuse.h"
struct Scene {
 // Reserved weight 31 carries a per-scene cloud slot, palette index and original
 // line weight. Geometry, foreground and snap flags stay intact.
 std::map<uint64_t,unsigned> cloudSlots;
 unsigned tableSlot=0, tableCount=0;
 unsigned coordinateSlot(Dwg_Object* insert,Dwg_Object_BLOCK_HEADER* b){
  if(!b || b->num_inserts!=1 || b->num_owned<13 || b->num_owned>1286 ||
     b->blkisxref || b->base_pt.x || b->base_pt.y || tableCount>=32767)return 0;
  char* name=nullptr; int allocated=0;
  bool named=dwg_dynapi_entity_utf8text(b,"BLOCK_HEADER","name",&name,&allocated,nullptr)
             && name && (!strncmp(name,"OCC_XY_",7)||!strncmp(name,"OCC_XYZ_",8));
  if(allocated)cg_free(name);
  if(!named)return 0;
  // Cloud slots use 15 bits. Reserve the high half for coordinate tables.
  return cloudSlots.emplace(insert->handle.value,0x8000u + ++tableCount).first->second;
 }
 void tagCloud(Dwg_Object* o){
  if(tableSlot && (o->fixedtype==DWG_TYPE_LINE || o->fixedtype==DWG_TYPE_MTEXT)){
   int aci=o->tio.entity->color.index;
   if(aci>0 && aci<=255)ink=(ink&0x07000000u)|0xf0000000u|(tableSlot<<8)|unsigned(aci);
   return;
  }
  const auto h=o->handle.value;
  if(o->fixedtype==DWG_TYPE_LWPOLYLINE){
   auto p=o->tio.entity->tio.LWPOLYLINE;
   if(!p || !(p->flag&512) || p->num_points!=32 || !p->bulges || p->num_bulges!=32)return;
   for(unsigned i=0;i<32;i++)if(!(std::abs(p->bulges[i]-.414213562373095)<=1e-8))return;
   if(cloudSlots.size()<32767)cloudSlots.emplace(h,cloudSlots.size()+1);
  }else if(o->fixedtype!=DWG_TYPE_MTEXT || cloudSlots.empty())return;
  auto slot=cloudSlots.find(o->fixedtype==DWG_TYPE_MTEXT?h-1:h);
  if(slot==cloudSlots.end() || slot->second>=0x8000u)return;
  constexpr unsigned palette[]={1,2,3,4,5,6,7,8,9,30,40,110,150,200,230};
  for(unsigned i=0;i<15;i++)if((ink&0xffffff)==dwg_rgb_palette_index(palette[i])){
   ink=(ink&0x07000000u)|0xf8000000u|(slot->second<<9)|(i<<5)|(ink>>27);
   return;
  }
 }
 HatchReuse hatchReuse;
 NestedSpline nestedSpline;
 std::vector<CadClip> activeClips;unsigned clippedInserts=0;
 std::map<unsigned long long,std::vector<double>> clipDefinitions;
 bool pushClip(unsigned long long handle,Mat m){
  auto found=clipDefinitions.find(handle);
  if(found==clipDefinitions.end()){
   char name[32];snprintf(name,sizeof(name),"%llX",handle);
   found=clipDefinitions.emplace(handle,host->clip(name)).first;
  }
  auto& values=found->second;if(values.size()<7)return false;CadClip clip;clip.inverted=values[0]!=0;
  for(size_t i=1;i+1<values.size();i+=2)clip.polygon.push_back({m.a*values[i]+m.c*values[i+1]+m.x,m.b*values[i]+m.d*values[i+1]+m.y});
  clip.prepare();activeClips.push_back(std::move(clip));clippedInserts++;return true;
 }

 std::map<unsigned long long,std::map<unsigned long long,unsigned long long>> drawOrder;bool orderLoaded=false;
 std::vector<CadMask> masks;uint64_t order=0;
 FillSpool fills;
 bool snapExcluded=false;bool leaderCrossing=false;
 bool textFill=false,textFillEnabled=true;
 CadEngineHost* host=nullptr;unsigned textCount=0;std::set<uint64_t> registeredTextStyles;
 std::map<std::tuple<std::string,std::string,double,double>,TextTemplate> textTemplates;
 std::map<std::tuple<std::string,std::string,double,double,uint32_t>,std::shared_ptr<BlockTemplate>> textMeshes;
 size_t hatchLines=0,patternLines=0,hatchCount=0;
 size_t textMeshBytes=0;
 // Map iterators stay valid while other entries are inserted or evicted.
 // Rotate full templates so early sheets cannot monopolize the cache.
 std::deque<std::pair<decltype(textTemplates)::iterator,size_t>> textAge;
 size_t textTemplateBytes=0;unsigned textTemplateHits=0;
 void rememberText(const decltype(textTemplates)::key_type& key,TextTemplate&& item){
  const size_t budget=std::min<size_t>(16*1024*1024,templateBudget/4);
  const size_t bytes=item.outline.size()*sizeof(float)+item.fills.size()*sizeof(FilledTriangle)
                    +std::get<0>(key).size()+std::get<1>(key).size()+256;
  if(bytes>budget)return;
  while(bytes>budget-textTemplateBytes){
   const auto oldest=textAge.front();
   textTemplates.erase(oldest.first);
   textTemplateBytes-=oldest.second;
   textAge.pop_front();
  }
  auto [entry,inserted]=textTemplates.emplace(key,std::move(item));
  if(inserted){
   textAge.emplace_back(entry,bytes);
   textTemplateBytes+=bytes;
  }
 }
 std::map<std::tuple<unsigned,uint32_t,uintptr_t>,std::shared_ptr<BlockTemplate>> templates;
 std::map<unsigned,bool> leafBlocks;
 std::set<std::tuple<unsigned,uint32_t,uintptr_t>> uncachedTemplates;
 BlockTemplate* capture=nullptr;size_t templateBudget=0,templateBytes=0;unsigned templateHits=0;
 BlockCapture captureBudget;

 std::vector<BlockInstance> instances;
 std::vector<Snap> snaps;
 static constexpr size_t primaryLimit=1000000, recoveredLimit=65536;
 bool reserveLargeSnapBuffer=false;
 size_t endpointSnaps=0,featureSnaps=0,supplementalSnaps=0;
 void snap(Mat m,double x,double y,int kind,double z=0,bool supplemental=false){
  if(snapExcluded||kind==3)return;
  // Block capture is local and must remain independent of scene quotas.
  auto& used=supplemental?supplementalSnaps:(kind==0?endpointSnaps:featureSnaps);
  if(!capture&&used>=(supplemental?recoveredLimit:primaryLimit))return;
  const auto w=transform(m,{x,y,z});
  if(!std::isfinite(w.x)||!std::isfinite(w.y))return;
  const Snap point{w.x,w.y,kind,supplemental,order,w.z};
  if(capture){
   if(captureBudget.accept<Snap>())capture->snaps.push_back(point);
   return;
  }
  for(const auto& clip:activeClips)if(!clip.contains({w.x,w.y}))return;
  // Dense scenes otherwise copy tens of MiB during successive vector growth.
  // Reserve address space only after substantial use. Construct points on demand.
  if(reserveLargeSnapBuffer&&snaps.size()==262144){
   try{snaps.reserve(2*primaryLimit+recoveredLimit);}
   catch(const std::bad_alloc&){ /* Keep ordinary vector growth available. */ }
  }
  snaps.push_back(point);
  ++used;
 }
 void straight(Mat m,double x,double y,double u,double v){line(m,x,y,u,v);snap(m,x,y,0);snap(m,u,v,0);snap(m,(x+u)/2,(y+v)/2,1);}
 std::map<std::string,int> notices;
 Dwg_Data* dwg; std::ofstream spool;line_spool::Writer packedLines{spool};size_t segments=0,maxSegments=0;double minx=0,miny=0,maxx=0,maxy=0; uint32_t ink=0x1ffffff; std::map<std::string,int> skipped; std::set<unsigned> stack; unsigned visited=0;
 void line(Mat m,double x,double y,double u,double v){
  double q[]={m.a*x+m.c*y+m.x,m.b*x+m.d*y+m.y,m.a*u+m.c*v+m.x,m.b*u+m.d*v+m.y};
  for(double n:q)if(!std::isfinite(n)||std::abs(n)>1e15){skipped["invalid_coordinates"]++;return;}
  if(capture){if(captureBudget.accept<CachedLine>())capture->lines.push_back({q[0],q[1],q[2],q[3],ink|(snapExcluded?(leaderCrossing?0x4000000u:0x2000000u):0u)});return;}
  auto emit=[&](Edge2 part){
  if(segments==0){minx=maxx=part.x;miny=maxy=part.y;}
  minx=std::min({minx,part.x,part.u});miny=std::min({miny,part.y,part.v});maxx=std::max({maxx,part.x,part.u});maxy=std::max({maxy,part.y,part.v});
  RawLine row{{part.x,part.y,part.u,part.v},ink|(snapExcluded?(leaderCrossing?0x4000000u:0x2000000u):0u),++order};packedLines.push(row);segments++;
  };
  if(activeClips.empty()){emit({q[0],q[1],q[2],q[3]});return;}
  std::vector<Edge2> pieces{{q[0],q[1],q[2],q[3]}};
  for(auto& clip:activeClips){std::vector<Edge2> next;for(auto part:pieces){auto clipped=clip.line(part);next.insert(next.end(),clipped.begin(),clipped.end());}pieces=std::move(next);if(pieces.empty())return;}
  for(auto part:pieces)emit(part);
 }
 bool plane(BITCODE_BE e){return std::abs(e.x)<1e-8&&std::abs(e.y)<1e-8&&std::isfinite(e.z);}
 Mat ocs(Mat m,BITCODE_BE e){return e.z<0?mul(m,Mat{-1,0,0,1,0,0}):m;}
 bool validExtrusion(BITCODE_BE e){double n=hypot(hypot(e.x,e.y),e.z);return std::isfinite(n)&&n>1e-15;}
 Mat projectedOcs(Mat m,BITCODE_BE e,double elevation){auto a=cadAxes({e.x,e.y,e.z});return mul(m,basis(a.x,a.y,a.z,{a.z.x*elevation,a.z.y*elevation,a.z.z*elevation}));}
 ArcDirections directions;
 // Each shared endpoint of a connected run needs only one transform.
 // Keep clipping and template capture on the original per-edge path.
 template<class Sample> void curveRun(const Mat& m,int n,Sample sample){
  auto first=sample(0);
  if(capture || !activeClips.empty()){
   for(int i=1;i<=n;++i){
    auto next=sample(i);
    line(m,first.x,first.y,next.x,next.y);
    if(captureBudget.full())return;
    first=next;
   }
   return;
  }
  auto project=[&](auto p){
   return ArcDirections::Point{m.a*p.x+m.c*p.y+m.x,m.b*p.x+m.d*p.y+m.y};
  };
  auto valid=[](auto p){return std::abs(p.x)<=1e15 && std::abs(p.y)<=1e15;};
  auto include=[&](auto p){
   minx=std::min(minx,p.x);miny=std::min(miny,p.y);
   maxx=std::max(maxx,p.x);maxy=std::max(maxy,p.y);
  };
  const uint32_t color=ink|(snapExcluded?(leaderCrossing?0x4000000u:0x2000000u):0u);
  auto prev=project(first);
  bool ok=valid(prev),included=false;
  for(int i=1;i<=n;++i){
   auto next=project(sample(i));
   bool good=valid(next);
   if(ok && good){
    if(!included){
     if(!segments){minx=maxx=prev.x;miny=maxy=prev.y;}
     else include(prev);
    }
    include(next);
    ++order;
    if(included)packedLines.extend(next.x,next.y);
    else packedLines.push({{prev.x,prev.y,next.x,next.y},color,order});
    ++segments;
    included=true;
   }else{
    ++skipped["invalid_coordinates"];
    included=false;
   }
   prev=next;
   ok=good;
  }
 }
 void arc(Mat m,double x,double y,double r,double a,double sweep,int minimum=1){
  if(!std::isfinite(r)||!std::isfinite(a)||!std::isfinite(sweep)||r<0||
     !std::isfinite(x)||!std::isfinite(y)){
   skipped["invalid_arc"]++;
   return;
  }
  snap(m,x,y,2,0,r==0);
  // Every point on a zero-radius arc coincides with its center.
  if(r==0){
   notices["zero_radius_arc"]++;
   return;
  }
  bool circle=std::abs(std::abs(sweep)-2*M_PI)<1e-8;
  if(!circle){snap(m,x+r*cos(a),y+r*sin(a),0);snap(m,x+r*cos(a+sweep),y+r*sin(a+sweep),0);snap(m,x+r*cos(a+sweep/2),y+r*sin(a+sweep/2),1);}
  if(circle)for(int i=0;i<4;i++)snap(m,x+r*cos(i*M_PI/2),y+r*sin(i*M_PI/2),3);
  const geo::ArcSamples samples(a, sweep, minimum);
  const int n = samples.segments();
  // Reuse adjacent endpoints and the exact 2-degree unit circle samples.
  static const auto unit=[]{
   std::array<std::pair<double,double>,181> samples{};
   for(int i=0;i<=180;++i){double t=2*M_PI*i/180;samples[i]={cos(t),sin(t)};}
   return samples;
  }();
  const bool standard=n==180 && a==0 && sweep==2*M_PI;
  const auto* cached=standard?nullptr:directions.lookup(a,sweep,n);
  curveRun(m,n,[&](int i)->ArcDirections::Point{
   if(!i)return {x+r*cos(a),y+r*sin(a)};
   if(standard)return {x+r*unit[i].first,y+r*unit[i].second};
   if(cached)return {x+r*cached[i-1].x,y+r*cached[i-1].y};
   const double z = samples.angle(i);
   return {x+r*cos(z),y+r*sin(z)};
  });
 }
 void edge(Mat m,double x,double y,double u,double v,double bulge){
  double chord=hypot(u-x,v-y);
  if(!std::isfinite(bulge)){skipped["invalid_bulge"]++;return;}
  const double sweep = geo::bulgeSweep(bulge, [](double b) { return atan(b); });
  if (std::abs(sweep) < geo::angularStep || chord < 1e-12) {
   straight(m,x,y,u,v);
   return;
  }
  const auto [cx, cy] = geo::bulgeCenter({x,y}, {u,v}, bulge);
  arc(m,cx,cy,hypot(x-cx,y-cy),atan2(y-cy,x-cx),sweep,16);
 }
 void polyCenter(Mat m,Dwg_Entity_LWPOLYLINE* p){
  double x,y;
  if((p->flag&512)&&cadPolylineCenter(p->num_points,[&](size_t i){return p->points[i];},[&](size_t i){return p->bulges&&i<p->num_bulges?p->bulges[i]:0;},x,y))snap(m,x,y,6);
 }
 void triangle(Mat m,double x,double y,double u,double v,double a,double b){

  if(std::abs((u-x)*(b-y)-(a-x)*(v-y))<1e-15)return;
  FilledTriangle source{{m.a*x+m.c*y+m.x,m.b*x+m.d*y+m.y,m.a*u+m.c*v+m.x,m.b*u+m.d*v+m.y,m.a*a+m.c*b+m.x,m.b*a+m.d*b+m.y},ink,textFill};
  for(double n:source.p)if(!std::isfinite(n)||std::abs(n)>1e15){skipped["invalid_fill"]++;return;}
  if(capture){if(captureBudget.accept<FilledTriangle>())capture->fills.push_back(source);return;}
  if(activeClips.empty()){

   source.order=++order;fills.push_back(source);return;
  }
  std::vector<ClipPolygon> pieces{{{source.p[0],source.p[1]},{source.p[2],source.p[3]},{source.p[4],source.p[5]}}};
  for(auto& clip:activeClips){std::vector<ClipPolygon> next;for(auto& p:pieces){auto clipped=clip.fill(p);next.insert(next.end(),clipped.begin(),clipped.end());}pieces=std::move(next);if(pieces.empty())return;}
  for(auto& p:pieces)for(size_t i=2;i<p.size();i++){
   if(std::abs(clipCross(p[0],p[i-1],p[i]))<1e-15)continue;

   fills.push_back({{p[0].x,p[0].y,p[i-1].x,p[i-1].y,p[i].x,p[i].y},ink,textFill,++order});
  }
 }
 void hatch(Dwg_Entity_HATCH* p,Mat m){
  if(!validExtrusion(p->extrusion)||p->num_paths>10000||p->style>2){
   skipped["HATCH_special"]++;
   return;
  }
  if(!p->paths){
   // LibreDWG also zeros the path count on overflow. Require evidence
   // that decoding reached the pattern or seed fields after the loops.
   const bool decodedTail=p->pattern_type==1||p->pattern_type==2||
                          (p->num_seeds>0&&p->seeds);
   if(p->num_paths==0&&p->is_solid_fill&&decodedTail)
    notices["HATCH_empty_boundary"]++;
   else
    skipped["HATCH_special"]++;
   return;
  }
  m=projectedOcs(m,p->extrusion,p->elevation);
  auto emitFace=[&](double x,double y,double u,double v,double a,double b){triangle(m,x,y,u,v,a,b);};
  auto emitEdge=[&](double x,double y,double u,double v){line(m,x,y,u,v);};
  const bool nested=stack.size()>2;
  if(nested)if(auto mesh=hatchReuse.find(p)){mesh->replay(emitFace,emitEdge);return;}
  std::vector<Edge2> edges;
  // A valid hatch may combine many individually bounded loops/curve samples.
  // Keep all boundary edges; the isolated decoder's adaptive memory watchdog
  // controls total working memory instead of an arbitrary aggregate edge cap.
  auto add=[&](double x,double y,double u,double v){edges.push_back({x,y,u,v});};
  auto curve = [&](double x, double y, double ux, double uy, double vx, double vy,
                   double a, double sweep) {
   if (!std::isfinite(a) || !std::isfinite(sweep) || std::abs(sweep) > 2*M_PI+1e-6)
    throw std::runtime_error("Invalid hatch arc");
   const geo::ArcSamples samples(a, sweep, 1);
   for (unsigned i = 0; i < samples.segments(); ++i) {
    const double t = samples.angle(i), z = samples.angle(i+1);
    add(x+ux*cos(t)+vx*sin(t), y+uy*cos(t)+vy*sin(t),
        x+ux*cos(z)+vx*sin(z), y+uy*cos(z)+vy*sin(z));
   }
  };
  // Match the web viewer: gradients use the entity solid color; island styles
  // select external/outermost loops before polygon triangulation.
  std::vector<unsigned> paths;for(unsigned i=0;i<p->num_paths;i++)paths.push_back(i);
  std::stable_sort(paths.begin(),paths.end(),[&](unsigned a,unsigned b){auto rank=[&](unsigned i){return (p->paths[i].flag&1)?0:(p->paths[i].flag&16)?1:2;};return rank(a)<rank(b);});
  if(p->style==2&&paths.size()>1)paths.resize(1);
  if(p->style==1){std::vector<unsigned> outer;for(auto i:paths)if(p->paths[i].flag&17)outer.push_back(i);if(!outer.empty())paths=std::move(outer);}
  for(unsigned i:paths){auto& path=p->paths[i];if(path.num_segs_or_paths>100000){skipped["HATCH_invalid"]++;return;}
   if(path.flag&2){if(!path.polyline_paths)continue;for(unsigned j=0;j<path.num_segs_or_paths;j++){auto& a=path.polyline_paths[j];auto& b=path.polyline_paths[(j+1)%path.num_segs_or_paths];double bulge=a.bulge,x=a.point.x,y=a.point.y,u=b.point.x,v=b.point.y;
    if (std::abs(bulge) < 1e-10) {
     add(x,y,u,v);
    } else {
     const auto [cx, cy] = geo::bulgeCenter({x,y}, {u,v}, bulge);
     const double radius = hypot(x-cx,y-cy);
     const double sweep = geo::bulgeSweep(bulge, [](double b) { return atan(b); });
     curve(cx,cy,radius,0,0,radius,atan2(y-cy,x-cx),sweep);
    }
   }}else{if(!path.segs)continue;for(unsigned j=0;j<path.num_segs_or_paths;j++){auto& e=path.segs[j];if(e.curve_type==1)add(e.first_endpoint.x,e.first_endpoint.y,e.second_endpoint.x,e.second_endpoint.y);else if(e.curve_type==2||e.curve_type==3){
     // HATCH angles advance in the edge's own direction. A clockwise
     // boundary mirrors both parameters, including arcs crossing zero.
     double start=e.start_angle, sweep=e.end_angle-start;
     if(sweep<=0 && sweep>-2*M_PI) sweep+=2*M_PI;
     if(!e.is_ccw){start=-start;sweep=-sweep;}
     double ux=e.curve_type==2?e.radius:e.endpoint.x,uy=e.curve_type==2?0:e.endpoint.y,ratio=e.curve_type==2?1:e.minor_major_ratio;curve(e.center.x,e.center.y,ux,uy,-uy*ratio,ux*ratio,start,sweep);}else if(e.curve_type==4){
 std::vector<SplinePoint> cp;std::vector<double> knots;int degree=e.degree;
 if(e.control_points&&e.knots&&e.num_control_points<=100000&&e.num_knots==e.num_control_points+degree+1){for(unsigned k=0;k<e.num_control_points;k++)cp.push_back({e.control_points[k].point.x,e.control_points[k].point.y,e.is_rational?e.control_points[k].weight:1});knots.assign(e.knots,e.knots+e.num_knots);}
 else if(e.fitpts&&e.num_fitpts<=128){std::vector<SplinePoint> fit;for(unsigned k=0;k<e.num_fitpts;k++)fit.push_back({e.fitpts[k].x,e.fitpts[k].y,1});interpolateSpline(fit,degree,knots,cp);}
 if(degree<1||degree>15||cp.size()<=size_t(degree)||knots.size()!=cp.size()+degree+1){
  skipped["HATCH_invalid_spline"]++;
  return;
 }
 // The first knot is outside the active de Boor intervals. Some clamped
 // boundaries store a positive subnormal there before repeated zeros.
 const bool clampStart=!e.is_periodic&&knots.front()>0&&
     std::fpclassify(knots.front())==FP_SUBNORMAL&&
     std::all_of(knots.begin()+1,knots.begin()+degree+1,[](double t){return t==0;})&&
     knots[degree+1]>0;
 if(clampStart)knots.front()=0;
 // Repeated end knots can differ by one representable value after rounding.
 // Keep the active interval intact and repair only an out-of-order tail.
 const auto endKnot=knots.begin()+cp.size();
 const double endValue=*endKnot;
 const bool clampEnd=!e.is_periodic&&std::isfinite(endValue)&&
     endValue>knots[cp.size()-1]&&!std::is_sorted(endKnot,knots.end())&&
     std::all_of(endKnot+1,knots.end(),[endValue](double t){
      return std::isfinite(t)&&std::nextafter(t,endValue)==endValue;
     });
 if(clampEnd)std::fill(endKnot+1,knots.end(),endValue);
 const auto validPoint=[](SplinePoint v){
  return std::isfinite(v.x)&&std::isfinite(v.y)&&std::isfinite(v.w)&&v.w>0;
 };
 if(!std::is_sorted(knots.begin(),knots.end())||
    !std::all_of(knots.begin(),knots.end(),[](double v){return std::isfinite(v);})||
    !std::all_of(cp.begin(),cp.end(),validPoint)){
  skipped["HATCH_invalid_spline"]++;
  return;
 }
 if(clampStart)notices["HATCH_spline_start_normalized"]++;
 if(clampEnd)notices["HATCH_spline_end_normalized"]++;
 for(size_t k=degree;k<cp.size();k++){double a=knots[k],b=knots[k+1];if(b<=a)continue;auto prev=splineAt(a,degree,knots,cp);for(int n=1;n<=32;n++){auto next=splineAt(a+(b-a)*n/32,degree,knots,cp);add(prev.x,prev.y,next.x,next.y);prev=next;}}
 }else{skipped["HATCH_unknown_boundary"]++;return;}}}
  }
  if(edges.empty())return;
  HatchReuse::Builder builder(hatchReuse,p,nested?templateBudget/8:0);
  if(p->is_solid_fill){
   fillPolygon(edges,[&](double x,double y,double u,double v,double a,double b){
    builder.face({x,y,u,v,a,b});emitFace(x,y,u,v,a,b);
   });
   for(auto e:edges){builder.edge(e);emitEdge(e.x,e.y,e.u,e.v);}
   builder.finish();return;
  }
  if(!p->deflines||p->num_deflines>128){skipped["HATCH_pattern"]++;return;}
  for(unsigned i=0;i<p->num_deflines;i++)cadHatchPattern(edges,p->deflines[i],
   [&](double x,double y,double u,double v){builder.edge({x,y,u,v});emitEdge(x,y,u,v);},
   [&](const char* reason){builder.cancel();skipped[reason]++;});
  builder.finish();
 }
 void text(void* entity,const char* type,const char* field,Mat m,double x,double y,double height,double angle,double width,int ha,int va,double wrap=0,double fitSpan=0,const char* supplied=nullptr,BITCODE_H suppliedStyle=nullptr,bool frame=false,int background=0,uint32_t backgroundColor=0,double padding=.1){
  if(!std::isfinite(height)||height<=0||!std::isfinite(width)||width==0){skipped["invalid_text"]++;return;}
  char* value=nullptr;int allocated=0;
  if(supplied)value=const_cast<char*>(supplied);else if(!dwg_dynapi_entity_utf8text(entity,type,field,&value,&allocated,nullptr)||!value)return;
  BITCODE_H styleRef=suppliedStyle;char* font=nullptr;int fontAllocated=0;
  if((suppliedStyle||dwg_dynapi_entity_value(entity,type,"style",&styleRef,nullptr))&&styleRef){auto st=dwg_ref_object(dwg,styleRef);if(st&&st->fixedtype==DWG_TYPE_STYLE)dwg_dynapi_entity_utf8text(st->tio.object->tio.STYLE,"STYLE","name",&font,&fontAllocated,nullptr);}
  if(styleRef&&registeredTextStyles.insert(styleRef->absolute_ref).second){
   auto st=dwg_ref_object(dwg,styleRef);char* filename=nullptr;int fileAllocated=0;
   if(st&&st->fixedtype==DWG_TYPE_STYLE&&dwg_dynapi_entity_utf8text(st->tio.object->tio.STYLE,"STYLE","font_file",&filename,&fileAllocated,nullptr)&&filename){
    try{host->registerTextStyle(font?font:"STANDARD",filename);}catch(...){if(fileAllocated)cg_free(filename);if(allocated)cg_free(value);if(fontAllocated)cg_free(font);throw;}
   }
   if(fileAllocated)cg_free(filename);
  }
  const auto key=std::make_tuple(std::string(value),std::string(font?font:"STANDARD"),wrap,height);
  if(allocated)cg_free(value);if(fontAllocated)cg_free(font);
  auto found=textTemplates.find(key);TextTemplate prepared;
  bool cached=found!=textTemplates.end();
  if(cached)textTemplateHits++;
  else {
   int objectError=0;auto object=dwg_obj_generic_to_object(entity,&objectError);char handle[32]{};if(object)snprintf(handle,sizeof(handle),"%llX",(unsigned long long)object->handle.value);
   auto encoding=dwg_codepage_dxfstr((Dwg_Codepage)dwg->header.codepage);
   try {prepared.outline=host->outline(std::get<0>(key),std::get<1>(key),encoding?encoding:"WINDOWS-1252",dwg->header.version>=R_2007,handle,wrap,height);}
   catch(const std::exception&){skipped["text_outline_failed"]++;return;}
  }
  const auto& p=cached?found->second.outline:prepared.outline;const auto length=p.size();
  if(length<4)return;
  double oblique=0;BITCODE_BS generation=0;
  if(!supplied&&std::string(type)!="MTEXT"){dwg_dynapi_entity_value(entity,type,"oblique_angle",&oblique,nullptr);dwg_dynapi_entity_value(entity,type,"generation",&generation,nullptr);}
  Mat t=cadTextPlacement(m,{p[0],p[1],p[2],p[3]},x,y,height,angle,width,ha,va,fitSpan,oblique,generation);
  if(frame||background){double pad=std::max(0.0,padding);double x0=p[0]-pad,y0=p[1]-pad,x1=p[2]+pad,y1=p[3]+pad;
   if(background){ClipPolygon bounds;for(auto v:std::vector<ClipPoint>{{x0,y0},{x1,y0},{x1,y1},{x0,y1}}){auto q=transform(t,{v.x,v.y,0});bounds.push_back({q.x,q.y});}addMask(std::move(bounds));if(background==2){auto color=ink;ink=backgroundColor;triangle(t,x0,y0,x1,y0,x1,y1);triangle(t,x0,y0,x1,y1,x0,y1);ink=color;}}
   if(frame){line(t,x0,y0,x1,y0);line(t,x1,y0,x1,y1);line(t,x1,y1,x0,y1);line(t,x0,y1,x0,y0);}
  }
  const auto inheritedInk=ink;
  struct FillScope {bool& value;bool previous;~FillScope(){value=previous;}} scope{textFill,textFill};textFill=true;
  const bool emitOutline=capture||!activeClips.empty();
  std::vector<Edge2> outline;
  if(!cached&&textFillEnabled)outline.reserve((length-4)/6);
  int runColor=0;
  auto colorInk=[&](int color){return (tableSlot || color==0)?inheritedInk:color<0?uint32_t(-int64_t(color)-1):color==7?0x1ffffff:dwg_rgb_palette_index(color);};
  auto flush=[&](){if(!cached&&textFillEnabled&&!outline.empty())fillText(outline,[&](double a,double b,double c,double d,double e,double f){
   prepared.fills.push_back({{a,b,c,d,e,f},uint32_t(runColor),true});
  });outline.clear();};
  if(emitOutline||(!cached&&textFillEnabled))for(size_t i=4;i+5<length;i+=6){
   int color=(int)p[i+4];if(color!=runColor){flush();runColor=color;}
   if(emitOutline){ink=colorInk(color);line(t,p[i],p[i+1],p[i+2],p[i+3]);}
   if(captureBudget.full()){ink=inheritedInk;return;}
   if(!cached&&textFillEnabled){if(p[i+5]!=0)outline.push_back({p[i],p[i+1],p[i+2],p[i+3]});else flush();}
  }
  flush();
  const auto& triangles=cached?found->second.fills:prepared.fills;
  if(!capture&&activeClips.empty()){
   auto meshKey=std::tuple_cat(key,std::make_tuple(inheritedInk|(snapExcluded?(leaderCrossing?0x4000000u:0x2000000u):0u)));
   auto known=textMeshes.find(meshKey);std::shared_ptr<BlockTemplate> mesh;
   const size_t estimate=(length-4)/6*sizeof(CachedLine)+triangles.size()*sizeof(FilledTriangle);
   if(known!=textMeshes.end())mesh=known->second;
   else if(textMeshBytes+estimate<=templateBudget/2){
    mesh=std::make_shared<BlockTemplate>();
    for(size_t i=4;i+5<length;i+=6)mesh->lines.push_back({p[i],p[i+1],p[i+2],p[i+3],colorInk((int)p[i+4])|(snapExcluded?(leaderCrossing?0x4000000u:0x2000000u):0u)});
    for(auto f:triangles){f.ink=colorInk(int32_t(f.ink));mesh->fills.push_back(f);}textMeshBytes+=estimate;textMeshes.emplace(std::move(meshKey),mesh);
   }
   if(mesh)replay(mesh,t);
   else{for(size_t i=4;i+5<length;i+=6){ink=colorInk((int)p[i+4]);line(t,p[i],p[i+1],p[i+2],p[i+3]);}for(auto f:triangles){ink=colorInk(int32_t(f.ink));triangle(t,f.p[0],f.p[1],f.p[2],f.p[3],f.p[4],f.p[5]);}}
  }else for(const auto& f:triangles){ink=colorInk(int32_t(f.ink));triangle(t,f.p[0],f.p[1],f.p[2],f.p[3],f.p[4],f.p[5]);}
  ink=inheritedInk;textCount++;
  if(!cached&&textFillEnabled)rememberText(key,std::move(prepared));


 }
 template<class T> void singleText(T* p,const char* type,const char* field,Mat m,const char* overrideText=nullptr){
  if(!validExtrusion(p->extrusion)){skipped[std::string(type)+"_invalid_extrusion"]++;return;}
  m=projectedOcs(m,p->extrusion,p->elevation);const int ha=p->horiz_alignment,va=p->vert_alignment;
  const bool fit=ha==3||ha==5;
  auto at=fit||(!ha&&!va)?p->ins_pt:p->alignment_pt;
  double dx=p->alignment_pt.x-p->ins_pt.x,dy=p->alignment_pt.y-p->ins_pt.y;
  double span=fit?hypot(dx,dy):0;double angle=span>1e-12?atan2(dy,dx):p->rotation;
  text(p,type,field,m,at.x,at.y,p->height,angle,p->width_factor?p->width_factor:1,ha,va,0,span,overrideText,p->style);
 }
 uint32_t resolve(const Dwg_Color& c,uint32_t layer,uint32_t blockColor){
  const auto& color=placementBookColor(c,[&](BITCODE_H ref){return dwg_ref_object(dwg,ref);});
  return placementColor(color,layer,blockColor,dwg_rgb_palette_index);
 }
 bool zeroLayer(Dwg_Object_LAYER* l){
  if(!l||!l->name)return false;
  if(dwg->header.version>=R_2007){auto n=(const uint16_t*)l->name;return n[0]=='0'&&n[1]==0;}
  return l->name[0]=='0'&&l->name[1]==0;
 }
 void replay(const std::shared_ptr<BlockTemplate>& mesh,Mat m){const auto& t=*mesh;
  if(activeClips.empty()&&(!t.lines.empty()||!t.fills.empty())){
   BlockInstance instance{mesh,m,order};
   auto include=[&](double x,double y){double u=m.a*x+m.c*y+m.x,v=m.b*x+m.d*y+m.y;instance.l=std::min(instance.l,u);instance.b=std::min(instance.b,v);instance.r=std::max(instance.r,u);instance.t=std::max(instance.t,v);};
   for(auto& l:t.lines){include(l.x,l.y);include(l.u,l.v);}for(auto& f:t.fills)for(int k=0;k<3;k++)include(f.p[k*2],f.p[k*2+1]);
   if(std::isfinite(instance.l)&&std::isfinite(instance.r)&&std::isfinite(instance.b)&&std::isfinite(instance.t)){
    order+=t.lines.size();instance.fillOrder=order+1;order+=t.fills.size();instances.push_back(instance);
    for(auto p:t.snaps)snap(m,p.x,p.y,p.kind,p.z,p.supplemental);return;
   }
  }
  for(auto l:t.lines){ink=l.color;line(m,l.x,l.y,l.u,l.v);}
  for(auto p:t.snaps)snap(m,p.x,p.y,p.kind,p.z,p.supplemental);
  for(auto f:t.fills){ink=f.ink;bool previous=textFill;textFill=f.text;triangle(m,f.p[0],f.p[1],f.p[2],f.p[3],f.p[4],f.p[5]);textFill=previous;}
 }
 void block(Dwg_Object* b,Mat m,uint32_t blockColor=0x1ffffff,Dwg_Object_LAYER* inherited=nullptr){
  if(!b||b->fixedtype!=DWG_TYPE_BLOCK_HEADER){skipped["missing_block"]++;return;}
  if (stack.size() >= 32) { skipped["block_depth_limit"]++; return; }
  if (!stack.insert(b->index).second) { skipped["recursive_block"]++; return; }
  if(!orderLoaded){orderLoaded=true;for(unsigned n=0;n<dwg->num_objects;n++){auto& o=dwg->object[n];if(o.fixedtype!=DWG_TYPE_SORTENTSTABLE)continue;auto table=o.tio.object->tio.SORTENTSTABLE;if(!table->block_owner||!table->ents||!table->sort_ents||table->num_ents>dwg->num_objects)continue;auto& map=drawOrder[table->block_owner->absolute_ref];for(unsigned k=0;k<table->num_ents;k++)if(table->ents[k]&&table->sort_ents[k])map[table->ents[k]->absolute_ref]=table->sort_ents[k]->absolute_ref;}}
  auto walk=[&](Mat transform){auto foundOrder=drawOrder.find(b->handle.value);auto o=get_first_owned_entity(b);unsigned guard=0;
   if(foundOrder==drawOrder.end()){while(o&&guard++<=dwg->num_objects){entity(o,transform,blockColor,inherited);if(captureBudget.full())return;o=get_next_owned_entity(b,o);}return;}
   std::vector<Dwg_Object*> entities;while(o&&guard++<=dwg->num_objects){entities.push_back(o);o=get_next_owned_entity(b,o);}auto rank=[&](Dwg_Object* e){auto it=foundOrder->second.find(e->handle.value);return it==foundOrder->second.end()?e->handle.value:it->second;};std::stable_sort(entities.begin(),entities.end(),[&](auto a,auto b){return rank(a)<rank(b);});for(auto e:entities){entity(e,transform,blockColor,inherited);if(captureBudget.full())return;}
  };
  const auto key=std::make_tuple(b->index,blockColor|(snapExcluded?(leaderCrossing?0x4000000u:0x2000000u):0u),(uintptr_t)inherited);
  auto found=templates.find(key);
  if(found!=templates.end()&&std::abs(m.e)<1e-12&&std::abs(m.f)<1e-12){
   templateHits++;replay(found->second,m);for(auto& p:found->second->skipped)skipped[p.first]+=p.second;
  }else if(stack.size()>1&&!capture&&!uncachedTemplates.count(key)&&templateBudget-templateBytes>=sizeof(Snap)&&std::abs(m.e)<1e-12&&std::abs(m.f)<1e-12){
   auto leaf=leafBlocks.find(b->index);
   if(leaf==leafBlocks.end()){
    bool value=true;auto o=get_first_owned_entity(b);unsigned guard=0;
    while(o&&guard++<=dwg->num_objects){if(o->fixedtype==DWG_TYPE_OLE2FRAME||o->fixedtype==DWG_TYPE_MTEXT||o->fixedtype==DWG_TYPE_PROXY_ENTITY||o->fixedtype==DWG_TYPE_UNKNOWN_ENT||o->fixedtype==DWG_TYPE_WIPEOUT||o->fixedtype==DWG_TYPE_HATCH||o->fixedtype==DWG_TYPE_SOLID||o->fixedtype==DWG_TYPE_INSERT||o->fixedtype==DWG_TYPE_MINSERT||o->fixedtype==DWG_TYPE_MULTILEADER||o->fixedtype==DWG_TYPE_LEADER||(o->fixedtype>=DWG_TYPE_DIMENSION_ORDINATE&&o->fixedtype<=DWG_TYPE_DIMENSION_DIAMETER)){value=false;break;}o=get_next_owned_entity(b,o);}
    leaf=leafBlocks.emplace(b->index,value).first;
   }
   if(leaf->second){
    auto t=std::make_shared<BlockTemplate>();auto before=skipped;capture=t.get();
    captureBudget.reset(templateBudget-templateBytes);
    walk({});capture=nullptr;
    if(!captureBudget.full()){
     for(auto& p:skipped){int delta=p.second-before[p.first];if(delta)t->skipped[p.first]=delta;}
     templateBytes+=t->lines.size()*sizeof(CachedLine)+t->snaps.size()*sizeof(Snap)+t->fills.size()*sizeof(FilledTriangle);templates.emplace(key,t);replay(t,m);
    }else{
     captureBudget.reset(0);
     t.reset();
     skipped=std::move(before);
     uncachedTemplates.insert(key);
     walk(m);
    }
   }else walk(m);
  }else walk(m);
  stack.erase(b->index);
 }
 #include "scene/cad_entities.inc"
 #include "images/cad_ole_scene.inc"
 #include "text/cad_tch_scene.inc"
 void entity(Dwg_Object* o,Mat m,uint32_t blockColor,Dwg_Object_LAYER* inherited){
  if((++visited&4095)==0)cg_arena_cool();
  if(!o||o->supertype!=DWG_SUPERTYPE_ENTITY||!o->tio.entity)return;
  // Recursive block cycles are rejected separately; execution time is monitored by the service.
  struct SnapScope {bool& value;bool previous;~SnapScope(){value=previous;}} snapScope{snapExcluded,snapExcluded};
  if(o->fixedtype==DWG_TYPE_LEADER||o->fixedtype==DWG_TYPE_MULTILEADER||o->fixedtype==DWG_TYPE_TEXT||o->fixedtype==DWG_TYPE_MTEXT||o->fixedtype==DWG_TYPE_ATTRIB||o->fixedtype==DWG_TYPE_ATTDEF||o->fixedtype==DWG_TYPE_HATCH||(o->fixedtype>=DWG_TYPE_DIMENSION_ORDINATE&&o->fixedtype<=DWG_TYPE_DIMENSION_DIAMETER))snapExcluded=true;
  SnapScope crossingScope{leaderCrossing,leaderCrossing};
  if(o->fixedtype==DWG_TYPE_LEADER||o->fixedtype==DWG_TYPE_MULTILEADER||(o->fixedtype>=DWG_TYPE_DIMENSION_ORDINATE&&o->fixedtype<=DWG_TYPE_DIMENSION_DIAMETER))leaderCrossing=true;
  if(o->fixedtype==DWG_TYPE_TEXT||o->fixedtype==DWG_TYPE_MTEXT||o->fixedtype==DWG_TYPE_ATTRIB||o->fixedtype==DWG_TYPE_ATTDEF||o->fixedtype==DWG_TYPE_HATCH)leaderCrossing=false;
  auto e=o->tio.entity;
  if(e->invisible){skipped["hidden_entity"]++;return;}
  auto lo=dwg_ref_object(dwg,e->layer);
  auto layer=lo&&lo->fixedtype==DWG_TYPE_LAYER?lo->tio.object->tio.LAYER:nullptr;
  layer=placementLayer(layer,inherited,inherited&&zeroLayer(layer));
  // Off/frozen layers and invisible INSERT parents never produce geometry,
  // fills or snap points; layer 0 inherits the containing INSERT layer above.
  if(placementHidden(layer)){skipped["hidden_layer"]++;return;}
  ink=resolve(e->color,layer?resolve(layer->color,0x1ffffff,0x1ffffff):0x1ffffff,blockColor);
  // Preserve the DWG weight index through nested INSERTs (29 layer, 30 block).
  unsigned weight=e->linewt & 31u;
  if(weight==29)weight=layer ? (layer->linewt & 31u) : 31u;
  if(weight==30)weight=blockColor>>27;
  ink=(ink&0x1ffffffu)|((weight<=23 ? weight : 0u)<<27);
  tagCloud(o);
  switch(o->fixedtype){
   case DWG_TYPE_OLE2FRAME:ole(e->tio.OLE2FRAME,m);break;
   case DWG_TYPE_LEADER:leader(e->tio.LEADER,m,layer,blockColor);break;
   case DWG_TYPE_MULTILEADER:multiLeader(e->tio.MULTILEADER,m,layer,blockColor);break;
   case DWG_TYPE_MINSERT:multiInsert(o,m,layer,blockColor,inherited);break;
   case DWG_TYPE__3DFACE:{auto p=e->tio._3DFACE;face(m,{p->corner1,p->corner2,p->corner3,p->corner4});break;}
   case DWG_TYPE_TRACE:{auto p=e->tio.TRACE;if(!validExtrusion(p->extrusion)){skipped["TRACE_invalid_extrusion"]++;break;}auto t=projectedOcs(m,p->extrusion,p->elevation);triangle(t,p->corner1.x,p->corner1.y,p->corner2.x,p->corner2.y,p->corner3.x,p->corner3.y);triangle(t,p->corner2.x,p->corner2.y,p->corner4.x,p->corner4.y,p->corner3.x,p->corner3.y);break;}
   case DWG_TYPE_POLYLINE_MESH:case DWG_TYPE_POLYLINE_PFACE:mesh(o,m);break;
   case DWG_TYPE_SPLINE:{
    auto replayCurve=[&](const NestedSpline::Samples& mesh){
     for(size_t j=0;j<mesh.count;j++)curveRun(m,32,[&](int i){return mesh.spans[j][i];});
    };
    const bool nested=stack.size()>2 && !capture;
    if(nested)if(auto mesh=nestedSpline.find(o)){replayCurve(*mesh);break;}
    auto p=e->tio.SPLINE;int degree=p->degree;std::vector<double> knots;std::vector<SplinePoint> cp;
    if(p->ctrl_pts&&p->knots&&p->num_ctrl_pts>degree&&degree>0&&degree<=15&&p->num_knots==p->num_ctrl_pts+degree+1&&p->num_ctrl_pts<100000){
     knots.assign(p->knots,p->knots+p->num_knots);for(unsigned i=0;i<p->num_ctrl_pts;i++)cp.push_back({p->ctrl_pts[i].x,p->ctrl_pts[i].y,p->weighted?p->ctrl_pts[i].w:1});
    }else if(p->fit_pts){std::vector<SplinePoint> fit;for(unsigned i=0;i<p->num_fit_pts;i++)fit.push_back({p->fit_pts[i].x,p->fit_pts[i].y,1});SplinePoint start{p->beg_tan_vec.x,p->beg_tan_vec.y},end{p->end_tan_vec.x,p->end_tan_vec.y};if(!cadFit(fit,[&](auto a,auto b){line(m,a.x,a.y,b.x,b.y);},&start,&end))skipped["SPLINE_invalid_fit"]++;break;
    }else{skipped["SPLINE_invalid"]++;break;}
    if(!std::all_of(cp.begin(),cp.end(),[](auto p){return std::isfinite(p.x)&&std::isfinite(p.y)&&std::isfinite(p.w)&&p.w>0;})){skipped["SPLINE_invalid_control"]++;break;}
    if(!std::is_sorted(knots.begin(),knots.end())||!std::all_of(knots.begin(),knots.end(),[](double v){return std::isfinite(v);})){skipped["SPLINE_invalid_knots"]++;break;}
    auto sample=[&](size_t j,int i){
     double a=knots[j],b=knots[j+1];
     return splineAt(i?a+(b-a)*i/32:a,degree,knots,cp,int(j));
    };
    if(nested && nestedSpline.repeated(o->index)){
     const size_t budget=std::min<size_t>(4*1024*1024,templateBudget/32);
     if(auto mesh=nestedSpline.prepare(o,budget,degree,cp.size(),knots,sample)){
      replayCurve(*mesh);break;
     }
    }
    for(size_t j=degree;j<cp.size();j++)if(knots[j+1]>knots[j])
     curveRun(m,32,[&](int i){return sample(j,i);});
    break;
   }
   case DWG_TYPE_MLINE:mline(e->tio.MLINE,m,blockColor);break;
   case DWG_TYPE_ATTDEF:{auto p=e->tio.ATTDEF;if(!(p->flags&2)||(p->flags&1))break;singleText(p,"ATTDEF","default_value",m);break;}
   case DWG_TYPE_ATTRIB:{auto p=e->tio.ATTRIB;if(p->flags&1)break;singleText(p,"ATTRIB","text_value",m);break;}
   case DWG_TYPE_REGION:case DWG_TYPE__3DSOLID:case DWG_TYPE_BODY:{
    auto solid=e->tio._3DSOLID;

    solidWires(solid,m);break;
   }
   case DWG_TYPE_PROXY_ENTITY:{auto p=e->tio.PROXY_ENTITY;proxy(p->proxy_data,p->proxy_data_size,m,layer,blockColor,p);break;}
   case DWG_TYPE_WIPEOUT:wipeout(e->tio.WIPEOUT,m);break;
   case DWG_TYPE_HATCH:{
    const size_t before=segments;
    hatch(e->tio.HATCH,m);
    ++hatchCount;
    hatchLines+=segments-before;
    if(!e->tio.HATCH->is_solid_fill)patternLines+=segments-before;
    break;
   }
   case DWG_TYPE_SOLID:{auto p=e->tio.SOLID;if(!validExtrusion(p->extrusion)){skipped["SOLID_invalid_extrusion"]++;break;}m=projectedOcs(m,p->extrusion,p->elevation);triangle(m,p->corner1.x,p->corner1.y,p->corner2.x,p->corner2.y,p->corner3.x,p->corner3.y);triangle(m,p->corner2.x,p->corner2.y,p->corner4.x,p->corner4.y,p->corner3.x,p->corner3.y);line(m,p->corner1.x,p->corner1.y,p->corner2.x,p->corner2.y);line(m,p->corner3.x,p->corner3.y,p->corner4.x,p->corner4.y);break;}
   case DWG_TYPE_POINT:snap(m,e->tio.POINT->x,e->tio.POINT->y,7,e->tio.POINT->z);break;
   case DWG_TYPE_TEXT:{auto p=e->tio.TEXT;singleText(p,"TEXT","text_value",m);break;}
   case DWG_TYPE_MTEXT:{auto p=e->tio.MTEXT;if(!validExtrusion(p->extrusion)){skipped["MTEXT_invalid_extrusion"]++;break;}auto normal=normalized({p->extrusion.x,p->extrusion.y,p->extrusion.z});auto x=CadVector{p->x_axis_dir.x,p->x_axis_dir.y,p->x_axis_dir.z};if(hypot(hypot(x.x,x.y),x.z)<1e-12)x=cadAxes(normal).x;else x=normalized(x);auto frame=basis(x,cross(normal,x),normal,{p->ins_pt.x,p->ins_pt.y,p->ins_pt.z});int at=std::clamp((int)p->attachment,1,9)-1;text(p,"MTEXT","text",mul(m,frame),0,0,p->text_height,0,1,at%3,3-at/3,p->rect_width/p->text_height,0,nullptr,nullptr,(p->bg_fill_flag&16)!=0,(p->bg_fill_flag&2)?1:(p->bg_fill_flag&1)?2:0,resolve(p->bg_fill_color,ink,blockColor),std::max(0.0,(double(p->bg_fill_scale)-1)/2));break;}
   case DWG_TYPE_DIMENSION_ORDINATE:case DWG_TYPE_DIMENSION_LINEAR:case DWG_TYPE_DIMENSION_ALIGNED:case DWG_TYPE_DIMENSION_ANG3PT:case DWG_TYPE_DIMENSION_ANG2LN:case DWG_TYPE_DIMENSION_RADIUS:case DWG_TYPE_DIMENSION_DIAMETER:{
    auto p=(Dwg_DIMENSION_common*)e->tio.DIMENSION_LINEAR;
    auto b=dwg_ref_object(dwg,p->block);

    if(b)block(b,m,ink,layer);else skipped["dimension_without_display_block"]++;break;
   }
   case DWG_TYPE_ELLIPSE: {
    auto p = e->tio.ELLIPSE;
    snap(m,p->center.x,p->center.y,2);
    if (!validExtrusion(p->extrusion)) {
     skipped["ELLIPSE_invalid_extrusion"]++;
     break;
    }
    const double start = p->start_angle;
    double sweep = p->end_angle - start;
    if (sweep <= 0) sweep += 2*M_PI;
    const auto normal = normalized({p->extrusion.x,p->extrusion.y,p->extrusion.z});
    const auto minor = cross(normal,{p->sm_axis.x,p->sm_axis.y,p->sm_axis.z});
    const double ux = p->sm_axis.x, uy = p->sm_axis.y;
    const double vx = minor.x*p->axis_ratio, vy = minor.y*p->axis_ratio;
    // Malformed ellipse intervals can remain negative after one wrap.
    // Preserve the original single chord for those intervals.
    const geo::ArcSamples samples(start, sweep, 1, sweep < 0 ? 1 : 512);
    curveRun(m,samples.segments(),[&](int i) {
     const double t = samples.angle(i);
     return ArcDirections::Point{p->center.x+ux*cos(t)+vx*sin(t),
                                 p->center.y+uy*cos(t)+vy*sin(t)};
    });
    break;
   }
   case DWG_TYPE_LINE:{auto p=e->tio.LINE;straight3(m,p->start,p->end);break;}
   case DWG_TYPE_CIRCLE:{auto p=e->tio.CIRCLE;if(!validExtrusion(p->extrusion)){skipped["CIRCLE_invalid_extrusion"]++;break;}m=projectedOcs(m,p->extrusion,p->center.z);arc(m,p->center.x,p->center.y,p->radius,0,2*M_PI);break;}
   case DWG_TYPE_ARC:{auto p=e->tio.ARC;if(!validExtrusion(p->extrusion)){skipped["ARC_invalid_extrusion"]++;break;}m=projectedOcs(m,p->extrusion,p->center.z);double s=p->end_angle-p->start_angle;if(s<=0)s+=2*M_PI;arc(m,p->center.x,p->center.y,p->radius,p->start_angle,s);break;}
   case DWG_TYPE_LWPOLYLINE:{auto p=e->tio.LWPOLYLINE;auto normal=p->extrusion;if(!(p->flag&1))normal={0,0,1};if(!validExtrusion(normal)){skipped["LWPOLYLINE_invalid_extrusion"]++;break;}m=projectedOcs(m,normal,p->elevation);if(!p->points||p->num_points>4000000){skipped["invalid_polyline"]++;break;}polyCenter(m,p);for(unsigned i=0;i<p->num_points&&!captureBudget.full();i++){unsigned j=i+1;if(j==p->num_points){if(!(p->flag&512))break;j=0;}edge(m,p->points[i].x,p->points[i].y,p->points[j].x,p->points[j].y,p->bulges&&i<p->num_bulges?p->bulges[i]:0);}break;}
   case DWG_TYPE_POLYLINE_3D:{auto p=e->tio.POLYLINE_3D;auto v=get_first_owned_subentity(o);std::vector<BITCODE_3BD> vs;unsigned guard=0;while(v&&guard++<=dwg->num_objects){if(v->fixedtype==DWG_TYPE_VERTEX_3D)vs.push_back(v->tio.entity->tio.VERTEX_3D->point);v=get_next_owned_subentity(o,v);}for(size_t i=0;i<vs.size();i++){size_t j=i+1;if(j==vs.size()){if(!(p->flag&1))break;j=0;}straight3(m,vs[i],vs[j]);}break;}
   case DWG_TYPE_POLYLINE_2D:{auto p=e->tio.POLYLINE_2D;if(!validExtrusion(p->extrusion)){skipped["POLYLINE_2D_invalid_extrusion"]++;break;}m=projectedOcs(m,p->extrusion,p->elevation);auto v=get_first_owned_subentity(o);std::vector<Dwg_Entity_VERTEX_2D*> vs;unsigned guard=0;while(v&&guard++<=dwg->num_objects){if(v->fixedtype==DWG_TYPE_VERTEX_2D)vs.push_back(v->tio.entity->tio.VERTEX_2D);v=get_next_owned_subentity(o,v);}double gx,gy;if((p->flag&1)&&cadPolylineCenter(vs.size(),[&](size_t i){return vs[i]->point;},[&](size_t i){return vs[i]->bulge;},gx,gy))snap(m,gx,gy,6);for(size_t i=0;i<vs.size();i++){size_t j=i+1;if(j==vs.size()){if(!(p->flag&1))break;j=0;}edge(m,vs[i]->point.x,vs[i]->point.y,vs[j]->point.x,vs[j]->point.y,vs[i]->bulge);}break;}
   case DWG_TYPE_INSERT: {
    auto p = e->tio.INSERT;
    if (!validExtrusion(p->extrusion)) { skipped["INSERT_invalid_extrusion"]++; break; }
    const auto parent = m;
    auto b = dwg_ref_object(dwg,p->block_header);
    if (!b && p->block_header) b = dwg_ref_object_relative(dwg,p->block_header,o);
    if (!b || b->fixedtype != DWG_TYPE_BLOCK_HEADER) {
     // A hard pointer encoded as handle zero has no block definition.
     // Accept only an explicit null placement with no independent graphics.
     if (p->block_header && p->block_header->handleref.code == 5 &&
         !p->block_header->handleref.value && !p->block_header->absolute_ref &&
         !p->has_attribs && !p->attribs && !p->first_attrib && !p->last_attrib &&
         !e->preview_exists && !e->preview_size) {
      notices["null_block_reference"]++;
      break;
     }
     skipped["missing_block"]++;
     break;
    }

    const auto base=b->tio.object->tio.BLOCK_HEADER->base_pt;
    m=projectedOcs(m,p->extrusion,p->ins_pt.z-base.z*p->scale.z);
    const double c=cos(p->rotation),s=sin(p->rotation);
    Mat t{c*p->scale.x,s*p->scale.x,-s*p->scale.y,c*p->scale.y,p->ins_pt.x,p->ins_pt.y};
    t.i=p->scale.z;
    t.x-=t.a*base.x+t.c*base.y;
    t.y-=t.b*base.x+t.d*base.y;
    const auto placed = mul(m,t);
    const bool clipped=pushClip(o->handle.value,placed);
    const unsigned previousSlot=tableSlot;
    tableSlot=coordinateSlot(o,b->tio.object->tio.BLOCK_HEADER);
    // Only cut the back edge. Attributes belong to the insertion and
    // must still be visited in the parent coordinate system.
    if (stack.count(b->index)) {
     if (e->preview && e->preview_size && hasSavedGraphics(
             reinterpret_cast<unsigned char*>(e->preview),e->preview_size)) {
      proxy(reinterpret_cast<unsigned char*>(e->preview),e->preview_size,parent,layer,blockColor,e->tio.POINT);
     } else if (e->preview_exists || e->preview_size) {
      skipped["recursive_block_preview"]++;
     } else {
      notices["cyclic_insert_back_edge"]++;
     }
    } else {
     block(b,placed,ink,layer);
    }
    tableSlot=previousSlot;
    if(p->has_attribs){auto a=get_first_owned_subentity(o);unsigned guard=0;while(a&&guard++<=dwg->num_objects){entity(a,parent,blockColor,inherited);a=get_next_owned_subentity(o,a);}}if(clipped)activeClips.pop_back();break;}
   case DWG_TYPE_BLOCK:case DWG_TYPE_ENDBLK:case DWG_TYPE_SEQEND:break;
   case DWG_TYPE_VIEWPORT:
    if (e->entmode == 2 && !e->preview_exists && !e->preview_size && stack.size()==1) {
     notices["model_viewport_control"]++;
     break;
    }
    [[fallthrough]];
   default:
    if (o->fixedtype == DWG_TYPE_UNKNOWN_ENT && e->preview && e->preview_size == 8 &&
        std::memcmp(e->preview,"\x08\0\0\0\0\0\0\0",8)==0) {
     bool emptyView = false;
     for (unsigned i=0; i<dwg->num_classes; ++i) {
      const auto& cls=dwg->dwg_class[i];
      if (cls.number==o->type && cls.dxfname && !std::strcmp(cls.dxfname,"ACDBVIEWREPBLOCKREFERENCE")) {
       emptyView=true;
       break;
      }
     }
     if (emptyView) { notices["empty_drawing_view_reference"]++; break; }
    }
    if(tchDimension(o,m,layer,blockColor))break;if(e->preview&&e->preview_size&&(e->preview_is_proxy||hasSavedGraphics((unsigned char*)e->preview,e->preview_size)))proxy((unsigned char*)e->preview,e->preview_size,m,layer,blockColor,e->tio.POINT);else{std::string name=o->dxfname?o->dxfname:o->name?o->name:"unknown";if(o->fixedtype==DWG_TYPE_UNKNOWN_ENT){name+="_type_"+std::to_string(o->type);for(unsigned k=0;k<dwg->num_classes;k++)if(dwg->dwg_class[k].number==o->type&&dwg->dwg_class[k].dxfname){name+="_";name+=dwg->dwg_class[k].dxfname;break;}}for(auto& c:name)if(!std::isalnum((unsigned char)c)&&c!='_')c='_';skipped[name]++;}
  }
 }
};
std::string cadDecode(CadEngineHost& host,const char* in,const char* out,int64_t sceneBytes,int64_t readerBytes,bool parallel){
 Dwg_Data dwg={};std::string result;
 const std::string raw=std::string(out)+".raw",phase=std::string(out)+".phase",visible=std::string(out)+".visible",visibleFill=std::string(out)+".visiblefill";
 auto stage=[&](const char* name){std::ofstream p(phase);p<<name;__android_log_print(ANDROID_LOG_INFO,"OpenCadCloudStage","%s",name);};
 try{
  auto t=Clock::now();cg_reader_paging_path(out);cg_arena_ram_first(readerBytes>0);cg_arena_limit(readerBytes>0?readerBytes:std::max<int64_t>(0,sceneBytes)*2);if(!cg_arena_begin(out))throw std::runtime_error("Cannot create reader working storage");stage("decode");
  rusage readerStart{},readerEnd{};getrusage(RUSAGE_THREAD,&readerStart);
  cg_archive_input(in);
  int error=dwg_read_file(in,&dwg);auto decoded=Clock::now();__android_log_print(ANDROID_LOG_INFO,"OpenCadCloudLazy","eed=%zu unknown=%zu retainedBytes=%zu",cg_lazy_eed_count(),cg_lazy_unknown_count(),cg_lazy_source_bytes());getrusage(RUSAGE_THREAD,&readerEnd);
  auto cpuMicros=[](const rusage& r){return int64_t(r.ru_utime.tv_sec+r.ru_stime.tv_sec)*1000000+r.ru_utime.tv_usec+r.ru_stime.tv_usec;};
  const auto readerCpuMs=(cpuMicros(readerEnd)-cpuMicros(readerStart))/1000;
  if(error>=DWG_ERR_CRITICAL)throw std::runtime_error("DWG decode failed: "+std::to_string(error));
  stage("geometry");Scene scene{};scene.host=&host;scene.oleImageBudget=std::max<int64_t>(0,sceneBytes)/4;scene.fills.open(std::string(out)+".fillspool");scene.maxSegments=(INT32_MAX-8)/24;scene.templateBudget=host.templateCacheBytes(std::max<int64_t>(0,sceneBytes)/8);scene.dwg=&dwg;

  scene.reserveLargeSnapBuffer=sizeof(void*)==8&&sceneBytes>=1024LL*1024*1024;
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
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","nestedHatchHits=%zu",scene.hatchReuse.hits);
  __android_log_print(ANDROID_LOG_INFO,"OccNest","splineHits=%zu segments=%zu bytes=%zu",
    scene.nestedSpline.hits,scene.nestedSpline.reusedSegments,scene.nestedSpline.bytes());
  scene.nestedSpline.clear();
  scene.hatchReuse.clear();
  CadMaskIndex maskIndex(scene.masks);
  for(auto& instance:scene.instances){
   if(!maskIndex.intersects(instance.l,instance.b,instance.r,instance.t,instance.order))continue;
   scene.order=instance.order;
   for(const auto& l:instance.mesh->lines){scene.ink=l.color;scene.line(instance.m,l.x,l.y,l.u,l.v);}
   instance.sharedLines=false;
   instance.sharedFills=false;
  }
  scene.packedLines.flush();
  scene.spool.close();
  if(!scene.spool)throw std::runtime_error("Temporary geometry close failed");
  auto traversed=Clock::now();
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","spoolBytes=%llu fillBytes=%llu",(unsigned long long)scene.packedLines.bytes(),(unsigned long long)scene.fills.bytes());
  __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudStage","rawLines=%zu rawFills=%zu visited=%u bounds=%g,%g,%g,%g",scene.segments,scene.fills.size(),scene.visited,scene.minx,scene.miny,scene.maxx,scene.maxy);
  if(scene.segments==0&&scene.instances.empty()&&scene.fills.size()==0&&scene.oleImages.empty())throw std::runtime_error("No supported model-space geometry (prototype subset)");
  if(scene.segments==0&&!scene.instances.empty()){scene.minx=scene.instances[0].l;scene.miny=scene.instances[0].b;scene.maxx=scene.instances[0].r;scene.maxy=scene.instances[0].t;}
  for(auto& i:scene.instances){scene.minx=std::min(scene.minx,i.l);scene.miny=std::min(scene.miny,i.b);scene.maxx=std::max(scene.maxx,i.r);scene.maxy=std::max(scene.maxy,i.t);}
  for(auto& image:scene.oleImages)for(auto& poly:image.polygons)for(auto p:poly){scene.minx=std::min(scene.minx,p.x);scene.miny=std::min(scene.miny,p.y);scene.maxx=std::max(scene.maxx,p.x);scene.maxy=std::max(scene.maxy,p.y);}
  double cx=(scene.minx+scene.maxx)/2,cy=(scene.miny+scene.maxy)/2,scale=std::max({scene.maxx-scene.minx,scene.maxy-scene.miny,1e-9})/2;
  // Keep every entity, but avoid fitting isolated remote objects when the DWG
  // carries a valid top-down saved working view. This changes only the camera.
  bool savedView=false;double viewX=0,viewY=0,viewScale=0;
  for(unsigned j=0;j<dwg.num_objects;j++){auto& object=dwg.object[j];if(object.fixedtype!=DWG_TYPE_VPORT)continue;auto p=object.tio.object->tio.VPORT;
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
  double left=INFINITY,bottom=INFINITY,right=-INFINITY,top=-INFINITY;
  auto include=[&](double x,double y){left=std::min(left,x);bottom=std::min(bottom,y);right=std::max(right,x);top=std::max(top,y);};
  for(auto& i:scene.instances)if(i.sharedLines||i.sharedFills){include(i.l,i.b);include(i.r,i.t);}
  for(auto& image:scene.oleImages)for(auto& poly:image.polygons)for(auto& part:maskIndex.fill(poly,image.order))for(auto p:part)include(p.x,p.y);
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
    auto emit=[&](Edge2 e){visible.push(sections.normalize(e.x,e.y,e.u,e.v,row.ink));include(e.x,e.y);include(e.u,e.v);emitted++;};
    if(!maskIndex.intersects(std::min(q[0],q[2]),std::min(q[1],q[3]),std::max(q[0],q[2]),std::max(q[1],q[3]),row.order))emit({q[0],q[1],q[2],q[3]});
    else for(auto e:maskIndex.line({q[0],q[1],q[2],q[3]},row.order))emit(e);
   }
  }
#ifdef __ANDROID__
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","reclaimedBytes=%llu",(unsigned long long)reclaim.bytes());
#endif
  visible.finish();
  sections.finishLines();
  inputGeometry.reset();std::remove(raw.c_str());auto normalized=Clock::now();auto snapped=normalized;
  auto writeSnaps=[&](){
   scene.snaps.erase(std::remove_if(scene.snaps.begin(),scene.snaps.end(),[&](auto p){return maskIndex.hides({p.x,p.y},p.order);}),scene.snaps.end());
   std::sort(scene.snaps.begin(),scene.snaps.end(),[](const Snap& a,const Snap& b){return a.x!=b.x?a.x<b.x:(a.y!=b.y?a.y<b.y:a.kind<b.kind);});
   // A projected point shared by different heights has no unambiguous elevation.
   for(size_t i=0,j;i<scene.snaps.size();i=j){
    auto& a=scene.snaps[i];
    j=i+1;
    while(j<scene.snaps.size() && scene.snaps[j].x==a.x && scene.snaps[j].y==a.y){
     if(!(std::abs(a.z-scene.snaps[j].z)<1e-8))a.z=NAN;
     ++j;
    }
    if(!std::isfinite(a.z))for(size_t k=i+1;k<j;++k)scene.snaps[k].z=NAN;
   }
   scene.snaps.erase(std::unique(scene.snaps.begin(),scene.snaps.end(),[](const Snap& a,const Snap& b){return a.x==b.x&&a.y==b.y&&a.kind==b.kind;}),scene.snaps.end());
   struct SnapRecord { float x,y; int32_t kind; unsigned char z[8]; };
   static_assert(sizeof(SnapRecord)==20);
   std::ofstream sf(std::string(out)+".snap",std::ios::binary);
   sf.write("XYZ1",4);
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
   sf.close();
   if(!sf)throw std::runtime_error("Snap close failed");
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
  if(savedView && !compactLines && prepareThreads>=2){
   if(prepareThreads==3)snapsJob=std::async(std::launch::async,writeSnaps);
   blocksJob=std::async(std::launch::async,writeBlocks);
  }
  uint64_t fillCount=0,sharedFillCount=0,textFaces=0;
  auto fill=[&](const FilledTriangle& f){
   auto emit=[&](ClipPoint a,ClipPoint b,ClipPoint c){if(std::abs(clipCross(a,b,c))<1e-15)return;double p[]{a.x,a.y,b.x,b.y,c.x,c.y};textFaces+=f.text;sections.triangle(p,f.ink);include(a.x,a.y);include(b.x,b.y);include(c.x,c.y);fillCount++;};
   auto& p=f.p;
   if(!maskIndex.intersects(std::min({p[0],p[2],p[4]}),std::min({p[1],p[3],p[5]}),std::max({p[0],p[2],p[4]}),std::max({p[1],p[3],p[5]}),f.order))emit({p[0],p[1]},{p[2],p[3]},{p[4],p[5]});
   else for(auto& poly:maskIndex.fill({{p[0],p[1]},{p[2],p[3]},{p[4],p[5]}},f.order))for(size_t k=2;k<poly.size();k++)emit(poly[0],poly[k-1],poly[k]);
  };
  std::vector<size_t> fillInstances;for(size_t i=0;i<scene.instances.size();i++)if(!scene.instances[i].mesh->fills.empty())fillInstances.push_back(i);
  std::stable_sort(fillInstances.begin(),fillInstances.end(),[&](size_t a,size_t b){return scene.instances[a].fillOrder<scene.instances[b].fillOrder;});
  auto emitInstance=[&](size_t id){auto& i=scene.instances[id];
   if(i.sharedFills&&std::abs(i.m.a*i.m.d-i.m.b*i.m.c)>1e-15){for(const auto &face:i.mesh->fills)textFaces+=face.text;sections.instance(id);fillCount+=i.mesh->fills.size();sharedFillCount+=i.mesh->fills.size();}
   else{uint64_t order=i.fillOrder;for(auto f:i.mesh->fills){for(int k=0;k<3;k++){double x=f.p[k*2],y=f.p[k*2+1];f.p[k*2]=i.m.a*x+i.m.c*y+i.m.x;f.p[k*2+1]=i.m.b*x+i.m.d*y+i.m.y;}f.order=order++;fill(f);}}
  };
  size_t next=0;scene.fills.consume([&](const FilledTriangle& f){while(next<fillInstances.size()&&scene.instances[fillInstances[next]].fillOrder<f.order)emitInstance(fillInstances[next++]);fill(f);});while(next<fillInstances.size())emitInstance(fillInstances[next++]);
  auto filled=Clock::now();
  if(!savedView && std::isfinite(left)){cx=(left+right)/2;cy=(bottom+top)/2;scale=std::max({right-left,top-bottom,1e-9})/2;}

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
  result="{\"readerCpuMs\":"+std::to_string(readerCpuMs)+",\"readerMajorFaults\":"+std::to_string(readerEnd.ru_majflt-readerStart.ru_majflt)+",\"readerMinorFaults\":"+std::to_string(readerEnd.ru_minflt-readerStart.ru_minflt)+",\"readerInputBlocks\":"+std::to_string(readerEnd.ru_inblock-readerStart.ru_inblock)+",\"savedWorkingView\":"+std::string(savedView?"true":"false")+",\"sharedBlockInstances\":"+std::to_string(scene.instances.size())+",\"sharedBlockSegments\":"+std::to_string([&](){size_t n=0;for(auto& i:scene.instances)if(i.sharedLines)n+=i.mesh->lines.size();return n;}())+",\"sharedFillTriangles\":"+std::to_string(sharedFillCount)+",\"readerArenaBytes\":"+std::to_string(arenaBytes)+",\"pagedReaderBytes\":"+std::to_string(cg_paged_bytes())+",\"maskCount\":"+std::to_string(scene.masks.size())+",\"clippedInserts\":"+std::to_string(scene.clippedInserts)+",\"textCacheHits\":"+std::to_string(textTemplateHits)+",\"fillTriangles\":"+std::to_string(fn/3)+",\"textOutlines\":"+std::to_string(scene.textCount)+",\"fontFallback\":"+(scene.textCount?std::string("true"):std::string("false"))+",\"blockTemplates\":"+std::to_string(templateCount)+",\"blockCacheHits\":"+std::to_string(templateHits)+",\"decodeMs\":"+std::to_string(ms(t,decoded))+",\"geometryMs\":"+std::to_string(ms(decoded,end))+",\"segments\":"+std::to_string(n/4)+",\"readerFlags\":"+std::to_string(error)+",\"traversalMs\":"+std::to_string(ms(decoded,traversed))+",\"releaseMs\":"+std::to_string(ms(traversed,released))+",\"normalizeMs\":"+std::to_string(ms(released,normalized))+",\"snapMs\":"+std::to_string(ms(normalized,snapped))+",\"fillMs\":"+std::to_string(ms(snapped,filled))+",\"tilesMs\":"+std::to_string(ms(filled,end))+",\"skipped\":{";
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","workerLimit=%u textFaces=%llu otherFaces=%llu",workers,(unsigned long long)textFaces,(unsigned long long)(fillCount-textFaces));
  __android_log_print(ANDROID_LOG_INFO,"OccGeometry","pipeline=%d hatches=%zu hatchLines=%zu patternLines=%zu rawLines=%zu",int(pipeline),scene.hatchCount,scene.hatchLines,scene.patternLines,scene.segments);
  bool first=true;for(auto& p:scene.skipped){if(!first)result+=",";first=false;result+="\""+p.first+"\":"+std::to_string(p.second);}result+="},\"modelScale\":"+scaleText.str()+",\"insunits\":"+std::to_string(units)+"}";
  if(!scene.cloudSlots.empty()){
   result.pop_back();
   result+=",\"markupSlots\":{";
   bool comma=false;
   for(const auto& slot:scene.cloudSlots){
    char key[32];
    snprintf(key,sizeof(key),"%llX",(unsigned long long)slot.first);
    if(comma)result+=",";
    result+="\""+std::string(key)+"\":"+std::to_string(slot.second);
    comma=true;
   }
   result+="}}";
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
  bool nativeComplete=true;for(const auto& item:scene.skipped)if(item.second&&item.first!="hidden_entity"&&item.first!="hidden_layer")nativeComplete=false;
  std::ostringstream origin;origin<<",\"nativeComplete\":"<<(nativeComplete?"true":"false");origin<<std::setprecision(17)<<",\"modelOriginX\":"<<cx<<",\"modelOriginY\":"<<cy;result.pop_back();result+=origin.str();result+=",\"readerSpilledBytes\":"+std::to_string(spilledBytes)+",\"prepareThreads\":"+std::to_string(prepareThreads)+"}";
 }catch(const std::exception& e){result="{\"error\":\""+std::string(e.what())+"\"}";}
 cg_arena_end();std::remove(raw.c_str());std::remove(phase.c_str());std::remove(visible.c_str());std::remove(visibleFill.c_str());return result;
}
