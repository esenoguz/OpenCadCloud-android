#pragma once
#include "cad_ole.h"
#include <algorithm>
#include <limits>
namespace cad_ole {
struct XY{double x=0,y=0;};
struct Matrix{double a=1,b=0,c=0,d=1,x=0,y=0;
 XY at(XY p)const{return {a*p.x+c*p.y+x,b*p.x+d*p.y+y};}
};
inline Matrix mul(Matrix a,Matrix b){return {a.a*b.a+a.c*b.b,a.b*b.a+a.d*b.b,a.a*b.c+a.c*b.d,a.b*b.c+a.d*b.d,a.a*b.x+a.c*b.y+a.x,a.b*b.x+a.d*b.y+a.y};}
struct Rect{double l,t,r,b;};
struct Font{double height=12,width=0,angle=0;int weight=400;bool italic=false,underline=false,strike=false;std::string name;};
struct EmfObject{int kind=0;uint32_t color=0,style=0;double width=1;Font font;};
struct EmfPrimitive{
 enum Kind{Lines,Polygon,Text} kind;
 std::vector<std::vector<XY>> paths;uint32_t color=0;double width=0;
 std::vector<Rect> clip;bool clipped=false;int fillMode=1;
 std::u16string text;std::vector<XY> advances;Font font;Matrix textMatrix;uint32_t align=0,options=0;
};
struct EmfDrawing{std::vector<EmfPrimitive> primitives;std::vector<std::string> warnings;};
class EmfReader{
 View data;EmfDrawing result;
 struct State{XY window{},extent{1,1},viewport{},viewExtent{1,1},current{};Matrix world{};EmfObject pen{1,0,0,1},brush{2,0xffffff,0,0};Font font;uint32_t text=0,background=0xffffff,align=0;int fill=1,bkMode=2;std::vector<Rect> clip;bool clipped=false;};
 State state;std::vector<State> stack;std::map<uint32_t,EmfObject> objects;Matrix normalize;
 Matrix mapping()const{
  if(state.extent.x==0||state.extent.y==0)throw std::runtime_error("Zero EMF mapping extent");
  double x=state.viewExtent.x/state.extent.x,y=state.viewExtent.y/state.extent.y;
  return mul(normalize,mul(Matrix{x,0,0,y,state.viewport.x-state.window.x*x,state.viewport.y-state.window.y*y},state.world));
 }
 static XY point(View r,size_t p){return {double(r.i32(p)),double(r.i32(p+4))};}
 static Rect rect(View r,size_t p){return {double(r.i32(p)),double(r.i32(p+4)),double(r.i32(p+8)),double(r.i32(p+12))};}
 static uint32_t rgb(uint32_t color){return ((color&255)<<16)|(color&0xff00)|((color>>16)&255);}
 static Matrix matrix(View r,size_t p){return {r.f32(p),r.f32(p+4),r.f32(p+8),r.f32(p+12),r.f32(p+16),r.f32(p+20)};}
 Rect mapped(Rect r,Matrix m)const{auto a=m.at({r.l,r.t}),b=m.at({r.r,r.b}),c=m.at({r.r,r.t}),d=m.at({r.l,r.b});return {std::min({a.x,b.x,c.x,d.x}),std::min({a.y,b.y,c.y,d.y}),std::max({a.x,b.x,c.x,d.x}),std::max({a.y,b.y,c.y,d.y})};}
 void intersect(Rect r){if(state.clipped){std::vector<Rect> next;for(auto a:state.clip){Rect q{std::max(a.l,r.l),std::max(a.t,r.t),std::min(a.r,r.r),std::min(a.b,r.b)};if(q.l<q.r&&q.t<q.b)next.push_back(q);}state.clip=std::move(next);}else{state.clip={r};state.clipped=true;}}
 EmfPrimitive base(EmfPrimitive::Kind k,uint32_t color)const{EmfPrimitive p;p.kind=k;p.color=color;p.clip=state.clip;p.clipped=state.clipped;p.fillMode=state.fill;return p;}
 void paths(std::vector<std::vector<XY>> paths,bool closed,bool fill){
  auto m=mapping();for(auto& path:paths)for(auto& p:path)p=m.at(p);
  if(fill&&state.brush.style==0){auto p=base(EmfPrimitive::Polygon,state.brush.color);p.paths=paths;result.primitives.push_back(std::move(p));}
  else if(fill&&state.brush.style!=1)throw std::runtime_error("Unsupported saved EMF patterned brush");
  if((state.pen.style&15)!=5){auto p=base(EmfPrimitive::Lines,state.pen.color);p.width=std::abs(state.pen.width)*std::hypot(m.a,m.b);p.paths=std::move(paths);if(closed)for(auto& path:p.paths)if(!path.empty())path.push_back(path.front());result.primitives.push_back(std::move(p));}
 }
 void rectangle(Rect r,uint32_t color){auto p=base(EmfPrimitive::Polygon,color);auto m=mapping();p.paths={{m.at({r.l,r.t}),m.at({r.r,r.t}),m.at({r.r,r.b}),m.at({r.l,r.b})}};result.primitives.push_back(std::move(p));}
 void select(uint32_t id){
  EmfObject object;
  if(id&0x80000000){switch(id&0x7fffffff){case 0:object={2,0xffffff,0,0};break;case 1:object={2,0xc0c0c0,0,0};break;case 2:object={2,0x808080,0,0};break;case 3:object={2,0x404040,0,0};break;case 4:object={2,0,0,0};break;case 5:object={2,0,1,0};break;case 6:object={1,0xffffff,0,1};break;case 7:object={1,0,0,1};break;case 8:object={1,0,5,0};break;case 10:case 11:case 12:case 13:case 14:case 16:case 17:object.kind=3;break;default:throw std::runtime_error("Unsupported EMF stock object");}}
  else{auto it=objects.find(id);if(it==objects.end())throw std::runtime_error("Missing EMF object handle");object=it->second;}
  if(object.kind==1)state.pen=object;else if(object.kind==2)state.brush=object;else if(object.kind==3)state.font=object.font;
 }
 void record(uint32_t kind,View r){
  switch(kind){
   case 1:case 14:case 70:case 48:case 98:return; // header/EOF, saved comments, palette selection, ICM mode
   case 9:state.extent=point(r,8);return;
   case 10:state.window=point(r,8);return;
   case 11:state.viewExtent=point(r,8);return;
   case 12:state.viewport=point(r,8);return;
   case 13:return; // brush origin has no effect on the admitted solid brushes
   case 31:case 32:{double xd=r.i32(12),yd=r.i32(20);if(!xd||!yd)throw std::runtime_error("Invalid EMF viewport scale");auto& extent=kind==31?state.viewExtent:state.extent;extent.x*=r.i32(8)/xd;extent.y*=r.i32(16)/yd;return;}
   case 17:if(r.u32(8)!=1&&r.u32(8)!=8)throw std::runtime_error("Unsupported EMF map mode");return;
   case 18:state.bkMode=r.u32(8);return;
   case 19:state.fill=r.u32(8);return;
   case 20:if(r.u32(8)!=13)throw std::runtime_error("Unsupported EMF mix mode");return;
   case 22:state.align=r.u32(8);return;
   case 24:state.text=rgb(r.u32(8));return;
   case 25:state.background=rgb(r.u32(8));return;
   case 27:state.current=point(r,8);return;
   case 30:intersect(mapped(rect(r,8),mapping()));return;
   case 33:if(stack.size()>data.size/8)throw std::runtime_error("EMF state stack exceeds record budget");stack.push_back(state);return;
   case 34:{int n=r.i32(8);long index=n<0?long(stack.size())+n:long(n)-1;if(index<0||size_t(index)>=stack.size())throw std::runtime_error("Invalid EMF RestoreDC");state=stack[size_t(index)];stack.resize(size_t(index));return;}
   case 35:state.world=matrix(r,8);return;
   case 36:{auto m=matrix(r,8);switch(r.u32(32)){case 1:state.world={};break;case 2:state.world=mul(m,state.world);break;case 3:state.world=mul(state.world,m);break;case 4:state.world=m;break;default:throw std::runtime_error("Invalid EMF transform mode");}return;}
   case 37:select(r.u32(8));return;
   case 38:{EmfObject o;o.kind=1;o.style=r.u32(12);o.width=std::abs(double(r.i32(16)));o.color=rgb(r.u32(24));objects[r.u32(8)]=o;return;}
   case 39:{EmfObject o;o.kind=2;o.style=r.u32(12);o.color=rgb(r.u32(16));objects[r.u32(8)]=o;return;}
   case 40:objects.erase(r.u32(8));return;
   case 54:{auto next=point(r,8);paths({{state.current,next}},false,false);state.current=next;return;}
   case 3:case 4:case 86:case 87:{bool small=kind==86||kind==87;size_t count=r.u32(24),stride=small?4:8;r.check(28,count*stride);std::vector<XY> p;p.reserve(count);for(size_t i=0;i<count;i++)p.push_back(small?XY{double(int16_t(r.u16(28+i*4))),double(int16_t(r.u16(30+i*4)))}:point(r,28+i*8));bool closed=kind==3||kind==86;paths({std::move(p)},closed,closed);return;}
   case 8:case 91:{bool small=kind==91;size_t count=r.u32(24),points=r.u32(28);r.check(32,count*4);r.check(32+count*4,points*(small?4:8));std::vector<std::vector<XY>> all;size_t at=32+count*4,used=0;for(size_t i=0;i<count;i++){size_t n=r.u32(32+i*4);if(n>points-used)throw std::runtime_error("Invalid EMF polygon count");std::vector<XY> p;for(size_t j=0;j<n;j++){p.push_back(small?XY{double(int16_t(r.u16(at))),double(int16_t(r.u16(at+2)))}:point(r,at));at+=small?4:8;}used+=n;all.push_back(std::move(p));}if(used!=points)throw std::runtime_error("EMF polygon count mismatch");paths(std::move(all),true,true);return;}
   case 75:{uint32_t bytes=r.u32(8),mode=r.u32(12);if(!bytes&&mode==5){state.clip.clear();state.clipped=false;return;}auto region=r.sub(16,bytes);if(mode!=5||region.u32(0)!=32||region.u32(4)!=1)throw std::runtime_error("Unsupported saved EMF clip region operation");size_t n=region.u32(8);region.check(32,n*16);std::vector<Rect> clips;for(size_t i=0;i<n;i++)clips.push_back(mapped(rect(region,32+i*16),normalize));state.clip=std::move(clips);state.clipped=true;return;}
   case 76:{uint32_t rop=r.u32(40);if(rop==0xaa0029)return;if(rop!=0xf00021||state.brush.style!=0)throw std::runtime_error("Unsupported saved EMF bitmap operation");auto a=point(r,24);rectangle({a.x,a.y,a.x+r.i32(32),a.y+r.i32(36)},state.brush.color);return;}
   case 82:{EmfObject o;o.kind=3;o.font.height=r.i32(12);o.font.width=r.i32(16);o.font.angle=r.i32(20)/10.;o.font.weight=r.i32(28);r.check(32,4);o.font.italic=r.data[32]!=0;o.font.underline=r.data[33]!=0;o.font.strike=r.data[34]!=0;for(size_t i=40;i<104;i+=2){auto c=r.u16(i);if(!c)break;o.font.name+=c<128?char(c):'?';}objects[r.u32(8)]=o;return;}
   case 84:{size_t n=r.u32(44),offset=r.u32(48),dx=r.u32(72);uint32_t flags=r.u32(52);if(flags&0x10)throw std::runtime_error("EMF text uses font-specific glyph indexes");r.check(offset,n*2);if(dx)r.check(dx,n*((flags&0x2000)?8:4));if((flags&2)){auto q=rect(r,56);if(q.l<q.r&&q.t<q.b)rectangle(q,state.background);}auto p=base(EmfPrimitive::Text,state.text);p.font=state.font;p.align=state.align;p.options=flags;auto at=(state.align&1)?state.current:point(r,36);double angle=-state.font.angle*3.141592653589793/180.;p.textMatrix=mul(mapping(),{std::cos(angle),std::sin(angle),-std::sin(angle),std::cos(angle),at.x,at.y});for(size_t i=0;i<n;i++){p.text.push_back(char16_t(r.u16(offset+i*2)));if(dx)p.advances.push_back({double(r.i32(dx+i*((flags&0x2000)?8:4))),flags&0x2000?double(r.i32(dx+i*8+4)):0});}if(flags&4){auto old=state;intersect(mapped(rect(r,56),mapping()));p.clip=state.clip;p.clipped=state.clipped;state=old;}if(state.align&1){if(!dx)throw std::runtime_error("EMF current-position text has no advances");for(auto a:p.advances){state.current.x+=a.x;state.current.y+=a.y;}}result.primitives.push_back(std::move(p));return;}
   case 95:{EmfObject o;o.kind=1;o.style=r.u32(28);o.width=r.u32(32);if(r.u32(36)!=0)throw std::runtime_error("Unsupported EMF extended brush");o.color=rgb(r.u32(40));if(r.u32(48)!=0)throw std::runtime_error("Unsupported EMF user-style pen");objects[r.u32(8)]=o;return;}
   default:throw std::runtime_error("Unsupported saved EMF record "+std::to_string(kind));
  }
 }
public:
 explicit EmfReader(View v):data(v){validateEmf(data,result.warnings);auto bounds=rect(data,8);double width=bounds.r-bounds.l+1,height=bounds.b-bounds.t+1;if(width<=0||height<=0)throw std::runtime_error("Invalid EMF bounds");normalize={1/width,0,0,1/height,-bounds.l/width,-bounds.t/height};}
 EmfDrawing read(){for(size_t p=0;p<data.size;){uint32_t kind=data.u32(p),size=data.u32(p+4);try{record(kind,data.sub(p,size));}catch(const std::exception& e){result.warnings.push_back("EMF record "+std::to_string(kind)+" at "+std::to_string(p)+": "+e.what());}p+=size;}return std::move(result);}
};
}
