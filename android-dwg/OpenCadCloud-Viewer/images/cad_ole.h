#pragma once
// Read saved OLE presentations only. Never activate COM or embedded packages.
#include <array>
#include <vector>
#include <string>
#include <map>
#include <set>
#include <stdexcept>
#include <cstdint>
#include <cstring>
#include <cmath>
namespace cad_ole {
using Bytes=std::vector<uint8_t>;
struct View {
 const uint8_t* data;size_t size;
 void check(size_t p,size_t n)const{if(p>size||n>size-p)throw std::runtime_error("Truncated OLE presentation");}
 uint16_t u16(size_t p)const{check(p,2);return uint16_t(data[p])|(uint16_t(data[p+1])<<8);}
 uint32_t u32(size_t p)const{check(p,4);return uint32_t(data[p])|(uint32_t(data[p+1])<<8)|(uint32_t(data[p+2])<<16)|(uint32_t(data[p+3])<<24);}
 uint64_t u64(size_t p)const{return uint64_t(u32(p))|(uint64_t(u32(p+4))<<32);}
 int32_t i32(size_t p)const{return int32_t(u32(p));}
 float f32(size_t p)const{uint32_t bits=u32(p);float value;std::memcpy(&value,&bits,4);if(!std::isfinite(value))throw std::runtime_error("Nonfinite metafile transform");return value;}
 double f64(size_t p)const{uint64_t bits=u64(p);double value;std::memcpy(&value,&bits,8);if(!std::isfinite(value))throw std::runtime_error("Nonfinite OLE corner");return value;}
 View sub(size_t p,size_t n)const{check(p,n);return {data+p,n};}
 Bytes copy()const{return Bytes(data,data+size);}
};
inline View view(const Bytes& b){return {b.data(),b.size()};}
class Compound {
 bool worksheet=false;
 View source;size_t sectorSize=0;std::vector<uint32_t> fat,miniFat;Bytes mini;
 struct Entry{uint32_t first;uint64_t bytes;};std::map<std::string,Entry> streams;
 View sector(uint32_t id)const{
  if(id>=source.size/sectorSize-1)throw std::runtime_error("OLE sector outside container");
  return source.sub((size_t(id)+1)*sectorSize,sectorSize);
 }
 Bytes chain(uint32_t id,const std::vector<uint32_t>& table,bool small,uint64_t expected=UINT64_MAX)const{
  Bytes result;std::set<uint32_t> visited;size_t stride=small?64:sectorSize;
  while(id!=0xfffffffe){
   if(id>=table.size()||!visited.insert(id).second)throw std::runtime_error("Invalid or cyclic OLE sector chain");
   View part=small?view(mini).sub(size_t(id)*64,64):sector(id);
   if(result.size()>source.size||stride>source.size-result.size())throw std::runtime_error("OLE chain exceeds container budget");
   result.insert(result.end(),part.data,part.data+part.size);id=table[id];
  }
  if(expected!=UINT64_MAX){if(expected>result.size()||result.size()-expected>=stride)throw std::runtime_error("OLE stream size/chain mismatch");result.resize(size_t(expected));}
  return result;
 }
public:
 explicit Compound(View bytes):source(bytes){
  static const uint8_t magic[]={0xd0,0xcf,0x11,0xe0,0xa1,0xb1,0x1a,0xe1};source.check(0,512);
  if(std::memcmp(source.data,magic,8)||source.u16(28)!=0xfffe||source.u16(32)!=6)throw std::runtime_error("Invalid OLE compound header");
  uint16_t major=source.u16(26),shift=source.u16(30);
  if(!((major==3&&shift==9)||(major==4&&shift==12))||source.u32(56)!=4096)throw std::runtime_error("Unsupported OLE sector format");
  sectorSize=size_t(1)<<shift;if(source.size%sectorSize)throw std::runtime_error("Unaligned OLE container");
  size_t count=source.size/sectorSize-1;uint32_t fatCount=source.u32(44);
  if(fatCount>count)throw std::runtime_error("Invalid OLE FAT count");
  std::vector<uint32_t> ids;
  auto collect=[&](View v,size_t offset,size_t n){for(size_t i=0;i<n;i++){auto id=v.u32(offset+i*4);if(id!=0xffffffff)ids.push_back(id);}};
  collect(source,76,109);uint32_t next=source.u32(68),difCount=source.u32(72);std::set<uint32_t> difs;
  if(difCount>count)throw std::runtime_error("Invalid OLE DIFAT count");
  for(uint32_t i=0;i<difCount;i++){if(!difs.insert(next).second)throw std::runtime_error("Cyclic OLE DIFAT");auto v=sector(next);collect(v,0,sectorSize/4-1);next=v.u32(sectorSize-4);}
  if(ids.size()!=fatCount)throw std::runtime_error("OLE FAT count mismatch");
  std::set<uint32_t> unique;
  for(auto id:ids){if(!unique.insert(id).second)throw std::runtime_error("Duplicate OLE FAT sector");auto v=sector(id);for(size_t p=0;p<sectorSize;p+=4)fat.push_back(v.u32(p));}
  auto directory=chain(source.u32(48),fat,false);auto d=view(directory);Entry root{};bool foundRoot=false;
  for(size_t p=0;p+128<=d.size;p+=128){auto type=d.data[p+66];if(type!=2&&type!=5)continue;auto len=d.u16(p+64);if(len<2||len>64||len%2)throw std::runtime_error("Invalid OLE directory name");
   std::string name;for(size_t j=0;j+2<len;j+=2){auto c=d.u16(p+j);if(c>127)name+='?';else name+=char(c);}if(d.u16(p+len-2)!=0)throw std::runtime_error("Unterminated OLE name");
   Entry e{d.u32(p+116),d.u64(p+120)};if(major==3)e.bytes&=0xffffffff;if(e.bytes>source.size)throw std::runtime_error("OLE stream exceeds container");
   if(type==5){
    // Root storage CLSID, little-endian Excel.Sheet.8 or Excel.Sheet.12.
    const auto cls = d.u32(p+80);
    worksheet = (cls==0x00020820 || cls==0x00020830) && d.u32(p+84)==0 &&
                d.u64(p+88)==0x46000000000000c0ULL;
    if(foundRoot)throw std::runtime_error("Duplicate OLE root");root=e;foundRoot=true;}else if(!streams.emplace(name,e).second)throw std::runtime_error("Duplicate OLE stream name");
  }
  if(!foundRoot)throw std::runtime_error("Missing OLE root");
  if(root.bytes)mini=chain(root.first,fat,false,root.bytes);
  uint32_t mfCount=source.u32(64);if(mfCount){if(mfCount>count)throw std::runtime_error("Invalid OLE mini FAT size");auto raw=chain(source.u32(60),fat,false,uint64_t(mfCount)*sectorSize);auto v=view(raw);for(size_t p=0;p<v.size;p+=4)miniFat.push_back(v.u32(p));}
 }
 bool isWorksheet()const{return worksheet;}
 bool has(const std::string& name)const{return streams.count(name)!=0;}
 Bytes read(const std::string& name)const{auto e=streams.at(name);if(!e.bytes)return {};return chain(e.first,e.bytes<4096?miniFat:fat,e.bytes<4096,e.bytes);}
};
enum class Format {Bmp,Emf};
struct Presentation{std::array<std::array<double,3>,4> corners;Format format;Bytes bytes;std::vector<std::string> warnings;bool worksheet=false;};
inline void validateEmf(View v,std::vector<std::string>& warnings){
 if(v.u32(0)!=1||v.u32(4)<88||v.u32(40)!=0x464d4520||v.u32(48)!=v.size)throw std::runtime_error("Invalid saved EMF header");
 size_t p=0,records=0;bool eof=false;
 while(p<v.size){uint32_t type=v.u32(p),size=v.u32(p+4);if(size<8||size%4)throw std::runtime_error("Invalid EMF record size");v.check(p,size);if(eof)throw std::runtime_error("Data after EMF EOF");eof=type==14;p+=size;++records;}
 if(!eof)throw std::runtime_error("Incomplete saved EMF records");
 if(records!=v.u32(52))warnings.push_back("Saved EMF record count differs; complete bounded record stream and EOF validated");
}
inline View presentationData(View pres){
 // MS-OLEDS 2.3.4: CF_METAFILEPICT and CF_ENHMETAFILE are both saved presentations.
 // Aspect/Lindex/Advf are rendering hints, not a format discriminator.
 if(pres.u32(0)!=0xffffffff||(pres.u32(4)!=3&&pres.u32(4)!=14))throw std::runtime_error("Unsupported OLE presentation clipboard format");
 const size_t device=pres.u32(8);if(device<4)throw std::runtime_error("Invalid OLE target device size");
 pres.check(8,device);const size_t fields=8+device;pres.check(fields,28);
 return pres.sub(fields+28,pres.u32(fields+24));
}
inline View savedWmf(View wmf){
 if(wmf.u16(2)!=9||(wmf.u16(0)!=1&&wmf.u16(0)!=2))throw std::runtime_error("Invalid saved WMF header");
 uint64_t bytes=uint64_t(wmf.u32(6))*2;if(bytes<24||bytes>wmf.size)throw std::runtime_error("Invalid saved WMF size");
 return wmf.sub(0,size_t(bytes));
}
inline Bytes wmfEmf(View wmf,std::vector<std::string>& warnings){
 wmf=savedWmf(wmf);
 size_t p=18,count=0;uint32_t total=0,expectedCount=0;uint16_t checksum=0;Bytes result;
 while(p+6<=wmf.size){uint64_t bytes=uint64_t(wmf.u32(p))*2;auto kind=wmf.u16(p+4);if(bytes<6||bytes>wmf.size-p)throw std::runtime_error("Invalid WMF record size");
  auto r=wmf.sub(p,size_t(bytes));if(kind==0)break;
  if(kind==0x626&&r.u16(6)==15){
   if(r.u32(10)!=0x43464d57||r.u32(14)!=1||r.u32(18)!=0x10000||r.u32(24)!=0)throw std::runtime_error("Invalid embedded EMF comment");
   uint32_t n=r.u32(32),remaining=r.u32(36),size=r.u32(40),records=r.u32(28);
   if(!count){total=size;expectedCount=records;checksum=r.u16(22);}
   if(n>8192||size!=total||records!=expectedCount||total>wmf.size||result.size()+uint64_t(n)+remaining!=total||r.u16(8)!=n+34)throw std::runtime_error("Embedded EMF chunk mismatch");
   auto part=r.sub(44,n);result.insert(result.end(),part.data,part.data+part.size);++count;
  }
  p+=size_t(bytes);
 }
 if(!count||count!=expectedCount||result.size()!=total)throw std::runtime_error("Incomplete embedded EMF stream");
 uint16_t actual=0;auto v=view(result);for(size_t i=0;i+2<=v.size;i+=2)actual^=v.u16(i);
 // Some producers store a nonstandard checksum; retain the readable records
 // and report the mismatch, but never relax record/chunk size validation.
 if(uint16_t(~actual)!=checksum)warnings.push_back("Saved WMF EMF-comment checksum differs; complete EMF record stream validated");
 validateEmf(v,warnings);return result;
}
inline Bytes embeddedEmf(View pres,std::vector<std::string>& warnings){
 auto data=presentationData(pres);
 if(data.size>=88&&data.u32(0)==1&&data.u32(40)==0x464d4520){validateEmf(data,warnings);return data.copy();}
 return wmfEmf(data,warnings);
}
inline Bytes savedBitmap(View bmp){
 if(bmp.u16(0)!=0x4d42||bmp.u32(2)!=bmp.size||bmp.u32(14)<40||bmp.u16(26)!=1)throw std::runtime_error("Invalid saved bitmap header");
 bmp.check(14,bmp.u32(14));const int64_t w=bmp.i32(18),h=bmp.i32(22);
 if(w<=0||h==0||h==INT32_MIN||uint64_t(w)*uint64_t(std::abs(h))>32*1024*1024)throw std::runtime_error("Saved bitmap exceeds pixel budget");
 const auto offset=bmp.u32(10);if(offset<14ull+bmp.u32(14)||offset>=bmp.size)throw std::runtime_error("Invalid saved bitmap pixel offset");
 return bmp.copy();
}
// Admit a bitmap-only WMF only when its full source covers the complete logical
// window. Other records/layouts continue through the vector presentation decoder.
inline Bytes fullWindowBitmap(View input){
 auto wmf=savedWmf(input);int wx=0,wy=0;Bytes result;bool eof=false;
 for(size_t pos=18;pos<wmf.size;){
  const uint64_t n=uint64_t(wmf.u32(pos))*2;if(n<6||n>wmf.size-pos)throw std::runtime_error("Invalid saved WMF record");
  auto r=wmf.sub(pos,size_t(n));auto kind=r.u16(4);
  if(kind==0){if(n!=6||pos+n!=wmf.size)throw std::runtime_error("Invalid WMF EOF");eof=true;}
  else if(kind==0x20c){if(n!=10||!result.empty())return {};wy=int16_t(r.u16(6));wx=int16_t(r.u16(8));}
  else if(kind==0xb41){
   if(!result.empty()||wx<=0||wy<=0||r.u32(6)!=0xcc0020)return {};
   auto dib=r.sub(26,r.size-26);if(dib.u32(0)!=40||dib.u32(16)!=0||dib.u16(14)!=24)return {};
   int sw=int16_t(r.u16(12)),sh=int16_t(r.u16(10));
   if(sw<=0||sh<=0||sw!=dib.i32(4)||sh!=dib.i32(8)||r.u16(14)||r.u16(16)||
      int16_t(r.u16(18))!=wy||int16_t(r.u16(20))!=wx||r.u16(22)||r.u16(24))return {};
   uint64_t bytes=((uint64_t(sw)*24+31)/32)*4*sh;
   if(uint64_t(sw)*sh>32*1024*1024||bytes+40!=dib.size)throw std::runtime_error("Invalid WMF bitmap dimensions");
   result.resize(14+dib.size);result[0]='B';result[1]='M';
   auto put=[&](size_t at,uint32_t v){for(int i=0;i<4;i++)result[at+i]=uint8_t(v>>(i*8));};
   put(2,uint32_t(result.size()));put(10,54);std::memcpy(result.data()+14,dib.data,dib.size);
  }else return {};
  pos+=size_t(n);
 }
 if(!eof)throw std::runtime_error("Missing WMF EOF");return result;
}
inline Presentation extract(View raw){
 if(raw.u16(0)!=0x5580&&raw.u16(0)!=0x5581)throw std::runtime_error("Unsupported DWG OLE header");
 Presentation p;for(size_t i=0;i<4;i++)for(size_t j=0;j<3;j++)p.corners[i][j]=raw.f64(2+(i*3+j)*8);
 Compound ole(raw.sub(128,raw.size-128));
 p.worksheet=ole.isWorksheet();
 if(ole.has("CONTENTS")){auto data=ole.read("CONTENTS");auto v=view(data);
  if(v.size>=54&&v.u16(0)==0x4d42){p.bytes=savedBitmap(v);p.format=Format::Bmp;return p;}
  if(v.size>=40&&v.u32(0)==0x9ac6cdd7){auto wmf=v.sub(22,v.size-22);auto bitmap=fullWindowBitmap(wmf);if(!bitmap.empty()){p.bytes=std::move(bitmap);p.format=Format::Bmp;return p;}}
  if(v.size>=92&&v.u32(4)==1&&v.u32(44)==0x464d4520){size_t header=v.u32(0);v.check(4,header);auto emf=v.sub(4+header,v.size-4-header);if(emf.size<header||std::memcmp(v.data+4,emf.data,header))throw std::runtime_error("OLE EMF header copy mismatch");p.bytes=emf.copy();validateEmf(view(p.bytes),p.warnings);p.format=Format::Emf;return p;}}
 if(ole.has("\1Ole10Native")){auto data=ole.read("\1Ole10Native");auto v=view(data);if(v.size>=18&&v.u16(4)==0x4d42){if(v.u32(0)!=v.size-4)throw std::runtime_error("Saved BMP native size mismatch");size_t bytes=v.u32(6);if(bytes<54)throw std::runtime_error("Invalid saved BMP size");p.bytes=v.sub(4,bytes).copy();p.format=Format::Bmp;return p;}}
 if(ole.has("\2OlePres000")){auto data=ole.read("\2OlePres000");p.bytes=embeddedEmf(view(data),p.warnings);p.format=Format::Emf;return p;}
 throw std::runtime_error("OLE has no supported saved presentation");
}
}
