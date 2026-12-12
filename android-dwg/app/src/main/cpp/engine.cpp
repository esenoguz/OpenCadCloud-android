#include <sys/resource.h>
#include <future>
#include <thread>
#include "engine_host.h"
#include "snap_geometry.h"
#include "platform_log.h"
#include "dwg_arena.h"
#include "paged_vector.h"
#include "reader_paging.h"
#include "source_archive.h"
extern "C" {
#include "lazy_records.h"
}
#include "render_tiles.h"
#include "direct_sections.h"
#include "polygon_fill.h"
#include "hatch_pattern.h"
#include "spline_geometry.h"
#include "cad_projection.h"
#include "cad_clip.h"
#include "cad_masks.h"
#include "cad_transform.h"
#include "text_placement.h"
#include "proxy_stream.h"
#include "cad_sab.h"
#include "cad_ole.h"
#include "cad_tch_layout.h"
#include "cad_emf.h"
#include "cad_bitmap.h"
#include "cad_fit.h"
#include "leader_geometry.h"
#include <chrono>
#include <vector>
#include <map>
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
using Clock=std::chrono::steady_clock;
struct RawLine {double p[4];uint32_t ink;uint64_t order=0;};
struct RenderVertex {float x,y;uint32_t rgba;};
static_assert(sizeof(RenderVertex)==12);
struct Snap {double x,y;int kind;uint64_t order=0;};
struct CachedLine {double x,y,u,v;uint32_t color;};
struct FilledTriangle {double p[6];uint32_t ink;bool text=false;uint64_t order=0;};
struct BlockTemplate {std::vector<CachedLine> lines;std::vector<Snap> snaps;std::vector<FilledTriangle> fills;std::map<std::string,int> skipped;};
struct TextTemplate {std::vector<float> outline;std::vector<FilledTriangle> fills;};
struct CacheFull {};
#include "block_instances.inc"
struct Scene {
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
 PagedVector<FilledTriangle> fills;
 bool snapExcluded=false;bool leaderCrossing=false;
 bool textFill=false,textFillEnabled=true;
 CadEngineHost* host=nullptr;unsigned textCount=0;std::set<uint64_t> registeredTextStyles;
 std::map<std::tuple<std::string,std::string,double,double>,TextTemplate> textTemplates;
 std::map<std::tuple<std::string,std::string,double,double,uint32_t>,std::shared_ptr<BlockTemplate>> textMeshes;
 size_t textMeshBytes=0;
 size_t textTemplateBytes=0;unsigned textTemplateHits=0;
 std::map<std::tuple<unsigned,uint32_t,uintptr_t>,std::shared_ptr<BlockTemplate>> templates;
 std::map<unsigned,bool> leafBlocks;
 std::set<std::tuple<unsigned,uint32_t,uintptr_t>> uncachedTemplates;
 BlockTemplate* capture=nullptr;size_t templateBudget=0,templateBytes=0;unsigned templateHits=0;
 void checkTemplate(){if(capture&&(capture->lines.size()*sizeof(CachedLine)+capture->snaps.size()*sizeof(Snap)+capture->fills.size()*sizeof(FilledTriangle)>templateBudget-templateBytes))throw CacheFull{};}

