#include "source_archive_view.h"
#include <unistd.h>
#include <fcntl.h>
#include <algorithm>
#include <cstring>
#include <cerrno>
#include "platform_log.h"
extern "C" int decompress_r2007(unsigned char*,unsigned,unsigned char*,unsigned,const unsigned char*);
namespace {
thread_local int input=-1;
thread_local uintptr_t origin=0;
thread_local size_t bytes=0;
thread_local bool released=false;
thread_local std::vector<CgPage2007> pages;
struct Cached {size_t index=SIZE_MAX;std::vector<unsigned char> data;};
thread_local Cached cache[4];
thread_local unsigned cursor=0;
bool readAt(void* memory,size_t size,size_t offset){
 for(size_t at=0;at<size;){ssize_t n=pread(input,static_cast<char*>(memory)+at,size-at,offset+at);
  if(n<0&&errno==EINTR)continue;if(n<=0)return false;at+=size_t(n);}
 return true;
}
const std::vector<unsigned char>* page(size_t id){
 for(auto& c:cache)if(c.index==id)return &c.data;
 auto& p=pages[id];auto& c=cache[cursor++%4];c.index=SIZE_MAX;c.data.assign(p.uncompressed,0);
 if(p.compressed==p.uncompressed&&p.encoding!=4){if(!readAt(c.data.data(),p.uncompressed,p.input))return nullptr;}
 else{
  size_t blocks=(((p.compressed+7)&~size_t(7))+250)/251,encodedBytes=blocks*251;
  std::vector<unsigned char> disk(p.inputBytes),encoded(encodedBytes+16,0);
  if(blocks*255>disk.size())return nullptr;
  if(!readAt(disk.data(),disk.size(),p.input))return nullptr;
  for(size_t b=0;b<blocks;b++)for(size_t j=0;j<251;j++)encoded[b*251+j]=disk[b+j*blocks];
  if(p.compressed!=p.uncompressed){
   if(decompress_r2007(c.data.data(),p.uncompressed,encoded.data(),std::min<uint64_t>(encodedBytes,p.compressed),c.data.data()+c.data.size()))return nullptr;
  }else{if(p.uncompressed>encodedBytes)return nullptr;memcpy(c.data.data(),encoded.data(),p.uncompressed);}
 }
 c.index=id;return &c.data;
}
}
extern "C" void cg_archive_reset(){
 if(input>=0)close(input);input=-1;origin=0;bytes=0;released=false;
 std::vector<CgPage2007>().swap(pages);for(auto& c:cache){c.index=SIZE_MAX;std::vector<unsigned char>().swap(c.data);}cursor=0;
}
extern "C" void cg_archive_input(const char* path){cg_archive_reset();input=open(path,O_RDONLY|O_CLOEXEC);}
extern "C" void cg_archive_register(unsigned char* base,size_t size,const CgPage2007* records,size_t count){
 if(input<0||!CG_STREAM_READER)return;
 // Successful page decode already validated non-overlap and every source range.
 // Keep the replay cache bounded even for unusual but valid page sizes.
 for(size_t i=0;i<count;i++)if(records[i].uncompressed>1024*1024||records[i].inputBytes>4*1024*1024)return;
 try{
  pages.assign(records,records+count);
  std::sort(pages.begin(),pages.end(),[](auto& a,auto& b){return a.output<b.output;});
  origin=reinterpret_cast<uintptr_t>(base);bytes=size;released=false;
 }catch(...){pages.clear();origin=0;bytes=0;}
}
extern "C" int cg_archive_release(void* p){
 if(!origin||released||reinterpret_cast<uintptr_t>(p)!=origin)return 0;
 released=true;
 __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudParallel","sourceReleasedBytes=%zu replayPages=%zu",bytes,pages.size());
 return 1;
}
bool cg_archive_read(Bit_Chain& data,std::vector<unsigned char>& scratch){
 if(!released)return true;
 auto address=reinterpret_cast<uintptr_t>(data.chain);
 if(address<origin||address-origin>bytes)return true;
 if(data.size>bytes-(address-origin))return false;
 size_t begin=address-origin,end=begin+data.size;
 try{
  scratch.assign(data.size,0);
  auto it=std::upper_bound(pages.begin(),pages.end(),begin,[](size_t p,auto& item){return p<item.output;});
  if(it!=pages.begin())--it;
  for(;it!=pages.end()&&it->output<end;++it){
   size_t a=std::max<uint64_t>(begin,it->output),b=std::min<uint64_t>(end,it->output+it->uncompressed);
   if(b<=a)continue;
   auto contents=page(size_t(it-pages.begin()));if(!contents)return false;
   memcpy(scratch.data()+a-begin,contents->data()+a-it->output,b-a);
  }
  data.chain=scratch.data();return true;
 }catch(...){return false;}
}

// Export the mobile reader's retained page locations, not decoded opaque data.
// The web worker replays only records requested by its CAD adapters.
bool cg_archive_descriptor(const Bit_Chain& data,size_t bits,std::vector<uint64_t>& out){
 if(!origin||input<0||pages.empty()||data.bit>7)return false;
 auto address=reinterpret_cast<uintptr_t>(data.chain);
 if(address<origin||address-origin>bytes||data.size>bytes-(address-origin))return false;
 if(data.byte>data.size)return false;
 auto available=uint64_t(data.size-data.byte)*8;
 if(data.bit>available||bits>available-data.bit)return false;
 uint64_t begin=address-origin+data.byte,count=(uint64_t(data.bit)+bits+7)/8,end=begin+count;
 if(end<begin||end>bytes)return false;
 out={0x43475031,begin,uint64_t(data.bit),bits,0};uint64_t covered=begin;
 auto it=std::upper_bound(pages.begin(),pages.end(),begin,[](size_t p,auto& item){return p<item.output;});
 if(it!=pages.begin())--it;
 for(;it!=pages.end()&&it->output<end;++it){
  auto a=std::max(begin,it->output),b=std::min(end,it->output+it->uncompressed);
  if(b<=a)continue;if(a!=covered){out.clear();return false;}covered=b;
  // The original five-word replay descriptor has no encoding field. Retain
  // raw RS payloads through the existing bounded decoded-slice spool instead.
  if(it->encoding==4 && it->compressed==it->uncompressed){out.clear();return false;}
  out.insert(out.end(),{it->input,it->inputBytes,it->output,it->compressed,it->uncompressed});++out[4];
 }
 if(covered!=end){out.clear();return false;}return true;
}
