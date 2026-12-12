#include "lazy_records.h"
#include "parallel_pages.h"
#include <algorithm>
#include <atomic>
#include <thread>
#include <vector>
#include <cstring>
#include "platform_log.h"
#include <stdexcept>
namespace {
// Same R2004 LZ77 grammar as the reader. No allocator, global logging,
// CAD state or bit-chain mutation is shared between workers.
bool decodePage(const unsigned char* src,size_t bytes,unsigned char* dst,size_t capacity,size_t& consumed){
 size_t in=0,out=0;
 auto read=[&]()->unsigned{if(in>=bytes)throw std::out_of_range("page input");return src[in++];};
 auto literalLength=[&](unsigned op)->size_t{
  size_t n=op&15;if(!n){unsigned b;while(!(b=read())){n+=255;if(n>capacity)throw std::out_of_range("literal");}n+=15+b;}return n+3;
 };
 auto matchLength=[&](unsigned op,unsigned mask)->size_t{
  size_t n=op&mask;if(!n){unsigned b;while(!(b=read())){n+=255;if(n>capacity)throw std::out_of_range("match");}n+=mask+b;}return n+2;
 };
 auto literals=[&](size_t n)->unsigned{
  if(n>bytes-in||n>capacity-out)throw std::out_of_range("literal bounds");
  memcpy(dst+out,src+in,n);in+=n;out+=n;return read();
 };
 try{
  unsigned op=read();
  if(!(op&0xf0))op=literals(literalLength(op));
  while(in<bytes&&out<capacity&&op!=0x11){
   size_t n=0,offset=0;
   if(op<0x10||op>=0x40){if(op<0x10)return false;n=(op>>4)-1;offset=(((op>>2)&3)|(read()<<2))+1;}
   else{
    unsigned mask=op<0x20?7:31;
    n=matchLength(op,mask);offset=op<0x20?((op&8)<<11):0;
    unsigned first=read(),second=read();
    offset|=(first>>2)|(second<<6);offset+=op<0x20?0x4000:1;op=first;
   }
   if(!offset||offset>out||n>capacity-out)return false;
   // Copies never overlap; later chunks read bytes emitted by earlier ones.
   size_t done=0;
   while(done<n){size_t chunk=std::min(offset,n-done);memcpy(dst+out+done,dst+out+done-offset,chunk);done+=chunk;}
   out+=n;
   size_t length=op&3;
   if(!length){op=read();if(!(op&0xf0))length=literalLength(op);}
   if(length){if(length>capacity-out)return false;op=literals(length);}
  }
  consumed=in;return true;
 }catch(const std::out_of_range&){return false;}
}
}
extern "C" int decompress_r2007(unsigned char*,unsigned,unsigned char*,unsigned,const unsigned char*);
extern "C" int cg_parallel_r2007(const unsigned char* source,size_t sourceSize,unsigned char* output,size_t outputSize,const CgPage2007* pages,size_t count){
 if(count<8||std::thread::hardware_concurrency()<2)return 0;
 std::vector<std::pair<size_t,size_t>> ranges;
 for(size_t i=0;i<count;i++){
  auto& p=pages[i];
  if(p.input>sourceSize||p.inputBytes>sourceSize-p.input||p.output>outputSize||p.uncompressed>outputSize-p.output||
     p.compressed>UINT32_MAX-258||p.uncompressed>UINT32_MAX||p.inputBytes>64*1024*1024)return 0;
  if(p.compressed==p.uncompressed&&p.encoding!=4){if(p.uncompressed>p.inputBytes)return 0;}
  else{size_t blocks=(((p.compressed+7)&~size_t(7))+250)/251;if(blocks*255>p.inputBytes)return 0;}
  ranges.emplace_back(p.output,p.output+p.uncompressed);
 }
 std::sort(ranges.begin(),ranges.end());
 for(size_t i=1;i<ranges.size();i++)if(ranges[i].first<ranges[i-1].second)return 0;
 std::atomic<size_t> next{0};std::atomic<bool> failed{false};
 auto work=[&](){
  try{
   std::vector<unsigned char> encoded;
   for(size_t i;(i=next.fetch_add(1,std::memory_order_relaxed))<count;){
    const auto& p=pages[i];auto dst=output+p.output;
    if(p.compressed==p.uncompressed&&p.encoding!=4){memcpy(dst,source+p.input,p.uncompressed);continue;}
    size_t blocks=(((p.compressed+7)&~size_t(7))+250)/251,bytes=blocks*251;
    encoded.resize(bytes+16);std::fill(encoded.begin()+bytes,encoded.end(),0);
    for(size_t block=0;block<blocks;block++)for(size_t j=0;j<251;j++)encoded[block*251+j]=source[p.input+block+j*blocks];
    if(p.compressed!=p.uncompressed){
     if(decompress_r2007(dst,p.uncompressed,encoded.data(),std::min<uint64_t>(bytes,p.compressed),dst+p.uncompressed))failed=true;
    }else if(p.uncompressed<=bytes)memcpy(dst,encoded.data(),p.uncompressed);
    else failed=true;
   }
  }catch(...){failed=true;}
 };
 // Both workers use normal heap scratch, never the owner's thread-local arena.
 std::thread a,b;
 try{a=std::thread(work);b=std::thread(work);}catch(...){failed=true;}
 if(a.joinable())a.join();if(b.joinable())b.join();
 if(failed){memset(output,0,outputSize);__android_log_print(ANDROID_LOG_INFO,"OpenCadCloudParallel","r2007 pages=%zu fallback=sequential",count);return 0;}
 __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudParallel","r2007 pages=%zu workers=2 bytes=%zu",count,outputSize);
 return 1;
}
// Only independent, bounded R2004-format compressed pages use workers.
// Object decode, handles and the arena remain on the owning thread.
extern "C" int cg_parallel_r2004(Bit_Chain* source,Dwg_Section_Info* info,Bit_Chain* output){
 if(info->compressed!=2||info->num_sections<8||std::thread::hardware_concurrency()<2)return 0;
 struct Page {size_t input,bytes,offset;Bit_Chain final{};int error=0;};
 std::vector<Page> pages;
 const size_t capacity=size_t(info->num_sections)*info->max_decomp_size;
 auto word=[](const unsigned char* p){return uint32_t(p[0])|(uint32_t(p[1])<<8)|(uint32_t(p[2])<<16)|(uint32_t(p[3])<<24);};
 for(unsigned i=0;i<info->num_sections;i++){
  if(!info->sections[i])return 0;
  size_t address=info->sections[i]->address;
  if(address>source->size||source->size-address<32)return 0;
  uint32_t h[8];for(int j=0;j<8;j++)h[j]=word(source->chain+address+j*4)^(0x4164536b^uint32_t(address));
  if(h[0]!=0x4163043b||h[2]>source->size-address-32||h[4]>capacity||info->max_decomp_size>capacity-h[4])return 0;
  pages.push_back({address+32,h[2],h[4]});
 }
 std::vector<size_t> offsets;for(auto& p:pages)offsets.push_back(p.offset);
 std::sort(offsets.begin(),offsets.end());
 for(size_t i=1;i<offsets.size();i++)if(offsets[i]<offsets[i-1]+info->max_decomp_size)return 0;
 std::atomic<size_t> next{0};
 auto work=[&](){
  for(size_t i;(i=next.fetch_add(1,std::memory_order_relaxed))<pages.size();){
   auto& p=pages[i];
   // A page-relative destination rejects cross-page back references safely.
   // Such files are retried by the untouched sequential decoder.
   size_t consumed=0;
   p.error=!decodePage(source->chain+p.input,p.bytes,output->chain+p.offset,info->max_decomp_size,consumed);
   p.final.byte=p.input+consumed;p.final.bit=0;
  }
 };
 std::thread worker;
 try{worker=std::thread(work);}catch(...){return 0;}
 work();worker.join();
 for(auto& p:pages)if(p.error){
  memset(output->chain,0,capacity);
  __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudParallel","pages=%zu fallback=sequential",pages.size());
  return 0;
 }
 source->byte=pages.back().final.byte;source->bit=pages.back().final.bit;
 output->size=info->size;
 __android_log_print(ANDROID_LOG_INFO,"OpenCadCloudParallel","pages=%zu workers=2 bytes=%zu",pages.size(),capacity);
 return 1;
}
