#include "dwg_arena.h"
#include "arena_length.h"
#include "lazy_records.h"
#include <sys/mman.h>
#include <unistd.h>
#include <fcntl.h>
#include <algorithm>
#include <limits>
#include <string>
#include <vector>
#include <cstddef>
#include <cstdio>
#include <linux/falloc.h>
#include <map>
#include <atomic>
#include <cerrno>
#include <stdexcept>
#ifdef __ANDROID__
#include <android/log.h>
#endif
namespace {
constexpr size_t CHUNK=8*1024*1024;
struct Segment {unsigned char* base;size_t bytes,used,offset;bool anonymous;};
struct alignas(max_align_t) Header {size_t size,capacity;};
thread_local std::vector<Segment> segments;
thread_local std::vector<std::pair<uintptr_t,uintptr_t>> ranges;
thread_local int fd=-1;
thread_local size_t allocated=0;
thread_local size_t requested=0;
thread_local size_t smallCurrent=SIZE_MAX;
thread_local size_t reclaimCursor=0;
std::atomic<size_t> residentLimit{512*1024*1024};
thread_local bool ramFirst=false;
thread_local size_t spilled=0;
thread_local std::map<size_t,std::vector<void*>> reusable;
// Reference resolution touches millions of fixed-size records in order.
// Give them dedicated arena slabs, sharing one allocation header per slab.
// Slabs use the same backing, pressure checks and lifetime as all other data.
struct HandlePool {
  size_t calls = 0, stride = 0, remaining = 0;
  unsigned char* next = nullptr;
  void* released = nullptr;
  std::vector<uintptr_t> starts;
  static constexpr size_t slab = 2 * 1024 * 1024;

