#include "lazy_records.h"
#include "dwg_arena.h"
#include "platform_log.h"
#include <thread>
#include <vector>
#include <atomic>
#include <chrono>
extern "C" Dwg_Object* dwg_resolve_handle_silent(const Dwg_Data*,BITCODE_RLL);
extern "C" int cg_parallel_refs(Dwg_Data* dwg){
 if(dwg->num_object_refs<16384||std::thread::hardware_concurrency()<2)return 0;
 auto start=std::chrono::steady_clock::now();
 try{
  // Workers only read the immutable handle map. Commit reference pointers on
  // the owner thread, so even aliased entries cannot cause concurrent writes.
  std::vector<Dwg_Object*> resolved(std::min<size_t>(131072,dwg->num_object_refs));
  for(size_t first=0;first<dwg->num_object_refs;first+=resolved.size()){
   size_t count=std::min(resolved.size(),size_t(dwg->num_object_refs)-first);
   std::atomic<size_t> next{0};
   auto work=[&](){
    for(size_t base;(base=next.fetch_add(4096,std::memory_order_relaxed))<count;){
     size_t end=std::min(base+4096,count);
     for(size_t i=base;i<end;i++){auto ref=dwg->object_ref[first+i];if(ref->handleref.code)resolved[i]=dwg_resolve_handle_silent(dwg,ref->absolute_ref);}
    }
   };
   std::thread worker(work);work();worker.join();
   for(size_t i=0;i<count;i++)if(dwg->object_ref[first+i]->handleref.code)dwg->object_ref[first+i]->obj=resolved[i];
   // Reclaim only with workers joined: anonymous arena mappings may be replaced.
   cg_arena_cool();
  }
  dwg->dirty_refs=0;
  __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudParallel","refs=%u ms=%lld",dwg->num_object_refs,
   (long long)std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now()-start).count());
  return 1;
 }catch(...){return 0;}
}
// Count bounded handle pairs without changing the actual handle reader.
// Bad or unusual pages retain its existing incremental allocation path.
#ifdef __ANDROID__
extern "C" void cg_hash_direct(struct _inthash*,uint64_t);
#endif
extern "C" void cg_reserve_objects(Dwg_Data* dwg,const Bit_Chain* handles){
 if(dwg->object||dwg->num_objects||handles->bit)return;
 size_t at=handles->byte,count=0;
 auto variable=[&](size_t end,int max){
  for(int i=0;i<max;i++){if(at>=end)return false;if(!(handles->chain[at++]&128))return true;}return false;
 };
 while(at<handles->size){
  const size_t start=at;
  if(handles->size-at<2)return;
  size_t size=(size_t(handles->chain[at])<<8)|handles->chain[at+1];at+=2;
  if(size<2||size>2050||size>handles->size-start||handles->size-start-size<2)return;
  const size_t end=start+size;
  while(at<end){if(!variable(end,8)||!variable(end,5))return;if(++count>UINT32_MAX)return;}
  at=end+2;
  if(size==2)break;
 }
 if(count<1024||count>SIZE_MAX/sizeof(Dwg_Object))return;
 auto objects=static_cast<Dwg_Object*>(cg_calloc(count,sizeof(Dwg_Object)));
 if(!objects)return;
#ifdef __ANDROID__
 cg_hash_direct(dwg->object_map,count);
#endif
 dwg->object=objects;dwg->num_alloced_objects=count;dwg->dirty_refs=0;
 __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudParallel","reservedObjects=%zu bytes=%zu",count,count*sizeof(Dwg_Object));
}
