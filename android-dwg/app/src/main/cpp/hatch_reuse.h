#pragma once
#include "polygon_fill.h"
#include <array>
#include <map>
#include <vector>

// Source entities remain stable until the reader arena is released. Store
// local geometry only. Ink, exclusion flags, clipping and projection are
// evaluated by the normal emitters for every placement.
class HatchReuse {
 public:
  using Face = std::array<double,6>;
  struct Mesh {
    std::vector<Face> faces;
    std::vector<Edge2> lines;
    size_t bytes() const { return faces.capacity()*sizeof(Face)+lines.capacity()*sizeof(Edge2); }
    template<class Fill, class Line> void replay(Fill fill, Line line) const {
      for(const auto& f:faces) fill(f[0],f[1],f[2],f[3],f[4],f[5]);
      for(const auto& e:lines) line(e.x,e.y,e.u,e.v);
    }
  };
 private:
  std::map<const void*,Mesh> entries;
  size_t used=0;
 public:
  size_t hits=0;
  const Mesh* find(const void* key) {
    auto at=entries.find(key);
    if(at==entries.end()) return nullptr;
    ++hits;
    return &at->second;
  }
  void clear(){ entries.clear(); used=0; }
  class Builder {
    HatchReuse& owner;
    const void* key;
    size_t remaining;
    Mesh mesh;
    template<class T> void add(std::vector<T>& list,T value){
      if(!remaining)return;
      if(list.size()==list.capacity()){
        const size_t more=std::max<size_t>(16,list.size());
        if(more*sizeof(T)>remaining){cancel();return;}
        const auto before=list.capacity();
        list.reserve(before+more);
        const auto added=(list.capacity()-before)*sizeof(T);
        if(added>remaining){cancel();return;}
        remaining-=added;
      }
      list.push_back(value);
    }
   public:
    Builder(HatchReuse& store,const void* id,size_t limit):owner(store),key(id),remaining(0){
      if(limit>owner.used && owner.entries.size()<4096)
        remaining=std::min<size_t>(limit-owner.used,2*1024*1024);
    }
    void cancel(){remaining=0;mesh=Mesh{};}
    void face(Face f){add(mesh.faces,f);}
    void edge(Edge2 e){add(mesh.lines,e);}
    void finish(){
      if(!remaining || (!mesh.bytes()))return;
      const auto bytes=mesh.bytes();
      if(owner.entries.emplace(key,std::move(mesh)).second)owner.used+=bytes;
      remaining=0;
    }
  };
};