 std::vector<BlockInstance> instances;
 std::vector<Snap> snaps;size_t endpointSnaps=0,featureSnaps=0;
 void snap(Mat m,double x,double y,int kind){if(snapExcluded||kind==3)return;double u=m.a*x+m.c*y+m.x,v=m.b*x+m.d*y+m.y;if(!std::isfinite(u)||!std::isfinite(v))return;if(capture){capture->snaps.push_back({u,v,kind,order});checkTemplate();}else {auto& used=kind==0?endpointSnaps:featureSnaps;if(used<1000000&&std::all_of(activeClips.begin(),activeClips.end(),[&](const auto& clip){return clip.contains({u,v});})){snaps.push_back({u,v,kind,order});++used;}}}
 void straight(Mat m,double x,double y,double u,double v){line(m,x,y,u,v);snap(m,x,y,0);snap(m,u,v,0);snap(m,(x+u)/2,(y+v)/2,1);}
 Dwg_Data* dwg; std::ofstream spool;size_t segments=0,maxSegments=0;double minx=0,miny=0,maxx=0,maxy=0; uint32_t ink=0x1ffffff; std::map<std::string,int> skipped; std::set<unsigned> stack; unsigned visited=0;
 void line(Mat m,double x,double y,double u,double v){
  double q[]={m.a*x+m.c*y+m.x,m.b*x+m.d*y+m.y,m.a*u+m.c*v+m.x,m.b*u+m.d*v+m.y};
  for(double n:q)if(!std::isfinite(n)||std::abs(n)>1e15){skipped["invalid_coordinates"]++;return;}
  if(capture){capture->lines.push_back({q[0],q[1],q[2],q[3],ink|(snapExcluded?(leaderCrossing?0x4000000u:0x2000000u):0u)});checkTemplate();return;}
  auto emit=[&](Edge2 part){
  if(segments==0){minx=maxx=part.x;miny=maxy=part.y;}
  minx=std::min({minx,part.x,part.u});miny=std::min({miny,part.y,part.v});maxx=std::max({maxx,part.x,part.u});maxy=std::max({maxy,part.y,part.v});
  RawLine row{{part.x,part.y,part.u,part.v},ink|(snapExcluded?(leaderCrossing?0x4000000u:0x2000000u):0u),++order};spool.write((char*)&row,sizeof(row));if(!spool)throw std::runtime_error("Temporary geometry write failed; check free storage");segments++;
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
 void arc(Mat m,double x,double y,double r,double a,double sweep,int minimum=1){
  if(!std::isfinite(r)||!std::isfinite(a)||!std::isfinite(sweep)||r<=0){skipped["invalid_arc"]++;return;}
  snap(m,x,y,2);
  bool circle=std::abs(std::abs(sweep)-2*M_PI)<1e-8;
  if(!circle){snap(m,x+r*cos(a),y+r*sin(a),0);snap(m,x+r*cos(a+sweep),y+r*sin(a+sweep),0);snap(m,x+r*cos(a+sweep/2),y+r*sin(a+sweep/2),1);}
  if(circle)for(int i=0;i<4;i++)snap(m,x+r*cos(i*M_PI/2),y+r*sin(i*M_PI/2),3);
  int n=std::clamp((int)std::floor(std::abs(sweep)/(M_PI/90)),minimum,512);
  for(int i=0;i<n;i++){double t=a+sweep*i/n,z=a+sweep*(i+1)/n;line(m,x+r*cos(t),y+r*sin(t),x+r*cos(z),y+r*sin(z));}
 }
 void edge(Mat m,double x,double y,double u,double v,double bulge){
  double chord=hypot(u-x,v-y);
  if(!std::isfinite(bulge)){skipped["invalid_bulge"]++;return;}
  if(std::abs(4*atan(bulge))<M_PI/90||chord<1e-12){straight(m,x,y,u,v);return;}
  double k=(1-bulge*bulge)/(4*bulge),cx=(x+u)/2-(v-y)*k,cy=(y+v)/2+(u-x)*k;
  arc(m,cx,cy,hypot(x-cx,y-cy),atan2(y-cy,x-cx),4*atan(bulge),16);
 }
 void polyCenter(Mat m,Dwg_Entity_LWPOLYLINE* p){
  double x,y;
  if((p->flag&512)&&cadPolylineCenter(p->num_points,[&](size_t i){return p->points[i];},[&](size_t i){return p->bulges&&i<p->num_bulges?p->bulges[i]:0;},x,y))snap(m,x,y,6);
 }
 void triangle(Mat m,double x,double y,double u,double v,double a,double b){
  
  if(std::abs((u-x)*(b-y)-(a-x)*(v-y))<1e-15)return;
  FilledTriangle source{{m.a*x+m.c*y+m.x,m.b*x+m.d*y+m.y,m.a*u+m.c*v+m.x,m.b*u+m.d*v+m.y,m.a*a+m.c*b+m.x,m.b*a+m.d*b+m.y},ink,textFill};
  for(double n:source.p)if(!std::isfinite(n)||std::abs(n)>1e15){skipped["invalid_fill"]++;return;}
  if(capture){capture->fills.push_back(source);checkTemplate();return;}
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
  if(!validExtrusion(p->extrusion)||!p->paths||p->num_paths>10000||p->style>2){skipped["HATCH_special"]++;return;}m=projectedOcs(m,p->extrusion,p->elevation);
  std::vector<Edge2> edges;
  // A valid hatch may combine many individually bounded loops/curve samples.
  // Keep all boundary edges; the isolated decoder's adaptive memory watchdog
  // controls total working memory instead of an arbitrary aggregate edge cap.
  auto add=[&](double x,double y,double u,double v){edges.push_back({x,y,u,v});};
  auto curve=[&](double x,double y,double ux,double uy,double vx,double vy,double a,double sweep){if(!std::isfinite(a)||!std::isfinite(sweep)||std::abs(sweep)>2*M_PI+1e-6)throw std::runtime_error("Invalid hatch arc");int n=std::clamp((int)floor(std::abs(sweep)/(M_PI/90)),1,512);for(int i=0;i<n;i++){double t=a+sweep*i/n,z=a+sweep*(i+1)/n;add(x+ux*cos(t)+vx*sin(t),y+uy*cos(t)+vy*sin(t),x+ux*cos(z)+vx*sin(z),y+uy*cos(z)+vy*sin(z));}};
  // Match the web viewer: gradients use the entity solid color; island styles
  // select external/outermost loops before polygon triangulation.
  std::vector<unsigned> paths;for(unsigned i=0;i<p->num_paths;i++)paths.push_back(i);
  std::stable_sort(paths.begin(),paths.end(),[&](unsigned a,unsigned b){auto rank=[&](unsigned i){return (p->paths[i].flag&1)?0:(p->paths[i].flag&16)?1:2;};return rank(a)<rank(b);});
  if(p->style==2&&paths.size()>1)paths.resize(1);
  if(p->style==1){std::vector<unsigned> outer;for(auto i:paths)if(p->paths[i].flag&17)outer.push_back(i);if(!outer.empty())paths=std::move(outer);}
  for(unsigned i:paths){auto& path=p->paths[i];if(path.num_segs_or_paths>100000){skipped["HATCH_invalid"]++;return;}
   if(path.flag&2){if(!path.polyline_paths)continue;for(unsigned j=0;j<path.num_segs_or_paths;j++){auto& a=path.polyline_paths[j];auto& b=path.polyline_paths[(j+1)%path.num_segs_or_paths];double bulge=a.bulge,x=a.point.x,y=a.point.y,u=b.point.x,v=b.point.y;
    if(std::abs(bulge)<1e-10)add(x,y,u,v);else{double k=(1-bulge*bulge)/(4*bulge),cx=(x+u)/2-(v-y)*k,cy=(y+v)/2+(u-x)*k,r=hypot(x-cx,y-cy);curve(cx,cy,r,0,0,r,atan2(y-cy,x-cx),4*atan(bulge));}
   }}else{if(!path.segs)continue;for(unsigned j=0;j<path.num_segs_or_paths;j++){auto& e=path.segs[j];if(e.curve_type==1)add(e.first_endpoint.x,e.first_endpoint.y,e.second_endpoint.x,e.second_endpoint.y);else if(e.curve_type==2||e.curve_type==3){double sweep=e.end_angle-e.start_angle;if(e.is_ccw&&sweep<=0)sweep+=2*M_PI;if(!e.is_ccw&&sweep>=0)sweep-=2*M_PI;double ux=e.curve_type==2?e.radius:e.endpoint.x,uy=e.curve_type==2?0:e.endpoint.y,ratio=e.curve_type==2?1:e.minor_major_ratio;curve(e.center.x,e.center.y,ux,uy,-uy*ratio,ux*ratio,e.start_angle,sweep);}else if(e.curve_type==4){
 std::vector<SplinePoint> cp;std::vector<double> knots;int degree=e.degree;
 if(e.control_points&&e.knots&&e.num_control_points<=100000&&e.num_knots==e.num_control_points+degree+1){for(unsigned k=0;k<e.num_control_points;k++)cp.push_back({e.control_points[k].point.x,e.control_points[k].point.y,e.is_rational?e.control_points[k].weight:1});knots.assign(e.knots,e.knots+e.num_knots);}
 else if(e.fitpts&&e.num_fitpts<=128){std::vector<SplinePoint> fit;for(unsigned k=0;k<e.num_fitpts;k++)fit.push_back({e.fitpts[k].x,e.fitpts[k].y,1});interpolateSpline(fit,degree,knots,cp);}
 if(degree<1||degree>15||cp.size()<=size_t(degree)||knots.size()!=cp.size()+degree+1||!std::is_sorted(knots.begin(),knots.end())||!std::all_of(knots.begin(),knots.end(),[](double v){return std::isfinite(v);})||!std::all_of(cp.begin(),cp.end(),[](auto v){return std::isfinite(v.x)&&std::isfinite(v.y)&&std::isfinite(v.w)&&v.w>0;})){skipped["HATCH_invalid_spline"]++;return;}
 for(size_t k=degree;k<cp.size();k++){double a=knots[k],b=knots[k+1];if(b<=a)continue;auto prev=splineAt(a,degree,knots,cp);for(int n=1;n<=32;n++){auto next=splineAt(a+(b-a)*n/32,degree,knots,cp);add(prev.x,prev.y,next.x,next.y);prev=next;}}
 }else{skipped["HATCH_unknown_boundary"]++;return;}}}
  }
  if(edges.empty())return;
  if(p->is_solid_fill){fillPolygon(edges,[&](double x,double y,double u,double v,double a,double b){triangle(m,x,y,u,v,a,b);});for(auto e:edges)line(m,e.x,e.y,e.u,e.v);return;}
  if(!p->deflines||p->num_deflines>128){skipped["HATCH_pattern"]++;return;}
  for(unsigned i=0;i<p->num_deflines;i++)cadHatchPattern(edges,p->deflines[i],
   [&](double x,double y,double u,double v){line(m,x,y,u,v);},
   [&](const char* reason){skipped[reason]++;});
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
  std::vector<Edge2> outline;outline.reserve((length-4)/6);
  int runColor=0;
  auto colorInk=[&](int color){return color==0?inheritedInk:color<0?uint32_t(-int64_t(color)-1):color==7?0x1ffffff:dwg_rgb_palette_index(color);};
  auto flush=[&](){if(!cached&&textFillEnabled&&!outline.empty())fillText(outline,[&](double a,double b,double c,double d,double e,double f){
   prepared.fills.push_back({{a,b,c,d,e,f},uint32_t(runColor),true});
  });outline.clear();};
  for(size_t i=4;i+5<length;i+=6){
   int color=(int)p[i+4];if(color!=runColor){flush();runColor=color;}
   ink=colorInk(color);if(capture||!activeClips.empty())line(t,p[i],p[i+1],p[i+2],p[i+3]);
   if(!cached){if(p[i+5]!=0)outline.push_back({p[i],p[i+1],p[i+2],p[i+3]});else flush();}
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
  const size_t bytes=prepared.outline.size()*sizeof(float)+prepared.fills.size()*sizeof(FilledTriangle)+std::get<0>(key).size()+std::get<1>(key).size()+256;
  const size_t budget=std::min<size_t>(16*1024*1024,templateBudget/4);
  if(!cached&&textFillEnabled&&bytes<=budget-textTemplateBytes){textTemplateBytes+=bytes;textTemplates.emplace(key,std::move(prepared));}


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
 uint32_t resolve(const Dwg_Color& c,uint32_t layer,uint32_t blockColor,bool followBook=true){
  if(followBook&&(c.flag&0x40)&&c.handle){auto o=dwg_ref_object(dwg,c.handle);if(o&&o->fixedtype==DWG_TYPE_DBCOLOR)return resolve(o->tio.object->tio.DBCOLOR->color,layer,blockColor,false);}
  if(c.flag&0x80)return c.rgb&0xffffff; // ENC explicit RGB, including black.
  if(c.method==DWG_COLOR_METHOD_ACI)return c.rgb&0xffffff; // Library CMC wire method 0xc2.
  if(c.method==DWG_COLOR_METHOD_BYLAYER)return layer;
  if(c.method==DWG_COLOR_METHOD_BYBLOCK)return blockColor;
  // Wire method 0xc3 stores an ACI index, despite LibreDWG's enum name.
  // bit_read_CMC recalculates c.index from RGB, so use the original low byte.
  if(c.method==DWG_COLOR_METHOD_TRUECOLOR){auto index=c.rgb&0xffff;return index==256?layer:index==0?blockColor:index==7?0x1ffffff:dwg_rgb_palette_index(index);}
  if(c.method==DWG_COLOR_METHOD_FGCOLOR)return 0x1ffffff;
  if(c.index==256)return layer;
  if(c.index==0)return blockColor;
  if(c.index==7)return 0x1ffffff; // ACI 7 follows the background; explicit white does not.
  return dwg_rgb_palette_index(std::abs((int)c.index));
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
    for(auto p:t.snaps)snap(m,p.x,p.y,p.kind);return;
   }
  }
  for(auto l:t.lines){ink=l.color;line(m,l.x,l.y,l.u,l.v);}
  for(auto p:t.snaps)snap(m,p.x,p.y,p.kind);
  for(auto f:t.fills){ink=f.ink;bool previous=textFill;textFill=f.text;triangle(m,f.p[0],f.p[1],f.p[2],f.p[3],f.p[4],f.p[5]);textFill=previous;}
 }
 void block(Dwg_Object* b,Mat m,uint32_t blockColor=0x1ffffff,Dwg_Object_LAYER* inherited=nullptr){
  if(!b||b->fixedtype!=DWG_TYPE_BLOCK_HEADER){skipped["missing_block"]++;return;}
  if(stack.size()>=32||!stack.insert(b->index).second){skipped["recursive_block"]++;return;}
  if(!orderLoaded){orderLoaded=true;for(unsigned n=0;n<dwg->num_objects;n++){auto& o=dwg->object[n];if(o.fixedtype!=DWG_TYPE_SORTENTSTABLE)continue;auto table=o.tio.object->tio.SORTENTSTABLE;if(!table->block_owner||!table->ents||!table->sort_ents||table->num_ents>dwg->num_objects)continue;auto& map=drawOrder[table->block_owner->absolute_ref];for(unsigned k=0;k<table->num_ents;k++)if(table->ents[k]&&table->sort_ents[k])map[table->ents[k]->absolute_ref]=table->sort_ents[k]->absolute_ref;}}
  auto walk=[&](Mat transform){auto foundOrder=drawOrder.find(b->handle.value);auto o=get_first_owned_entity(b);unsigned guard=0;
   if(foundOrder==drawOrder.end()){while(o&&guard++<=dwg->num_objects){entity(o,transform,blockColor,inherited);o=get_next_owned_entity(b,o);}return;}
   std::vector<Dwg_Object*> entities;while(o&&guard++<=dwg->num_objects){entities.push_back(o);o=get_next_owned_entity(b,o);}auto rank=[&](Dwg_Object* e){auto it=foundOrder->second.find(e->handle.value);return it==foundOrder->second.end()?e->handle.value:it->second;};std::stable_sort(entities.begin(),entities.end(),[&](auto a,auto b){return rank(a)<rank(b);});for(auto e:entities)entity(e,transform,blockColor,inherited);
  };
  const auto key=std::make_tuple(b->index,blockColor|(snapExcluded?(leaderCrossing?0x4000000u:0x2000000u):0u),(uintptr_t)inherited);
  auto found=templates.find(key);
  if(found!=templates.end()&&std::abs(m.e)<1e-12&&std::abs(m.f)<1e-12){
   templateHits++;replay(found->second,m);for(auto& p:found->second->skipped)skipped[p.first]+=p.second;
  }else if(stack.size()>1&&!capture&&!uncachedTemplates.count(key)&&templateBytes<templateBudget&&std::abs(m.e)<1e-12&&std::abs(m.f)<1e-12){
   auto leaf=leafBlocks.find(b->index);
   if(leaf==leafBlocks.end()){
    bool value=true;auto o=get_first_owned_entity(b);unsigned guard=0;
    while(o&&guard++<=dwg->num_objects){if(o->fixedtype==DWG_TYPE_OLE2FRAME||o->fixedtype==DWG_TYPE_MTEXT||o->fixedtype==DWG_TYPE_PROXY_ENTITY||o->fixedtype==DWG_TYPE_UNKNOWN_ENT||o->fixedtype==DWG_TYPE_WIPEOUT||o->fixedtype==DWG_TYPE_HATCH||o->fixedtype==DWG_TYPE_SOLID||o->fixedtype==DWG_TYPE_INSERT||o->fixedtype==DWG_TYPE_MINSERT||o->fixedtype==DWG_TYPE_MULTILEADER||o->fixedtype==DWG_TYPE_LEADER||(o->fixedtype>=DWG_TYPE_DIMENSION_ORDINATE&&o->fixedtype<=DWG_TYPE_DIMENSION_DIAMETER)){value=false;break;}o=get_next_owned_entity(b,o);}
    leaf=leafBlocks.emplace(b->index,value).first;
   }
   if(leaf->second){
    auto t=std::make_shared<BlockTemplate>();auto before=skipped;capture=t.get();
    try{walk({});capture=nullptr;for(auto& p:skipped){int delta=p.second-before[p.first];if(delta)t->skipped[p.first]=delta;}
     templateBytes+=t->lines.size()*sizeof(CachedLine)+t->snaps.size()*sizeof(Snap)+t->fills.size()*sizeof(FilledTriangle);templates.emplace(key,t);replay(t,m);
    }catch(const CacheFull&){capture=nullptr;skipped=before;uncachedTemplates.insert(key);walk(m);}
   }else walk(m);
  }else walk(m);
  stack.erase(b->index);
 }
 #include "cad_entities.inc"
 #include "cad_ole_scene.inc"
 #include "cad_tch_scene.inc"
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
  if(inherited&&zeroLayer(layer))layer=inherited;
  // Off/frozen layers and invisible INSERT parents never produce geometry,
  // fills or snap points; layer 0 inherits the containing INSERT layer above.
  if(layer&&(layer->off||layer->frozen||layer->color.index<0)){skipped["hidden_layer"]++;return;}
  ink=resolve(e->color,layer?resolve(layer->color,0x1ffffff,0x1ffffff):0x1ffffff,blockColor);
  switch(o->fixedtype){
   case DWG_TYPE_OLE2FRAME:ole(e->tio.OLE2FRAME,m);break;
   case DWG_TYPE_LEADER:leader(e->tio.LEADER,m,layer,blockColor);break;
   case DWG_TYPE_MULTILEADER:multiLeader(e->tio.MULTILEADER,m,layer,blockColor);break;
   case DWG_TYPE_MINSERT:multiInsert(o,m,layer,blockColor,inherited);break;
   case DWG_TYPE__3DFACE:{auto p=e->tio._3DFACE;face(m,{p->corner1,p->corner2,p->corner3,p->corner4});break;}
   case DWG_TYPE_TRACE:{auto p=e->tio.TRACE;if(!validExtrusion(p->extrusion)){skipped["TRACE_invalid_extrusion"]++;break;}auto t=projectedOcs(m,p->extrusion,p->elevation);triangle(t,p->corner1.x,p->corner1.y,p->corner2.x,p->corner2.y,p->corner3.x,p->corner3.y);triangle(t,p->corner2.x,p->corner2.y,p->corner4.x,p->corner4.y,p->corner3.x,p->corner3.y);break;}
   case DWG_TYPE_POLYLINE_MESH:case DWG_TYPE_POLYLINE_PFACE:mesh(o,m);break;
   case DWG_TYPE_SPLINE:{auto p=e->tio.SPLINE;int degree=p->degree;std::vector<double> knots;std::vector<SplinePoint> cp;
    if(p->ctrl_pts&&p->knots&&p->num_ctrl_pts>degree&&degree>0&&degree<=15&&p->num_knots==p->num_ctrl_pts+degree+1&&p->num_ctrl_pts<100000){
     knots.assign(p->knots,p->knots+p->num_knots);for(unsigned i=0;i<p->num_ctrl_pts;i++)cp.push_back({p->ctrl_pts[i].x,p->ctrl_pts[i].y,p->weighted?p->ctrl_pts[i].w:1});
    }else if(p->fit_pts){std::vector<SplinePoint> fit;for(unsigned i=0;i<p->num_fit_pts;i++)fit.push_back({p->fit_pts[i].x,p->fit_pts[i].y,1});SplinePoint start{p->beg_tan_vec.x,p->beg_tan_vec.y},end{p->end_tan_vec.x,p->end_tan_vec.y};if(!cadFit(fit,[&](auto a,auto b){line(m,a.x,a.y,b.x,b.y);},&start,&end))skipped["SPLINE_invalid_fit"]++;break;
    }else{skipped["SPLINE_invalid"]++;break;}
    if(!std::all_of(cp.begin(),cp.end(),[](auto p){return std::isfinite(p.x)&&std::isfinite(p.y)&&std::isfinite(p.w)&&p.w>0;})){skipped["SPLINE_invalid_control"]++;break;}
    if(!std::is_sorted(knots.begin(),knots.end())||!std::all_of(knots.begin(),knots.end(),[](double v){return std::isfinite(v);})){skipped["SPLINE_invalid_knots"]++;break;}
    for(size_t j=degree;j<cp.size();j++){double a=knots[j],b=knots[j+1];if(b<=a)continue;auto prev=splineAt(a,degree,knots,cp);for(int i=1;i<=32;i++){auto next=splineAt(a+(b-a)*i/32,degree,knots,cp);line(m,prev.x,prev.y,next.x,next.y);prev=next;}}break;
   }
   case DWG_TYPE_MLINE:mline(e->tio.MLINE,m,blockColor);break;
   case DWG_TYPE_ATTDEF:{auto p=e->tio.ATTDEF;if(!(p->flags&2)||(p->flags&1))break;singleText(p,"ATTDEF","default_value",m);break;}
   case DWG_TYPE_ATTRIB:{auto p=e->tio.ATTRIB;if(p->flags&1)break;singleText(p,"ATTRIB","text_value",m);break;}
   case DWG_TYPE_REGION:case DWG_TYPE__3DSOLID:case DWG_TYPE_BODY:solidWires(e->tio._3DSOLID,m);break;
   case DWG_TYPE_PROXY_ENTITY:{auto p=e->tio.PROXY_ENTITY;proxy(p->proxy_data,p->proxy_data_size,m,layer,blockColor,p);break;}
   case DWG_TYPE_WIPEOUT:wipeout(e->tio.WIPEOUT,m);break;
   case DWG_TYPE_HATCH:hatch(e->tio.HATCH,m);break;
   case DWG_TYPE_SOLID:{auto p=e->tio.SOLID;if(!validExtrusion(p->extrusion)){skipped["SOLID_invalid_extrusion"]++;break;}m=projectedOcs(m,p->extrusion,p->elevation);triangle(m,p->corner1.x,p->corner1.y,p->corner2.x,p->corner2.y,p->corner3.x,p->corner3.y);triangle(m,p->corner2.x,p->corner2.y,p->corner4.x,p->corner4.y,p->corner3.x,p->corner3.y);line(m,p->corner1.x,p->corner1.y,p->corner2.x,p->corner2.y);line(m,p->corner3.x,p->corner3.y,p->corner4.x,p->corner4.y);break;}
   case DWG_TYPE_POINT:snap(m,e->tio.POINT->x,e->tio.POINT->y,7);break;
   case DWG_TYPE_TEXT:{auto p=e->tio.TEXT;singleText(p,"TEXT","text_value",m);break;}
   case DWG_TYPE_MTEXT:{auto p=e->tio.MTEXT;if(!validExtrusion(p->extrusion)){skipped["MTEXT_invalid_extrusion"]++;break;}auto normal=normalized({p->extrusion.x,p->extrusion.y,p->extrusion.z});auto x=CadVector{p->x_axis_dir.x,p->x_axis_dir.y,p->x_axis_dir.z};if(hypot(hypot(x.x,x.y),x.z)<1e-12)x=cadAxes(normal).x;else x=normalized(x);auto frame=basis(x,cross(normal,x),normal,{p->ins_pt.x,p->ins_pt.y,p->ins_pt.z});int at=std::clamp((int)p->attachment,1,9)-1;text(p,"MTEXT","text",mul(m,frame),0,0,p->text_height,0,1,at%3,3-at/3,p->rect_width/p->text_height,0,nullptr,nullptr,(p->bg_fill_flag&16)!=0,(p->bg_fill_flag&2)?1:(p->bg_fill_flag&1)?2:0,resolve(p->bg_fill_color,ink,blockColor),std::max(0.0,(double(p->bg_fill_scale)-1)/2));break;}
   case DWG_TYPE_DIMENSION_ORDINATE:case DWG_TYPE_DIMENSION_LINEAR:case DWG_TYPE_DIMENSION_ALIGNED:case DWG_TYPE_DIMENSION_ANG3PT:case DWG_TYPE_DIMENSION_ANG2LN:case DWG_TYPE_DIMENSION_RADIUS:case DWG_TYPE_DIMENSION_DIAMETER:{
    auto p=(Dwg_DIMENSION_common*)e->tio.DIMENSION_LINEAR;
    auto b=dwg_ref_object(dwg,p->block);
    if(b)block(b,m,ink,layer);else skipped["dimension_without_display_block"]++;break;
   }
   case DWG_TYPE_ELLIPSE:{auto p=e->tio.ELLIPSE;snap(m,p->center.x,p->center.y,2);if(!validExtrusion(p->extrusion)){skipped["ELLIPSE_invalid_extrusion"]++;break;}double a=p->start_angle,sweep=p->end_angle-a;if(sweep<=0)sweep+=2*M_PI;auto normal=normalized({p->extrusion.x,p->extrusion.y,p->extrusion.z});auto minor=cross(normal,{p->sm_axis.x,p->sm_axis.y,p->sm_axis.z});double ux=p->sm_axis.x,uy=p->sm_axis.y,vx=minor.x*p->axis_ratio,vy=minor.y*p->axis_ratio;int n=std::clamp((int)floor(sweep/(M_PI/90)),1,512);for(int i=0;i<n;i++){double t=a+sweep*i/n,z=a+sweep*(i+1)/n;line(m,p->center.x+ux*cos(t)+vx*sin(t),p->center.y+uy*cos(t)+vy*sin(t),p->center.x+ux*cos(z)+vx*sin(z),p->center.y+uy*cos(z)+vy*sin(z));}break;}
   case DWG_TYPE_LINE:{auto p=e->tio.LINE;straight3(m,p->start,p->end);break;}
   case DWG_TYPE_CIRCLE:{auto p=e->tio.CIRCLE;if(!validExtrusion(p->extrusion)){skipped["CIRCLE_invalid_extrusion"]++;break;}m=projectedOcs(m,p->extrusion,p->center.z);arc(m,p->center.x,p->center.y,p->radius,0,2*M_PI);break;}
   case DWG_TYPE_ARC:{auto p=e->tio.ARC;if(!validExtrusion(p->extrusion)){skipped["ARC_invalid_extrusion"]++;break;}m=projectedOcs(m,p->extrusion,p->center.z);double s=p->end_angle-p->start_angle;if(s<=0)s+=2*M_PI;arc(m,p->center.x,p->center.y,p->radius,p->start_angle,s);break;}
   case DWG_TYPE_LWPOLYLINE:{auto p=e->tio.LWPOLYLINE;auto normal=p->extrusion;if(!(p->flag&1))normal={0,0,1};if(!validExtrusion(normal)){skipped["LWPOLYLINE_invalid_extrusion"]++;break;}m=projectedOcs(m,normal,p->elevation);if(!p->points||p->num_points>4000000){skipped["invalid_polyline"]++;break;}polyCenter(m,p);for(unsigned i=0;i<p->num_points;i++){unsigned j=i+1;if(j==p->num_points){if(!(p->flag&512))break;j=0;}edge(m,p->points[i].x,p->points[i].y,p->points[j].x,p->points[j].y,p->bulges&&i<p->num_bulges?p->bulges[i]:0);}break;}
   case DWG_TYPE_POLYLINE_3D:{auto p=e->tio.POLYLINE_3D;auto v=get_first_owned_subentity(o);std::vector<BITCODE_3BD> vs;unsigned guard=0;while(v&&guard++<=dwg->num_objects){if(v->fixedtype==DWG_TYPE_VERTEX_3D)vs.push_back(v->tio.entity->tio.VERTEX_3D->point);v=get_next_owned_subentity(o,v);}for(size_t i=0;i<vs.size();i++){size_t j=i+1;if(j==vs.size()){if(!(p->flag&1))break;j=0;}straight3(m,vs[i],vs[j]);}break;}
   case DWG_TYPE_POLYLINE_2D:{auto p=e->tio.POLYLINE_2D;if(!validExtrusion(p->extrusion)){skipped["POLYLINE_2D_invalid_extrusion"]++;break;}m=projectedOcs(m,p->extrusion,p->elevation);auto v=get_first_owned_subentity(o);std::vector<Dwg_Entity_VERTEX_2D*> vs;unsigned guard=0;while(v&&guard++<=dwg->num_objects){if(v->fixedtype==DWG_TYPE_VERTEX_2D)vs.push_back(v->tio.entity->tio.VERTEX_2D);v=get_next_owned_subentity(o,v);}double gx,gy;if((p->flag&1)&&cadPolylineCenter(vs.size(),[&](size_t i){return vs[i]->point;},[&](size_t i){return vs[i]->bulge;},gx,gy))snap(m,gx,gy,6);for(size_t i=0;i<vs.size();i++){size_t j=i+1;if(j==vs.size()){if(!(p->flag&1))break;j=0;}edge(m,vs[i]->point.x,vs[i]->point.y,vs[j]->point.x,vs[j]->point.y,vs[i]->bulge);}break;}
   case DWG_TYPE_INSERT:{auto p=e->tio.INSERT;if(!validExtrusion(p->extrusion)){skipped["INSERT_invalid_extrusion"]++;break;}auto parent=m;auto b=dwg_ref_object(dwg,p->block_header);if(!b||b->fixedtype!=DWG_TYPE_BLOCK_HEADER){skipped["missing_block"]++;break;}auto base=b->tio.object->tio.BLOCK_HEADER->base_pt;m=projectedOcs(m,p->extrusion,p->ins_pt.z-base.z*p->scale.z);double c=cos(p->rotation),s=sin(p->rotation);Mat t{c*p->scale.x,s*p->scale.x,-s*p->scale.y,c*p->scale.y,p->ins_pt.x,p->ins_pt.y};t.i=p->scale.z;t.x-=t.a*base.x+t.c*base.y;t.y-=t.b*base.x+t.d*base.y;const bool clipped=pushClip(o->handle.value,mul(m,t));block(b,mul(m,t),ink,layer);if(p->has_attribs){auto a=get_first_owned_subentity(o);unsigned guard=0;while(a&&guard++<=dwg->num_objects){entity(a,parent,blockColor,inherited);a=get_next_owned_subentity(o,a);}}if(clipped)activeClips.pop_back();break;}
   case DWG_TYPE_BLOCK:case DWG_TYPE_ENDBLK:case DWG_TYPE_SEQEND:break;
   default:if(tchDimension(o,m,layer,blockColor))break;if(e->preview&&e->preview_size&&(e->preview_is_proxy||hasSavedGraphics((unsigned char*)e->preview,e->preview_size)))proxy((unsigned char*)e->preview,e->preview_size,m,layer,blockColor,e->tio.POINT);else{std::string name=o->dxfname?o->dxfname:o->name?o->name:"unknown";if(o->fixedtype==DWG_TYPE_UNKNOWN_ENT){name+="_type_"+std::to_string(o->type);for(unsigned k=0;k<dwg->num_classes;k++)if(dwg->dwg_class[k].number==o->type&&dwg->dwg_class[k].dxfname){name+="_";name+=dwg->dwg_class[k].dxfname;break;}}for(auto& c:name)if(!std::isalnum((unsigned char)c)&&c!='_')c='_';skipped[name]++;}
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
  stage("geometry");std::vector<char> spoolBuffer(1024*1024);Scene scene{};scene.host=&host;scene.oleImageBudget=std::max<int64_t>(0,sceneBytes)/4;scene.fills.open(std::string(out)+".fillspool");scene.maxSegments=(INT32_MAX-8)/24;scene.templateBudget=host.templateCacheBytes(std::max<int64_t>(0,sceneBytes)/8);scene.dwg=&dwg;
  scene.spool.rdbuf()->pubsetbuf(spoolBuffer.data(),spoolBuffer.size());
  scene.spool.open(raw,std::ios::binary);if(!scene.spool)throw std::runtime_error("Cannot create temporary geometry");scene.block(dwg_model_space_object(&dwg),{});
  CadMaskIndex instanceMasks(scene.masks);std::vector<BlockInstance> shared;
  for(auto& instance:scene.instances){
   if(instanceMasks.candidates(instance.l,instance.b,instance.r,instance.t,instance.order).empty())shared.push_back(instance);
   else {scene.order=instance.order;for(auto l:instance.mesh->lines){scene.ink=l.color;scene.line(instance.m,l.x,l.y,l.u,l.v);}instance.sharedLines=false;instance.sharedFills=false;shared.push_back(instance);}
  }
  scene.instances=std::move(shared);scene.spool.close();auto traversed=Clock::now();
  __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudStage","rawLines=%zu rawFills=%zu visited=%u bounds=%g,%g,%g,%g",scene.segments,scene.fills.size(),scene.visited,scene.minx,scene.miny,scene.maxx,scene.maxy);
  if(scene.segments==0&&scene.instances.empty()&&scene.fills.size()==0&&scene.oleImages.empty())throw std::runtime_error("No supported model-space geometry (prototype subset)");
  CadMaskIndex maskIndex(scene.masks);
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
  DirectSections sections(out,cx,cy,scale);
  double left=INFINITY,bottom=INFINITY,right=-INFINITY,top=-INFINITY;
  auto include=[&](double x,double y){left=std::min(left,x);bottom=std::min(bottom,y);right=std::max(right,x);top=std::max(top,y);};
  for(auto& i:scene.instances)if(i.sharedLines||i.sharedFills){include(i.l,i.b);include(i.r,i.t);}
  for(auto& image:scene.oleImages)for(auto& poly:image.polygons)for(auto& part:maskIndex.fill(poly,image.order))for(auto p:part)include(p.x,p.y);
  size_t emitted=0;std::vector<char> readBuffer(1024*1024);std::ifstream inputGeometry;inputGeometry.rdbuf()->pubsetbuf(readBuffer.data(),readBuffer.size());inputGeometry.open(raw,std::ios::binary);
  std::vector<RawLine> rows(8192);
  for(size_t base=0;base<scene.segments;base+=rows.size()){
   auto count=std::min(rows.size(),scene.segments-base);inputGeometry.read((char*)rows.data(),count*sizeof(RawLine));if(!inputGeometry)throw std::runtime_error("Temporary geometry read failed");
   for(size_t i=0;i<count;i++){auto& row=rows[i];auto& q=row.p;
    auto emit=[&](Edge2 e){sections.line(e.x,e.y,e.u,e.v,row.ink);include(e.x,e.y);include(e.u,e.v);emitted++;};
    if(!maskIndex.intersects(std::min(q[0],q[2]),std::min(q[1],q[3]),std::max(q[0],q[2]),std::max(q[1],q[3]),row.order))emit({q[0],q[1],q[2],q[3]});
    else for(auto e:maskIndex.line({q[0],q[1],q[2],q[3]},row.order))emit(e);
   }
  }inputGeometry.close();std::remove(raw.c_str());auto normalized=Clock::now();auto snapped=normalized;
  uint64_t fillCount=0,sharedFillCount=0;
  auto fill=[&](const FilledTriangle& f){
   auto emit=[&](ClipPoint a,ClipPoint b,ClipPoint c){if(std::abs(clipCross(a,b,c))<1e-15)return;double p[]{a.x,a.y,b.x,b.y,c.x,c.y};sections.triangle(p,f.ink);include(a.x,a.y);include(b.x,b.y);include(c.x,c.y);fillCount++;};
   auto& p=f.p;
   if(!maskIndex.intersects(std::min({p[0],p[2],p[4]}),std::min({p[1],p[3],p[5]}),std::max({p[0],p[2],p[4]}),std::max({p[1],p[3],p[5]}),f.order))emit({p[0],p[1]},{p[2],p[3]},{p[4],p[5]});
   else for(auto& poly:maskIndex.fill({{p[0],p[1]},{p[2],p[3]},{p[4],p[5]}},f.order))for(size_t k=2;k<poly.size();k++)emit(poly[0],poly[k-1],poly[k]);
  };
  std::vector<size_t> fillInstances;for(size_t i=0;i<scene.instances.size();i++)if(!scene.instances[i].mesh->fills.empty())fillInstances.push_back(i);
  std::stable_sort(fillInstances.begin(),fillInstances.end(),[&](size_t a,size_t b){return scene.instances[a].fillOrder<scene.instances[b].fillOrder;});
  auto emitInstance=[&](size_t id){auto& i=scene.instances[id];
   if(i.sharedFills&&std::abs(i.m.a*i.m.d-i.m.b*i.m.c)>1e-15){sections.instance(id);fillCount+=i.mesh->fills.size();sharedFillCount+=i.mesh->fills.size();}
   else{uint64_t order=i.fillOrder;for(auto f:i.mesh->fills){for(int k=0;k<3;k++){double x=f.p[k*2],y=f.p[k*2+1];f.p[k*2]=i.m.a*x+i.m.c*y+i.m.x;f.p[k*2+1]=i.m.b*x+i.m.d*y+i.m.y;}f.order=order++;fill(f);}}
  };
  size_t next=0;for(auto& f:scene.fills){while(next<fillInstances.size()&&scene.instances[fillInstances[next]].fillOrder<f.order)emitInstance(fillInstances[next++]);fill(f);}while(next<fillInstances.size())emitInstance(fillInstances[next++]);
  scene.fills.clear();auto filled=Clock::now();
  if(std::isfinite(left)){cx=(left+right)/2;cy=(bottom+top)/2;scale=std::max({right-left,top-bottom,1e-9})/2;}
  if(savedView){cx=viewX;cy=viewY;scale=viewScale;}
  auto writeSnaps=[&](){
  scene.snaps.erase(std::remove_if(scene.snaps.begin(),scene.snaps.end(),[&](auto p){return maskIndex.hides({p.x,p.y},p.order);}),scene.snaps.end());
  std::sort(scene.snaps.begin(),scene.snaps.end(),[](const Snap& a,const Snap& b){return a.x!=b.x?a.x<b.x:(a.y!=b.y?a.y<b.y:a.kind<b.kind);});
  scene.snaps.erase(std::unique(scene.snaps.begin(),scene.snaps.end(),[](const Snap& a,const Snap& b){return a.x==b.x&&a.y==b.y&&a.kind==b.kind;}),scene.snaps.end());
  std::ofstream sf(std::string(out)+".snap",std::ios::binary);for(auto p:scene.snaps){float x=(p.x-cx)/scale,y=(p.y-cy)/scale;int32_t kind=p.kind;sf.write((char*)&x,4);sf.write((char*)&y,4);sf.write((char*)&kind,4);}if(!sf)throw std::runtime_error("Snap write failed");sf.close();
  };
  auto writeBlocks=[&](){writeBlockInstances(std::string(out)+".blocks",scene.instances,cx,cy,scale);};
  // Disjoint inputs/output files; no reader, JNI, allocator or drawing-order
  // state is shared by these workers. Commit the scene only after all succeed.
  const unsigned prepareThreads=parallel?std::max(1u,std::min(3u,std::thread::hardware_concurrency())):1;
  stage("tiles");
  if(prepareThreads==3){
   auto snapsJob=std::async(std::launch::async,writeSnaps);
   auto blocksJob=std::async(std::launch::async,writeBlocks);
   sections.finish(cx,cy,scale);snapsJob.get();blocksJob.get();
  }else if(prepareThreads==2){
   auto blocksJob=std::async(std::launch::async,writeBlocks);
   writeSnaps();sections.finish(cx,cy,scale);blocksJob.get();
  }else{writeSnaps();writeBlocks();sections.finish(cx,cy,scale);}
  scene.writeOleImages(std::string(out)+".images",cx,cy,scale,maskIndex);
  uint64_t n=emitted*4,fn=fillCount*3;std::ofstream marker(out,std::ios::binary);int32_t zero=0;marker.write((char*)&zero,4);if(!marker)throw std::runtime_error("Cannot commit scene marker");marker.close();
  std::ostringstream scaleText;scaleText<<std::setprecision(17)<<scale;
  auto end=Clock::now();auto ms=[](auto a,auto b){return std::chrono::duration_cast<std::chrono::milliseconds>(b-a).count();};
  result="{\"readerCpuMs\":"+std::to_string(readerCpuMs)+",\"readerMajorFaults\":"+std::to_string(readerEnd.ru_majflt-readerStart.ru_majflt)+",\"readerMinorFaults\":"+std::to_string(readerEnd.ru_minflt-readerStart.ru_minflt)+",\"readerInputBlocks\":"+std::to_string(readerEnd.ru_inblock-readerStart.ru_inblock)+",\"savedWorkingView\":"+std::string(savedView?"true":"false")+",\"sharedBlockInstances\":"+std::to_string(scene.instances.size())+",\"sharedBlockSegments\":"+std::to_string([&](){size_t n=0;for(auto& i:scene.instances)if(i.sharedLines)n+=i.mesh->lines.size();return n;}())+",\"sharedFillTriangles\":"+std::to_string(sharedFillCount)+",\"readerArenaBytes\":"+std::to_string(arenaBytes)+",\"pagedReaderBytes\":"+std::to_string(cg_paged_bytes())+",\"maskCount\":"+std::to_string(scene.masks.size())+",\"clippedInserts\":"+std::to_string(scene.clippedInserts)+",\"textCacheHits\":"+std::to_string(textTemplateHits)+",\"fillTriangles\":"+std::to_string(fn/3)+",\"textOutlines\":"+std::to_string(scene.textCount)+",\"fontFallback\":"+(scene.textCount?std::string("true"):std::string("false"))+",\"blockTemplates\":"+std::to_string(templateCount)+",\"blockCacheHits\":"+std::to_string(templateHits)+",\"decodeMs\":"+std::to_string(ms(t,decoded))+",\"geometryMs\":"+std::to_string(ms(decoded,end))+",\"segments\":"+std::to_string(n/4)+",\"readerFlags\":"+std::to_string(error)+",\"traversalMs\":"+std::to_string(ms(decoded,traversed))+",\"releaseMs\":"+std::to_string(ms(traversed,released))+",\"normalizeMs\":"+std::to_string(ms(released,normalized))+",\"snapMs\":"+std::to_string(ms(normalized,snapped))+",\"fillMs\":"+std::to_string(ms(snapped,filled))+",\"tilesMs\":"+std::to_string(ms(filled,end))+",\"skipped\":{";
  bool first=true;for(auto& p:scene.skipped){if(!first)result+=",";first=false;result+="\""+p.first+"\":"+std::to_string(p.second);}result+="},\"modelScale\":"+scaleText.str()+",\"insunits\":"+std::to_string(units)+"}";
  bool nativeComplete=true;for(const auto& item:scene.skipped)if(item.second&&item.first!="hidden_entity"&&item.first!="hidden_layer")nativeComplete=false;
  std::ostringstream origin;origin<<",\"nativeComplete\":"<<(nativeComplete?"true":"false");origin<<std::setprecision(17)<<",\"modelOriginX\":"<<cx<<",\"modelOriginY\":"<<cy;result.pop_back();result+=origin.str();result+=",\"readerSpilledBytes\":"+std::to_string(spilledBytes)+",\"prepareThreads\":"+std::to_string(prepareThreads)+"}";
 }catch(const std::exception& e){result="{\"error\":\""+std::string(e.what())+"\"}";}
 cg_arena_end();std::remove(raw.c_str());std::remove(phase.c_str());std::remove(visible.c_str());std::remove(visibleFill.c_str());return result;
}
