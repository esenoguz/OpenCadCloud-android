#pragma once
#include <algorithm>
#include <array>
#include <cstddef>
#include <map>
#include <memory>
#include <new>
#include <vector>

// Per-decode cache. A span keeps both endpoints, including discontinuities
// at repeated knots. No world transform, style or placement state is stored.
class NestedSpline {
 public:
  struct Point { double x,y; };
  using Span=std::array<Point,33>;
  struct Samples {
    std::unique_ptr<Span[]> spans;
    size_t count=0;
  };
 private:
  // Direct-mapped admission hints. A collision only delays caching, never
  // changes the lookup key or returns geometry from a different object.
  std::array<unsigned,4096> recent{};
  std::map<const void*,Samples> meshes;
  size_t used=0;
 public:
  size_t hits=0, reusedSegments=0;
  size_t bytes()const{return used;}
  bool repeated(unsigned index){
    auto& slot=recent[index%recent.size()];
    if(slot==index+1u)return true;
    slot=index+1u;
    return false;
  }
  void clear(){meshes.clear();used=0;recent.fill(0);}
  const Samples* find(const void* key){
    auto found=meshes.find(key);
    if(found==meshes.end())return nullptr;
    ++hits;
    reusedSegments+=found->second.count*32;
    return &found->second;
  }
  template<class Sample>
  const Samples* prepare(const void* key,size_t budget,size_t first,size_t end,
                         const std::vector<double>& knots,Sample sample){
    if(used>=budget || meshes.size()>=2048 || first>=end || end>=knots.size())return nullptr;
    const size_t available=std::min<size_t>(budget-used,512*1024);
    size_t n=0;
    for(size_t j=first;j<end;++j)if(knots[j+1]>knots[j])++n;
    if(!n || n>available/sizeof(Span))return nullptr;
    Samples result;
    result.spans.reset(new(std::nothrow) Span[n]);
    if(!result.spans)return nullptr;
    for(size_t j=first;j<end;++j){
      if(!(knots[j+1]>knots[j]))continue;
      auto& span=result.spans[result.count++];
      for(int i=0;i<=32;++i){
        auto p=sample(j,i);
        span[i]={p.x,p.y};
      }
    }
    try{
      auto entry=meshes.emplace(key,std::move(result));
      if(entry.second)used+=n*sizeof(Span);
      return &entry.first->second;
    }catch(const std::bad_alloc&){return nullptr;}
  }
};
