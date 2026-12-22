#include "reader_paging.h"
#include "lazy_records.h"
#include "dwg_arena.h"
#include <sys/mman.h>
#include <unistd.h>
#include <cstdlib>
#include <string>
#include <vector>
#include <cerrno>
// Decoder process is single-threaded. Only the transient decompressed object
// stream is paged; decoded CAD objects and original DWGs are never changed.
static std::string tempPath;
static unsigned char* mapped=nullptr;
static size_t mappedSize=0,totalPaged=0;
extern "C" void cg_reader_paging_path(const char* path){tempPath=std::string(path)+".objects-XXXXXX";totalPaged=0;}
extern "C" size_t cg_paged_bytes(){return totalPaged;}
extern "C" unsigned char* cg_page_objects(unsigned char* data,size_t size){
 if(cg_arena_owns(data)){totalPaged+=size;cg_lazy_register_stream(data,size);return data;}
 if(!data||size<32*1024*1024||tempPath.empty()||mapped)return data;
 std::vector<char> path(tempPath.begin(),tempPath.end());path.push_back(0);
 int fd=mkstemp(path.data());if(fd<0)return data;unlink(path.data());
 size_t offset=0;while(offset<size){ssize_t n=write(fd,data+offset,std::min<size_t>(size-offset,1024*1024));if(n<0&&errno==EINTR)continue;if(n<=0){close(fd);return data;}offset+=n;}
 void* memory=mmap(nullptr,size,PROT_READ|PROT_WRITE,MAP_SHARED,fd,0);close(fd);
 if(memory==MAP_FAILED)return data;
 cg_free(data);mapped=static_cast<unsigned char*>(memory);mappedSize=size;totalPaged+=size;
 return mapped;
}
extern "C" void cg_cool_objects(unsigned char* data){cg_arena_cool();if(data==mapped&&mapped)madvise(mapped,mappedSize,MADV_DONTNEED);}
extern "C" void cg_free_objects(void* data){if(cg_lazy_pin_stream(data))return;if(data==mapped&&mapped){munmap(mapped,mappedSize);mapped=nullptr;mappedSize=0;}else cg_free(data);}