  bool contains(const void* p) const {
    if (starts.empty()) return false;
    const auto address = reinterpret_cast<uintptr_t>(p);
    auto it = std::upper_bound(starts.begin(), starts.end(), address);
    return it != starts.begin() && address - *--it < slab;
  }
};
thread_local HandlePool handles;
bool owner(const void* p){auto v=reinterpret_cast<uintptr_t>(p);auto it=std::upper_bound(ranges.begin(),ranges.end(),std::make_pair(v,UINTPTR_MAX));if(it==ranges.begin())return false;--it;return v>=it->first+sizeof(Header)&&v<it->second;}
}
extern "C" int cg_arena_begin(const char* path){
 cg_arena_end();std::string name=std::string(path)+".arena-XXXXXX";std::vector<char> text(name.begin(),name.end());text.push_back(0);
 fd=mkstemp(text.data());if(fd<0)return 0;unlink(text.data());return 1;
}
extern "C" void cg_arena_end(){cg_lazy_reset();handles = {};reusable.clear();for(auto& s:segments)if(s.base)munmap(s.base,s.bytes);segments.clear();ranges.clear();if(fd>=0)close(fd);fd=-1;allocated=0;requested=0;spilled=0;smallCurrent=SIZE_MAX;reclaimCursor=0;}
extern "C" size_t cg_arena_bytes(){return allocated;}
extern "C" size_t cg_arena_requested(){return requested;}
extern "C" void cg_arena_limit(size_t bytes){residentLimit=std::max<size_t>(64*1024*1024,bytes);}
extern "C" void cg_arena_ram_first(int enabled){ramFirst=enabled!=0;}
extern "C" size_t cg_arena_spilled(){return spilled;}
extern "C" int cg_arena_owns(const void* p){return p&&owner(p);}
namespace {
size_t residentBytes(){
 if(ramFirst){
  // Anonymous memory can be swapped by Android before RSS reaches our target.
  // Count it too, so the decoder spills instead of accumulating hidden zRAM.
  FILE* status=fopen("/proc/self/status","r");if(!status)return 0;
  char line[256];size_t bytes=0,kb;
  while(fgets(line,sizeof(line),status))if(sscanf(line,"VmRSS: %zu kB",&kb)==1||sscanf(line,"VmSwap: %zu kB",&kb)==1)bytes+=kb*1024;
  fclose(status);return bytes;
 }
 int stat=open("/proc/self/statm",O_RDONLY);char text[128]{};
 ssize_t n=stat<0?-1:read(stat,text,sizeof(text)-1);if(stat>=0)close(stat);
 if(n<=0)return 0;
 char* end=nullptr;strtoull(text,&end,10);
 static const size_t pageSize=size_t(sysconf(_SC_PAGESIZE));
 return strtoull(end,nullptr,10)*pageSize;
}
// Preserve addresses (the reader stores raw pointers). Write all bytes before
// replacing an anonymous mapping. Never discard anonymous pages with DONTNEED.
void backWithFile(Segment& s){
 if(!s.anonymous)return;
 if(fallocate(fd,0,s.offset,s.bytes))throw std::runtime_error("Reader spill storage unavailable");
 // Bounded windows avoid retaining a second multi-GB copy in the page cache
 // while spilling a large anonymous reader buffer.
 for(size_t start=0;start<s.bytes;start+=CHUNK){
  const size_t length=std::min(CHUNK,s.bytes-start);
  for(size_t at=0;at<length;){
   ssize_t n=pwrite(fd,s.base+start+at,length-at,s.offset+start+at);
   if(n<0&&errno==EINTR)continue;
   if(n<=0)throw std::runtime_error("Reader spill write failed");
   at+=size_t(n);
  }
  void* mapped=mmap(s.base+start,length,PROT_READ|PROT_WRITE,MAP_SHARED|MAP_FIXED,fd,s.offset+start);
  if(mapped==MAP_FAILED)throw std::runtime_error("Reader spill mapping failed");
  madvise(mapped,length,MADV_DONTNEED);
 }
 s.anonymous=false;spilled+=s.bytes;
}
}
extern "C" void cg_arena_cool(){
 const size_t limit=residentLimit.load(std::memory_order_relaxed);
 size_t resident=residentBytes();if(resident&&resident<limit)return;
 const size_t target=limit-limit/8;
 // Reclaim completed small slabs first. Evicting every allocation also evicts
 // the active object stream/hash/vector, causing repeated faults while reading.
 // Stop as soon as the actual process RSS has enough headroom; MAP_SHARED keeps
 // every byte in the private file. A cursor avoids repeatedly scanning cold slabs.
 const size_t count=segments.size();
 for(size_t visited=0;visited<count;visited++){
  size_t index=(reclaimCursor++)%count;auto& s=segments[index];
  if(!s.base||index==smallCurrent||s.bytes>CHUNK)continue;
  backWithFile(s);
  madvise(s.base,s.bytes,MADV_DONTNEED);
  resident=residentBytes();if(resident&&resident<=target)return;
 }
 // If large reader buffers alone exceed the budget, cool bounded ranges rather
 // than dropping every buffer. This is also the fallback before small slabs exist.
 constexpr size_t window=8*1024*1024;
 for(auto& s:segments){
  if(!s.base||s.bytes<=CHUNK)continue;
  backWithFile(s);
  for(size_t at=0;at<s.bytes;at+=window){
   madvise(s.base+at,std::min(window,s.bytes-at),MADV_DONTNEED);
   resident=residentBytes();if(resident&&resident<=target)return;
  }
 }
}
static void* allocate(size_t n,bool growing,bool zero=false){
 if(fd<0)return zero ? calloc(1,n) : malloc(n);
#ifdef __ANDROID__
 if(n>=16*1024*1024){size_t live=0,used=0;for(auto& s:segments)if(s.base){live+=s.bytes;used+=s.used;}__android_log_print(ANDROID_LOG_INFO,"OpenCadCloudArena","requestMb=%zu liveMb=%zu usedMb=%zu logicalMb=%zu",n/1048576,live/1048576,used/1048576,allocated/1048576);}
#endif
 if(n>SIZE_MAX-sizeof(Header)-alignof(max_align_t))return nullptr;
 size_t capacity=std::max<size_t>(n,1);
 // Reader reference vectors grow by fixed increments. Reserve geometric capacity
 // so those reallocations do not retain quadratic amounts of working storage.
 if(growing&&capacity>=65536){capacity=65536;while(capacity<n){if(capacity>SIZE_MAX/2)return nullptr;capacity*=2;}}
 if(capacity>SIZE_MAX-sizeof(Header)-alignof(max_align_t))return nullptr;
 capacity=(capacity+alignof(max_align_t)-1)&~(alignof(max_align_t)-1);
 if(capacity<1024*1024){auto found=reusable.lower_bound(capacity);if(found!=reusable.end()){
  auto p=found->second.back();found->second.pop_back();if(found->second.empty())reusable.erase(found);
  auto h=static_cast<Header*>(p)-1;
  // A released variable-size reader buffer is also useful for smaller objects.
  // Split its aligned payload instead of leaving large unusable free pools.
  if(h->capacity>=capacity+sizeof(Header)+alignof(max_align_t)){
   auto tail=reinterpret_cast<Header*>(static_cast<unsigned char*>(p)+capacity);
   tail->size=0;tail->capacity=h->capacity-capacity-sizeof(Header);
   reusable[tail->capacity].push_back(tail+1);h->capacity=capacity;
  }
    h->size=n;requested+=n;
  // Only recycled payloads can contain previous data. Fresh bump allocations
  // occupy untouched bytes in anonymous pages or newly extended file ranges.
  return zero ? memset(p,0,n) : p;
 }}
 size_t bytes=(capacity+sizeof(Header)+alignof(max_align_t)-1)&~(alignof(max_align_t)-1);
 const bool dedicated=capacity>=1024*1024;
 size_t index=smallCurrent;
 if(dedicated||index>=segments.size()||!segments[index].base||segments[index].bytes-segments[index].used<bytes){
  // Every subsequent file mapping must start on a device page boundary.
  static const long page = sysconf(_SC_PAGESIZE);
  if (page <= 0 || CHUNK % page) return nullptr;
  const size_t length = occ::arenaLength(dedicated ? bytes : std::max(CHUNK, bytes), page);
  if (!length || length > INT64_MAX) return nullptr;
  if(allocated>size_t(INT64_MAX)-length||ftruncate(fd,allocated+length))return nullptr;
  // Don't first create a huge anonymous buffer that already cannot fit and
  // immediately copy it to disk. New allocations overflow directly to backing.
  const size_t limit=residentLimit.load(std::memory_order_relaxed);
  const bool anonymous=ramFirst&&length<limit&&residentBytes()<limit-length;
  if(!anonymous&&fallocate(fd,0,allocated,length))return nullptr;
  void* p=mmap(nullptr,length,PROT_READ|PROT_WRITE,anonymous?(MAP_PRIVATE|MAP_ANONYMOUS):MAP_SHARED,anonymous?-1:fd,anonymous?0:allocated);if(p==MAP_FAILED)return nullptr;
  segments.push_back({static_cast<unsigned char*>(p),length,0,allocated,anonymous});auto address=reinterpret_cast<uintptr_t>(p);ranges.insert(std::lower_bound(ranges.begin(),ranges.end(),std::make_pair(address,address+length)),{address,address+length});allocated+=length;cg_arena_cool();
  index=segments.size()-1;if(!dedicated)smallCurrent=index;
 }
 auto& s=segments[index];auto h=reinterpret_cast<Header*>(s.base+s.used);h->size=n;h->capacity=capacity;s.used=dedicated?s.bytes:s.used+bytes;requested+=n;return h+1;
}
extern "C" void* cg_new_handle(size_t size) {
  auto& pool = handles;
  if (fd < 0 || ++pool.calls < 8192 || size < sizeof(void*) ||
      size > HandlePool::slab || (pool.stride && pool.stride != size))
    return cg_calloc(1, size);
  pool.stride = size;
  if (pool.released) {
    void* p = pool.released;
    memcpy(&pool.released, p, sizeof(void*));
    return memset(p, 0, size);
  }
  if (pool.remaining < size) {
    auto* block = static_cast<unsigned char*>(allocate(HandlePool::slab, false));
    if (!block) return cg_calloc(1, size);
    const auto address = reinterpret_cast<uintptr_t>(block);
    pool.starts.insert(std::lower_bound(pool.starts.begin(), pool.starts.end(), address), address);
    pool.next = block;
    pool.remaining = HandlePool::slab;
  }
  // Fresh dedicated anonymous or newly extended file mappings are zeroed.
  auto* p = pool.next;
  pool.next += size;
  pool.remaining -= size;
  return p;
}
extern "C" void* cg_malloc(size_t n){return allocate(n,false);}
extern "C" void* cg_calloc(size_t n,size_t size){if(size&&n>SIZE_MAX/size)return nullptr;return allocate(n*size,false,true);}
extern "C" char* cg_strdup(const char* text){size_t n=strlen(text)+1;auto p=static_cast<char*>(cg_malloc(n));if(p)memcpy(p,text,n);return p;}
extern "C" void cg_free(void* p){if(!p)return;
 if(handles.contains(p)){
   memcpy(p, &handles.released, sizeof(void*));
   handles.released = p;
   return;
 }
 if(owner(p)){
 auto h=static_cast<Header*>(p)-1;
 requested-=h->size;
 if(h->capacity>=1024*1024){for(auto& s:segments)if(s.base==reinterpret_cast<unsigned char*>(h)){
  auto address=reinterpret_cast<uintptr_t>(s.base);ranges.erase(std::lower_bound(ranges.begin(),ranges.end(),std::make_pair(address,uintptr_t(0))));munmap(s.base,s.bytes);s.base=nullptr;if(!s.anonymous)fallocate(fd,FALLOC_FL_PUNCH_HOLE|FALLOC_FL_KEEP_SIZE,s.offset,s.bytes);break;
 }}
 else {h->size=0;reusable[h->capacity].push_back(p);}
 static thread_local unsigned frees=0;if((++frees&4095)==0)cg_arena_cool();return;}free(p);}
