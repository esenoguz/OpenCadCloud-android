#pragma once
// Legacy Tianzheng dimension decoding. Layout research reference:
// ACadSharp PR #1310 (MIT); see shared-dwg/TIANZHENG-NOTICE.md.
#include <cmath>
#include <cstdint>
#include <cstring>
#include <map>
#include <stdexcept>
#include <string>
#include <vector>
namespace cad_tch {
struct Reader {
 const unsigned char* data; size_t size,pos=0;
 uint64_t bits(unsigned n){if(n>64||pos>size||n>size-pos)throw std::runtime_error("TCH truncated field");uint64_t v=0;for(unsigned i=0;i<n;i++){size_t p=pos++;v=(v<<1)|((data[p/8]>>(7-p%8))&1);}return v;}
 unsigned short rawShort(){unsigned a=bits(8);return a|(bits(8)<<8);}
 unsigned short bs(){switch(bits(2)){case 0:return rawShort();case 1:return bits(8);case 2:return 0;default:return 256;}}
 double rd(){uint64_t u=0;for(unsigned i=0;i<8;i++)u|=bits(8)<<(8*i);double d;memcpy(&d,&u,8);if(!std::isfinite(d))throw std::runtime_error("TCH nonfinite number");return d;}
 double bd(){switch(bits(2)){case 0:return rd();case 1:return 1;case 2:return 0;default:throw std::runtime_error("TCH invalid bit double");}}
 std::string text(){unsigned n=bs();if(!n||n>(size-pos)/8)throw std::runtime_error("TCH invalid inline string");std::string s;for(unsigned i=0;i<n;i++){unsigned c=bits(8);if(i==n-1){if(c)throw std::runtime_error("TCH unterminated string");}else{if(!c||c>127)throw std::runtime_error("TCH unsupported string encoding");s+=char(c);}}return s;}
 uint64_t handle(){unsigned c=bits(4),n=bits(4);if(c!=5||n>8)throw std::runtime_error("TCH unexpected reference encoding");uint64_t v=0;while(n--)v=(v<<8)|bits(8);return v;}
};
struct Point {double x=0,y=0,z=0;};
struct Run {
 double scale=1,angle=0,offset=0; Point anchor;
 std::vector<double> lengths;std::map<unsigned,std::string> labels;
 std::map<unsigned,Point> textPositions;
 uint64_t layer=0,style=0;unsigned flags=0;
};
inline Run decode(const unsigned char* raw,size_t bytes,size_t totalBits,size_t handleOffset){
 if(!raw||totalBits>bytes*8||handleOffset>totalBits||totalBits-handleOffset>151)throw std::runtime_error("TCH invalid payload bounds");
 // LibreDWG packs the final partial byte least-significant-bit first.
 std::vector<unsigned char> data(raw,raw+bytes);
 if(totalBits%8){unsigned v=0,n=totalBits%8;for(unsigned i=0;i<n;i++)v|=((data[totalBits/8]>>i)&1)<<(7-i);data[totalBits/8]=v;}
 Reader r{data.data(),handleOffset};Run out;
 if(r.bits(8)!=8)throw std::runtime_error("TCH unsupported legacy base version");
 out.scale=r.bd();if(out.scale<=0)throw std::runtime_error("TCH invalid scale");
 if(r.bd()!=0||r.bits(8)!=0||r.bd()!=0)throw std::runtime_error("TCH unsupported base options");
 if(r.text()!="TDBXDATAMAP_BLOCK_BEGIN_")throw std::runtime_error("TCH property map missing");
 for(;;){std::string key=r.text();if(key=="TDBXDATAMAP_BLOCK_END_")break;
  // This revision is deliberately bounded to the verified legacy profile.
  if(key!="T20d3"||r.bs()!=5||r.bd()!=1)throw std::runtime_error("TCH unsupported legacy property");
 }
 if(r.text()!="{209943AA-4212-4AFA-BB0C-AB88470D5E81}"||r.bits(8)!=1)throw std::runtime_error("TCH unknown dimension profile");
 out.anchor={r.bd(),r.bd(),r.bd()};out.angle=r.bd();out.offset=r.bd()*out.scale;
 unsigned n=r.bs();if(!n||n>(handleOffset-r.pos)/2)throw std::runtime_error("TCH invalid measurement count");
 for(unsigned i=0;i<n;i++){double d=r.bd();if(d<=0)throw std::runtime_error("TCH nonpositive segment");out.lengths.push_back(d);}
 out.flags=r.bs();if(out.flags!=128&&out.flags!=130&&out.flags!=132)throw std::runtime_error("TCH unsupported dimension options");
 if(out.flags&4){unsigned count=r.bs();if(count>n)throw std::runtime_error("TCH invalid label count");for(unsigned i=0;i<count;i++){unsigned index=r.bs();if(index>=n||out.labels.count(index))throw std::runtime_error("TCH invalid label index");out.labels[index]=r.text();}}
 if(out.flags&2){unsigned count=r.bs();if(count>n)throw std::runtime_error("TCH invalid text position count");for(unsigned i=0;i<count;i++){unsigned index=r.bs();if(index>=n||out.textPositions.count(index))throw std::runtime_error("TCH invalid text index");out.textPositions[index]={r.rd(),r.rd(),out.anchor.z};}}
 if(r.bs()!=0||r.pos!=handleOffset)throw std::runtime_error("TCH unread dimension fields");
 r.size=totalBits;out.layer=r.handle();out.style=r.handle();if(!out.style)throw std::runtime_error("TCH invalid style reference");
 // Legacy records can end with up to seven all-one byte-alignment bits.
 // These follow the two references; they are not another geometry field.
 size_t padding=totalBits-r.pos;if(padding>7||(padding&&r.bits(padding)!=((1u<<padding)-1)))throw std::runtime_error("TCH unread reference data");
 return out;
}
}
