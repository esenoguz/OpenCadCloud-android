#include "render_tiles.h"
#include <sys/mman.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>
#include <vector>
#include <map>
#include <array>
#include <unordered_set>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <limits>
#include <stdexcept>
#include <string>
#include <fstream>

namespace {
constexpr int GRID=64, CELLS=GRID*GRID, LEVELS=3;
struct Vertex {float x,y; uint32_t color;};
struct Segment {Vertex a,b;};
struct Tile {uint32_t level,first,count;float minx,miny,maxx,maxy;};
struct PackedVertex {float x,y;uint32_t color;};
static_assert(sizeof(Segment)==24 && sizeof(Tile)==28 && sizeof(PackedVertex)==12);
struct Mapping {
 int fd=-1;void* data=MAP_FAILED;size_t size=0;
 Mapping(const char* path,size_t bytes=0):size(bytes){
  fd=open(path,bytes?O_RDWR|O_CREAT|O_TRUNC:O_RDONLY,0600);
  if(fd<0)throw std::runtime_error("Cannot open render cache");
  if(bytes){if(ftruncate(fd,bytes)||fallocate(fd,0,0,bytes)){close(fd);throw std::runtime_error("Render cache storage unavailable");}}
  else {struct stat s{};if(fstat(fd,&s)){close(fd);throw std::runtime_error("Invalid render cache");}size=s.st_size;}
  data=mmap(nullptr,size,bytes?PROT_READ|PROT_WRITE:PROT_READ,MAP_SHARED,fd,0);
  if(data==MAP_FAILED){close(fd);throw std::runtime_error("Cannot map render cache");}
 }
 ~Mapping(){if(data!=MAP_FAILED)munmap(data,size);if(fd>=0)close(fd);}
};
int cell(const Segment& s){
 int x=std::clamp(int(((s.a.x+s.b.x)*.25f+.5f)*GRID),0,GRID-1);
 int y=std::clamp(int(((s.a.y+s.b.y)*.25f+.5f)*GRID),0,GRID-1);
 return y*GRID+x;
}
struct Key {
 int x,y,u,v;uint32_t color;
 bool operator==(const Key& b)const{return x==b.x&&y==b.y&&u==b.u&&v==b.v&&color==b.color;}
};
struct Hash {size_t operator()(const Key& k)const {
 uint64_t h=1469598103934665603ULL;
 for(uint32_t x:{uint32_t(k.x),uint32_t(k.y),uint32_t(k.u),uint32_t(k.v),k.color}){h^=x;h*=1099511628211ULL;}return size_t(h);
}};
void simplify(const Segment* src,size_t n,int resolution,const std::string& path){
 std::unordered_set<Key,Hash> seen;std::ofstream result(path,std::ios::binary);
 for(size_t i=0;i<n;i++){
  const auto& s=src[i];
  Key k{int(std::lround(s.a.x*resolution)),int(std::lround(s.a.y*resolution)),int(std::lround(s.b.x*resolution)),int(std::lround(s.b.y*resolution)),s.a.color};
  if(k.x==k.u&&k.y==k.v)continue;
  if(k.x>k.u||(k.x==k.u&&k.y>k.v)){std::swap(k.x,k.u);std::swap(k.y,k.v);}
  if(seen.insert(k).second){Segment v{{float(k.x)/resolution,float(k.y)/resolution,k.color},{float(k.u)/resolution,float(k.v)/resolution,k.color}};result.write((char*)&v,sizeof(v));}
  // Clearing the dedup set can retain duplicate preview lines, never lose detail.
  if(seen.size()>262144)seen.clear();
 }
 if(!result)throw std::runtime_error("Preview working storage full");
}
}
void prepareRenderTiles(const char* scenePath,int64_t budgetBytes,const std::function<void()>& previewReady){
 Mapping source(scenePath);if(source.size<4)throw std::runtime_error("Invalid scene");
 int32_t coordinates;std::memcpy(&coordinates,source.data,4);
 if(coordinates<0||coordinates%4||source.size!=4+int64_t(coordinates)*6)throw std::runtime_error("Invalid scene size");
 auto src=reinterpret_cast<const Segment*>(static_cast<const char*>(source.data)+4);size_t count=coordinates/4;
 std::string coarsePath=std::string(scenePath)+".coarse",finePath=std::string(scenePath)+".fine";
 struct Cleanup {std::string a,b;~Cleanup(){unlink(a.c_str());unlink(b.c_str());}} cleanup{coarsePath,finePath};
 simplify(src,count,512,coarsePath);
 // Empty preview is valid: reserve a dummy segment but use zero logical count.
 auto ensureFile=[](const std::string& p){struct stat s{};stat(p.c_str(),&s);if(s.st_size==0){std::ofstream f(p,std::ios::binary);Segment zero{};f.write((char*)&zero,sizeof(zero));return size_t(0);}return size_t(s.st_size/sizeof(Segment));};
 auto coarseCount=ensureFile(coarsePath);Mapping coarse(coarsePath.c_str());
 auto write=[&](const std::string& path,const std::vector<const Segment*>& inputs,const std::vector<size_t>& lengths){
  std::vector<Tile> tiles;std::vector<std::array<int,CELLS>> indexes(inputs.size());for(auto& index:indexes)index.fill(-1);uint64_t total=0;
  for(size_t level=0;level<inputs.size();level++){
   auto& index=indexes[level];
   for(size_t i=0;i<lengths[level];i++){auto& seg=inputs[level][i];int key=cell(seg);int idx=index[key];
    if(idx<0){index[key]=tiles.size();tiles.push_back({uint32_t(level),0,2,INFINITY,INFINITY,-INFINITY,-INFINITY});}else tiles[idx].count+=2;
   }
   total+=lengths[level]*2;
  }
  uint64_t header=16+tiles.size()*sizeof(Tile),bytes=total*sizeof(PackedVertex);
  if(bytes>INT32_MAX-8)throw std::runtime_error("Render cache exceeds supported mapped-file size");
  uint32_t first=0;std::vector<uint32_t> cursor;for(auto& t:tiles){t.first=first;cursor.push_back(first);first+=t.count;}
  std::string temp=path+".part";
  try{
   Mapping output(temp.c_str(),header+bytes);auto h=static_cast<uint32_t*>(output.data);h[0]=0x43475431;h[1]=1;h[2]=total;h[3]=tiles.size();auto dest=reinterpret_cast<PackedVertex*>(static_cast<char*>(output.data)+header);
   for(size_t level=0;level<inputs.size();level++)for(size_t i=0;i<lengths[level];i++){
    const auto& seg=inputs[level][i];auto idx=indexes[level][cell(seg)];auto& t=tiles[idx];auto at=cursor[idx];cursor[idx]+=2;
    dest[at]={seg.a.x,seg.a.y,seg.a.color};dest[at+1]={seg.b.x,seg.b.y,seg.b.color};
    t.minx=std::min({t.minx,seg.a.x,seg.b.x});t.miny=std::min({t.miny,seg.a.y,seg.b.y});t.maxx=std::max({t.maxx,seg.a.x,seg.b.x});t.maxy=std::max({t.maxy,seg.a.y,seg.b.y});
    if((i&262143)==262143)madvise(output.data,output.size,MADV_DONTNEED);
   }
   std::memcpy(h+4,tiles.data(),tiles.size()*sizeof(Tile));if(msync(output.data,output.size,MS_SYNC)||rename(temp.c_str(),path.c_str()))throw std::runtime_error("Cannot commit render cache");
  }catch(...){unlink(temp.c_str());throw;}
 };
 if(coarseCount){write(std::string(scenePath)+".preview",{static_cast<const Segment*>(coarse.data)},{coarseCount});previewReady();}
 simplify(src,count,4096,finePath);auto fineCount=ensureFile(finePath);Mapping fine(finePath.c_str());
 write(std::string(scenePath)+".tiles",{static_cast<const Segment*>(coarse.data),static_cast<const Segment*>(fine.data),src},{coarseCount,fineCount,count});
}
