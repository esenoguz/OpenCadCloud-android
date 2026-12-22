#include "lazy_records.h"
#include "source_archive_view.h"
#include <deque>
#include <memory>
#include <vector>
#include <cstdint>
#include <limits>
#ifndef CG_STREAM_READER
#define CG_STREAM_READER 1
#endif
extern "C" int dwg_decode_eed(Bit_Chain*,Dwg_Object_Object*);
namespace {
struct Index {uint32_t eed=0,unknown=0;};
struct Source {unsigned char* base;size_t bytes;};
// Deferred records are sparse, and object ids can be far apart. Do not
// allocate an Index for every intervening DWG entity. Reads never allocate.
constexpr unsigned perPage = 64;
struct IndexPage { Index entries[perPage]; };
thread_local std::vector<std::unique_ptr<IndexPage>> recordIndex;
Index* lookup(unsigned id) {
  const auto page = id / perPage;
  if (page >= recordIndex.size() || !recordIndex[page]) return nullptr;
  return &recordIndex[page]->entries[id % perPage];
}
thread_local std::deque<Bit_Chain> eeds,unknowns;
thread_local std::vector<Source> sources;
thread_local bool replay=false;
thread_local size_t retained=0;
bool covered(const Bit_Chain& dat){
 auto begin=reinterpret_cast<uintptr_t>(dat.chain);
 if(dat.size>UINTPTR_MAX-begin)return false;
 for(auto s:sources){auto base=reinterpret_cast<uintptr_t>(s.base);if(begin>=base&&begin+dat.size<=base+s.bytes)return true;}
 return false;
}
Index& slot(unsigned id) {
  const auto page = id / perPage;
  if (recordIndex.size() <= page) recordIndex.resize(page + 1);
  if (!recordIndex[page]) recordIndex[page] = std::make_unique<IndexPage>();
  return recordIndex[page]->entries[id % perPage];
}
}
extern "C" void cg_lazy_reset(){cg_archive_reset();decltype(recordIndex)().swap(recordIndex);eeds.clear();unknowns.clear();sources.clear();retained=0;replay=false;}
extern "C" void cg_lazy_register_stream(unsigned char* p,size_t n){if(CG_STREAM_READER && p&&n)sources.push_back({p,n});}
extern "C" int cg_lazy_pin_stream(void* p){
 if(!CG_STREAM_READER || (eeds.empty()&&unknowns.empty()))return 0;
 if(cg_archive_release(p))return 0;
 for(auto s:sources)if(s.base==p)return 1;return 0;
}
extern "C" int cg_lazy_defer_eed(Bit_Chain* dat,Dwg_Object_Object* obj){
 if(!CG_STREAM_READER||replay||!obj||!obj->dwg||dat->from_version<R_2007||!covered(*dat))return 0;
 auto& parent=obj->dwg->object[obj->objid];
 // This field controls how MLEADERSTYLE is decoded; resolve eagerly.
 if(parent.fixedtype==DWG_TYPE_MLEADERSTYLE)return 0;
 Bit_Chain probe=*dat;size_t packets=0,bytes=0;
 // Bounds are checked on a copy. Malformed/unrecognized packets fall back
 // to the original decoder without changing the caller's state.
 for(;;){
  size_t at=bit_position(&probe);
  if(at+2>probe.size*8)return 0;
  auto size=bit_read_BS(&probe);
  if(!size)break;
  if(size>parent.size||bit_position(&probe)<=at)return 0;
  Dwg_Handle handle{};
  if(bit_read_H(&probe,&handle))return 0;
  size_t payload=bit_position(&probe);
  if(payload>probe.size*8||size>(probe.size*8-payload)/8)return 0;
  bit_advance_position(&probe,size_t(size)*8);
  ++packets;bytes+=size;
 }
 if(!packets){*dat=probe;return 1;}
 auto& entry=slot(obj->objid);
 if(entry.eed)return 0; // repeated speculative decode: use safe eager path
 eeds.push_back(*dat);entry.eed=static_cast<uint32_t>(eeds.size());
 retained+=bytes;obj->num_eed=0;obj->eed=nullptr;
 *dat=probe;return 1;
}
extern "C" int cg_lazy_defer_unknown(Bit_Chain* dat,Dwg_Object* obj,size_t bits){
 if(!CG_STREAM_READER||replay||!covered(*dat)||obj->fixedtype!=DWG_TYPE_UNKNOWN_OBJ)return 0;
 auto pos=bit_position(dat);
 if(pos>dat->size*8||bits>dat->size*8-pos)return 0;
 auto& entry=slot(obj->index);
 if(entry.unknown)return 0;
 unknowns.push_back(*dat);entry.unknown=static_cast<uint32_t>(unknowns.size());
 retained+=(bits+7)/8;
 obj->unknown_bits=nullptr;return 1;
}
extern "C" int cg_lazy_materialize_eed(Dwg_Object_Object* obj){
 auto* entry=obj?lookup(obj->objid):nullptr;if(!entry)return 0;
 auto id=entry->eed;if(!id)return 0;
 Bit_Chain dat=eeds[id-1];std::vector<unsigned char> scratch;
 if(!cg_archive_read(dat,scratch))return DWG_ERR_INVALIDDWG;
 entry->eed=0;
 bool previous=replay;replay=true;
 int result=dwg_decode_eed(&dat,obj);replay=previous;
 return result;
}
extern "C" int cg_lazy_materialize_unknown(Dwg_Object* obj){
 auto* entry=obj?lookup(obj->index):nullptr;if(!entry)return 0;
 auto id=entry->unknown;if(!id)return 0;
 Bit_Chain dat=unknowns[id-1];
 std::vector<unsigned char> scratch;if(!cg_archive_read(dat,scratch))return DWG_ERR_INVALIDDWG;
 auto bytes=bit_read_bits(&dat,obj->num_unknown_bits);
 if(!bytes)return DWG_ERR_OUTOFMEM;
 obj->unknown_bits=bytes;entry->unknown=0;return 0;
}
extern "C" size_t cg_lazy_eed_count(){return eeds.size();}
extern "C" size_t cg_lazy_unknown_count(){return unknowns.size();}
extern "C" size_t cg_lazy_source_bytes(){return retained;}

bool cg_lazy_unknown_descriptor(Dwg_Object* obj,std::vector<uint64_t>& out){
 if(!obj||obj->fixedtype!=DWG_TYPE_UNKNOWN_OBJ||obj->num_unknown_rest)return false;
 auto* entry=lookup(obj->index);if(!entry)return false;
 auto id=entry->unknown;
 return id&&cg_archive_descriptor(unknowns[id-1],obj->num_unknown_bits,out);
}
bool cg_lazy_unknown_slice(Dwg_Object* obj,Bit_Chain& out,std::vector<unsigned char>& scratch){
 if(!obj||obj->fixedtype!=DWG_TYPE_UNKNOWN_OBJ||obj->num_unknown_rest)return false;
 auto* entry=lookup(obj->index);if(!entry)return false;
 auto id=entry->unknown;if(!id)return false;
 out=unknowns[id-1];return cg_archive_read(out,scratch);
}