extern "C" void* cg_realloc(void* p,size_t n){
 if(!p)return cg_malloc(n);if(!n){cg_free(p);return nullptr;}
 if(handles.contains(p)){
   if(n == handles.stride) return p;
   void* copy = cg_malloc(n);
   if(copy){
     memcpy(copy, p, std::min(n, handles.stride));
     cg_free(p);
   }
   return copy;
 }
 if(!owner(p))return realloc(p,n);
 auto h=static_cast<Header*>(p)-1;
 // EED strings are initially decoded into a packet-sized buffer, then shrunk.
 // Keeping the original capacity for those fields multiplies retained storage.
 const bool shrink=h->capacity>=128&&n<=h->capacity/2;
 if(n<=h->capacity&&!shrink){requested=requested-h->size+n;h->size=n;return p;}
 const size_t oldSize=std::min(h->size,n);auto next=allocate(n,n>h->capacity);
 // Slab creation and periodic frees already enforce the resident budget.
 // Small reallocations must not open/read /proc for each EED field. Large
 // copies still check pressure every 16 MiB, after touching those pages.
 if(next)for(size_t at=0;at<oldSize;at+=1024*1024){memcpy(static_cast<char*>(next)+at,static_cast<char*>(p)+at,std::min<size_t>(1024*1024,oldSize-at));if(((at+1024*1024)&((16*1024*1024)-1))==0)cg_arena_cool();}
 if(next)cg_free(p);return next;
}
