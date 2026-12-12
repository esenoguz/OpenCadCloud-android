#pragma once
#include <fstream>
#include <vector>
#include <array>
#include <cmath>
#include <algorithm>
#include <stdexcept>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <unordered_set>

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
  struct Slot {Key key{};uint32_t generation=0;};
  std::vector<Slot> slots;
  size_t count=0;uint32_t generation=1;
  public:
  bool insert(const Key& key){
   if(slots.empty())slots.resize(524288);
   uint64_t h=Hash{}(key);
   // Rounded float keys have many zero low bits; avalanche before masking.
   h^=h>>33;h*=0xff51afd7ed558ccdULL;h^=h>>33;h*=0xc4ceb9fe1a85ec53ULL;h^=h>>33;
   size_t i=h&(slots.size()-1);
   while(slots[i].generation==generation){if(slots[i].key==key)return false;i=(i+1)&(slots.size()-1);}
   slots[i].key=key;slots[i].generation=generation;count++;return true;
  }
  size_t size()const{return count;}
  void clear(){count=0;if(++generation==0){for(auto& s:slots)s.generation=0;generation=1;}}
 };
 std::array<PreviewSet,2> previews;
 static_assert(sizeof(Vertex)==12&&sizeof(Tile)==28&&sizeof(FillCommand)==28);

 std::array<Bucket,3*32*32> buckets;
 std::vector<Tile> tiles;
 std::vector<FillCommand> commands;
 std::ofstream lines,fills;
 std::string path;
 double cx,cy,scale;
 int32_t vertices=0,fillVertices=0;
 size_t buffered=0;
 FillCommand fillRun{-1,0,0,INFINITY,INFINITY,-INFINITY,-INFINITY};
 static uint32_t rgba(uint32_t ink,bool flags){return ((ink>>16)&255)|((ink&0xff00))|((ink&255)<<16)|uint32_t(((ink&0x1000000)?254:255)-(flags?((ink&0x2000000)?2:(ink&0x4000000)?4:0):0))<<24;}
 void flush(int id){auto& v=buckets[id].vertices;if(v.empty())return;
  if(int64_t(vertices)+v.size()>(INT32_MAX-32)/12)throw std::runtime_error("Vertex section file exceeds supported size");
  Tile tile{id/1024,vertices,int32_t(v.size()),INFINITY,INFINITY,-INFINITY,-INFINITY};
  for(auto p:v){tile.l=std::min(tile.l,p.x);tile.b=std::min(tile.b,p.y);tile.r=std::max(tile.r,p.x);tile.t=std::max(tile.t,p.y);}
  lines.write((char*)v.data(),v.size()*sizeof(Vertex));vertices+=v.size();buffered-=v.size();v.clear();tiles.push_back(tile);
 }
 void append(int level,Vertex a,Vertex b){
  int x=int(std::clamp(((double(a.x)+b.x)*.25+.5)*32,0.0,31.0)),y=int(std::clamp(((double(a.y)+b.y)*.25+.5)*32,0.0,31.0));
  int id=level*1024+y*32+x;auto& v=buckets[id].vertices;v.push_back(a);v.push_back(b);buffered+=2;
  if(v.size()>=4096)flush(id);
  if(buffered>=524288){auto largest=std::max_element(buckets.begin(),buckets.end(),[](auto& a,auto& b){return a.vertices.size()<b.vertices.size();});flush(int(largest-buckets.begin()));}
 }
 void flushFill(){if(fillRun.count){commands.push_back(fillRun);fillRun={-1,fillVertices,0,INFINITY,INFINITY,-INFINITY,-INFINITY};}}
 public:
 DirectSections(const std::string& name,double x,double y,double s):path(name),cx(x),cy(y),scale(s){
  lines.open(path+".tiles.part",std::ios::binary);fills.open(path+".fill.part",std::ios::binary);
  char header[32]{};lines.write(header,32);fills.write(header,4);
 }
 void line(double x,double y,double u,double v,uint32_t ink){
  Vertex a{float((x-cx)/scale),float((y-cy)/scale),rgba(ink,true)},b{float((u-cx)/scale),float((v-cy)/scale),rgba(ink,true)};
  append(2,a,b);
  for(int level=0;level<2;level++){float resolution=level?4096:512;auto p=a,q=b;
   p.x=std::round(p.x*resolution)/resolution;p.y=std::round(p.y*resolution)/resolution;q.x=std::round(q.x*resolution)/resolution;q.y=std::round(q.y*resolution)/resolution;
   if(p.x==q.x&&p.y==q.y)continue;
   if(p.x>q.x||(p.x==q.x&&p.y>q.y))std::swap(p,q);
   float xy[]{p.x==0?0:p.x,p.y==0?0:p.y,q.x==0?0:q.x,q.y==0?0:q.y};Key key{};std::memcpy(key.p,xy,16);key.p[4]=p.color;
   if(previews[level].insert(key))append(level,p,q);
   // Bound preview dedup memory. Full-detail vertices above are never deduplicated.
   if(previews[level].size()>262144)previews[level].clear();
  }
 }
 void triangle(const double* p,uint32_t ink){
  if(int64_t(fillVertices)+3>(INT32_MAX-4)/12)throw std::runtime_error("Fill section file exceeds supported size");
  Vertex v[3];for(int i=0;i<3;i++){v[i]={float((p[i*2]-cx)/scale),float((p[i*2+1]-cy)/scale),rgba(ink,false)};fillRun.l=std::min(fillRun.l,v[i].x);fillRun.b=std::min(fillRun.b,v[i].y);fillRun.r=std::max(fillRun.r,v[i].x);fillRun.t=std::max(fillRun.t,v[i].y);}
  fills.write((char*)v,sizeof(v));fillVertices+=3;fillRun.count+=3;if(fillRun.count>=384)flushFill();
 }
 void instance(int index){flushFill();commands.push_back({index,0,0,0,0,0,0});}
 void finish(double finalX,double finalY,double finalScale){
  for(int id=0;id<int(buckets.size());id++)flush(id);flushFill();
  int32_t header[]{0x43475431,2,vertices,int32_t(tiles.size())};float frame[]{float(scale/finalScale),float((cx-finalX)/finalScale),float((cy-finalY)/finalScale)};
  lines.seekp(0);lines.write((char*)header,sizeof(header));lines.write((char*)frame,sizeof(frame));fills.seekp(0);fills.write((char*)&fillVertices,4);
  std::ofstream index(path+".tileindex.part",std::ios::binary),order(path+".fillorder.part",std::ios::binary);
  index.write((char*)tiles.data(),tiles.size()*sizeof(Tile));order.write((char*)commands.data(),commands.size()*sizeof(FillCommand));
  lines.flush();fills.flush();index.flush();order.flush();
  if(!lines||!fills||!index||!order)throw std::runtime_error("Section storage full");lines.close();fills.close();index.close();order.close();
  for(auto suffix:{".tiles",".fill",".tileindex",".fillorder"})if(std::rename((path+suffix+".part").c_str(),(path+suffix).c_str()))throw std::runtime_error("Cannot commit sections");
 }
};
