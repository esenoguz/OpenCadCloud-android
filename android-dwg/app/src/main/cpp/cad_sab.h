// Bounded SAB boundary reader. Only stored topology and validated curves emit.
// Format references: ezdxf ACIS documentation and its MIT-licensed SAB schema.
#pragma once
#include <array>
#include <algorithm>
#include <cstdint>
#include <vector>
#include <string>
#include <stdexcept>
#include <cstring>
#include <cmath>
#include <sstream>
#include <unordered_set>
namespace cad_sab {
using V=std::array<double,3>;
struct Error:std::runtime_error {using std::runtime_error::runtime_error;};
struct Token {int tag=0;int32_t integer=0;double number=0;V vector{};std::string text;};
struct Record {std::string name;std::vector<Token> data;};
struct Reader {
 const unsigned char* bytes;size_t size,pos=0;int version=0;double tolerance=1e-8;
 std::vector<Record> records;
 void need(size_t n){if(n>size-pos)throw Error("Truncated SAB token");}
 template<class T>T read(){need(sizeof(T));T v;std::memcpy(&v,bytes+pos,sizeof(T));pos+=sizeof(T);return v;}
 std::string str(size_t n){need(n);std::string s((const char*)bytes+pos,n);pos+=n;return s;}
 Token token(){Token t;t.tag=read<uint8_t>();switch(t.tag){
  case 4:case 12:case 21:t.integer=read<int32_t>();break;
  case 6:case 23:t.number=read<double>();if(!std::isfinite(t.number))throw Error("Non-finite SAB number");break;
  case 7:case 13:case 14:t.text=str(read<uint8_t>());break;
  case 18:{auto n=read<uint32_t>();t.text=str(n);break;}
  case 19:case 20:for(double& x:t.vector){x=read<double>();if(!std::isfinite(x))throw Error("Non-finite SAB vector");}break;
  case 10:case 11:case 15:case 16:case 17:break;
  default:throw Error("Unsupported SAB token "+std::to_string(t.tag));
 }return t;}
 Reader(const unsigned char* p,size_t n):bytes(p),size(n){
  if(n<31 || (std::memcmp(p,"ACIS BinaryFile",15)&&std::memcmp(p,"ASM BinaryFile4",15)))throw Error("Invalid SAB signature");
  pos=15;version=read<int32_t>();read<int32_t>();read<int32_t>();read<int32_t>();
  for(int i=0;i<3;i++)if(token().tag!=7)throw Error("Invalid SAB header string");
  for(int i=0;i<3;i++){auto t=token();if(t.tag!=6)throw Error("Invalid SAB header tolerance");if(i==1)tolerance=t.number;}
  if(tolerance<0)throw Error("Invalid SAB tolerance");
  while(pos<size){
   Record r;Token t=token();
   while(t.tag==14){r.name+=t.text+"-";t=token();}
   if(t.tag!=13)throw Error("Invalid SAB record name");r.name+=t.text;
   if(r.name=="End-of-ASM-data" || r.name=="End-of-ACIS-data")break;
   if(token().tag!=12)throw Error("Invalid SAB attribute pointer");
   if(version>=700 && token().tag!=4)throw Error("Invalid SAB record id");
   for(;;){t=token();if(t.tag==17)break;r.data.push_back(std::move(t));}
   records.push_back(std::move(r));
  }
 }
 const Record& ref(const Token& t,const char* expected=nullptr)const{
  if(t.tag!=12 || t.integer<0 || size_t(t.integer)>=records.size())throw Error("Invalid SAB topology pointer");
  const auto& r=records[t.integer];if(expected && r.name!=expected)throw Error("Unexpected SAB topology type");return r;
 }
 const Token& at(const Record& r,size_t n,int tag)const{
  if(n>=r.data.size()||r.data[n].tag!=tag)throw Error("Invalid SAB field layout");return r.data[n];
 }
 V vector(const Record& r,size_t n)const{
  if(n>=r.data.size()||(r.data[n].tag!=19&&r.data[n].tag!=20))throw Error("Invalid SAB vector field");return r.data[n].vector;
 }
 V vertex(const Token& t)const{
  const auto& v=ref(t,"vertex");
  for(size_t i=2;i<v.data.size();i++)if(v.data[i].tag==12 && v.data[i].integer>=0){const auto& p=ref(v.data[i]);if(p.name=="point")return vector(p,1);}
  throw Error("Missing SAB vertex point");
 }
 static V add(V a,V b,double scale=1){for(int i=0;i<3;i++)a[i]+=b[i]*scale;return a;}
 static V cross(V a,V b){return {a[1]*b[2]-a[2]*b[1],a[2]*b[0]-a[0]*b[2],a[0]*b[1]-a[1]*b[0]};}
 static double norm(V a){return std::hypot(a[0],a[1],a[2]);}
 bool close(V a,V b)const{for(int i=0;i<3;i++)if(std::abs(a[i]-b[i])>std::max(tolerance,std::max(std::abs(a[i]),std::abs(b[i]))*2e-15))return false;return true;}
 std::vector<V> edge(const Record& e)const{
  if(version<700)throw Error("Unsupported legacy SAB edge parameters");
  V first=vertex(at(e,1,12)),last=vertex(at(e,3,12));
  double a=at(e,2,6).number,b=at(e,4,6).number;
  const auto& c=ref(at(e,6,12));
  if(e.data.size()<8||(e.data[7].tag!=10&&e.data[7].tag!=11))throw Error("Invalid SAB edge sense");
  if(e.data[7].tag==10){a=-a;b=-b;}
  V center=vector(c,1),major=vector(c,2),minor{};bool ellipse=c.name=="ellipse-curve";
  if(c.name!="straight-curve"&&!ellipse)throw Error("Unsupported SAB curve "+c.name);
  if(ellipse){V normal=major;major=vector(c,3);double len=norm(normal),ratio=at(c,4,6).number;
   if(len<1e-12||ratio<=0||norm(major)<1e-12||std::abs(b-a)>2*3.141592653589793+1e-8)throw Error("Invalid SAB ellipse");
   for(double& x:normal)x/=len;
   double dot=0;for(int i=0;i<3;i++)dot+=normal[i]*major[i];if(std::abs(dot)>norm(major)*1e-8)throw Error("Invalid SAB ellipse axes");
   minor=cross(normal,major);for(double& x:minor)x*=ratio;
  }
  auto evaluate=[&](double t){return ellipse?add(add(center,major,std::cos(t)),minor,std::sin(t)):add(center,major,t);};
  if(!close(first,evaluate(a))||!close(last,evaluate(b)))throw Error("SAB curve disagrees with endpoints");
  if(!ellipse)return {first,last};
  size_t count=std::max(size_t(16),size_t(std::ceil(std::abs(b-a)/(3.141592653589793/90))));
  std::vector<V> points;points.reserve(count+1);for(size_t i=0;i<=count;i++)points.push_back(evaluate(a+(b-a)*i/count));points.front()=first;points.back()=last;return points;
 }
 template<class Emit,class Warn>void boundaries(Emit emit,Warn warn)const{
  for(size_t body=0;body<records.size();body++)if(records[body].name=="body"){
   std::array<V,4> matrix{{{1,0,0},{0,1,0},{0,0,1},{0,0,0}}};
   try{
    const auto& t=at(records[body],3,12);
    if(t.integer>=0){const auto& transform=ref(t,"transform");
     if(transform.data.empty())throw Error("Empty SAB transform");
     if(transform.data[0].tag==18){std::istringstream stream(transform.data[0].text);for(auto& row:matrix)for(double& x:row)if(!(stream>>x)||!std::isfinite(x))throw Error("Invalid SAB matrix");}
     else for(int i=0;i<4;i++)matrix[i]=vector(transform,i);
    }
   }catch(const Error& e){warn(e.what());continue;}
   auto world=[&](V p){V q=matrix[3];for(int i=0;i<3;i++)q=add(q,matrix[i],p[i]);return q;};
   std::vector<size_t> pending{body};std::unordered_set<size_t> seen;
   while(!pending.empty()){
    size_t index=pending.back();pending.pop_back();if(!seen.insert(index).second)continue;
    const auto& r=records[index];if(r.name=="body"&&index!=body)continue;
    for(size_t j=1;j<r.data.size();j++){const auto& t=r.data[j];if(t.tag==12 && t.integer>=0){if(size_t(t.integer)>=records.size()){warn("Invalid SAB topology pointer");continue;}pending.push_back(t.integer);}}
    if(r.name!="edge")continue;
    try{auto points=edge(r);for(size_t i=1;i<points.size();i++)emit(world(points[i-1]),world(points[i]));}
    catch(const Error& e){warn(e.what());}
   }
  }
 }
};
}
