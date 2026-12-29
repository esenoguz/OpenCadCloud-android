#pragma once
#include <cstdint>
#include <cstring>
#include <stdexcept>
#include "cad_projection.h"
struct ProxyError:std::runtime_error{using std::runtime_error::runtime_error;};
// Proxy records use little-endian size/type headers, including their eight bytes.
struct ProxyReader {
 const unsigned char* data;size_t size,pos=0;
 template<class T>T read(){if(pos>size||sizeof(T)>size-pos)throw ProxyError("Truncated proxy record");T value;std::memcpy(&value,data+pos,sizeof(T));pos+=sizeof(T);return value;}
 CadVector vertex(){return {read<double>(),read<double>(),read<double>()};}
};
// AEC objects can contain saved graphics without the zombie/proxy flag.
// Admit only a complete framed packet; arbitrary preview bytes are not geometry.
inline bool hasSavedGraphics(const unsigned char* data,size_t size){
 if(!data||size<16||size>128*1024*1024)return false;
 uint32_t total,count;std::memcpy(&total,data,4);std::memcpy(&count,data+4,4);
 if(total!=size||!count)return false;
 size_t pos=8;uint32_t actual=0;
 while(pos<size){
  if(size-pos<8)return false;
  uint32_t length;std::memcpy(&length,data+pos,4);
  if(length<8||length>size-pos)return false;
  pos+=length;++actual;
 }
 return actual==count;
}
template<class Callback>void proxyRecords(const unsigned char* data,size_t size,Callback callback){
 if(!data||size<8)throw ProxyError("Missing proxy header");
 for(size_t pos=8;pos<size;){
  ProxyReader reader{data+pos,size-pos};auto length=reader.read<uint32_t>(),type=reader.read<uint32_t>();
  if(length<8||length>size-pos)throw ProxyError("Invalid proxy record length");
  ProxyReader payload{data+pos+8,length-8};callback(type,payload);pos+=length;
 }
}
