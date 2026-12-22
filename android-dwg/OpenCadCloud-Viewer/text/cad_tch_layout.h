#pragma once
#include "cad_tch.h"
#include <sstream>
#include <iomanip>
#include <locale>
namespace cad_tch {
struct Style {
 double height=3.5,arrow=1,gap=1,extensionOffset=3,extensionBeyond=2.5;
 double factor=1,rounding=0,tick=0,scale=1;
 int decimals=0,zeroSuppression=0,above=1,suppressFirst=0,suppressSecond=0;
 std::string post;
};
struct Primitive {int kind=0,role=0;Point a,b;double angle=0,size=0;std::string text;};
inline std::string measured(double distance,const Style& s){
 double v=distance*s.factor;if(s.rounding>0)v=std::round(v/s.rounding)*s.rounding;
 if(!std::isfinite(v)||s.decimals<0||s.decimals>16)throw std::runtime_error("TCH invalid dimension format");
 std::ostringstream o;o.imbue(std::locale::classic());o<<std::fixed<<std::setprecision(s.decimals)<<v;std::string t=o.str();
 if((s.zeroSuppression&8)&&t.find('.')!=std::string::npos){while(!t.empty()&&t.back()=='0')t.pop_back();if(!t.empty()&&t.back()=='.')t.pop_back();}
 if((s.zeroSuppression&4)&&t.size()>1&&t[0]=='0'&&t[1]=='.')t.erase(0,1);
 if(!s.post.empty()){auto p=s.post.find("<>");if(p==std::string::npos)t=s.post+t;else t=s.post.substr(0,p)+t+s.post.substr(p+2);}
 return t;
}
inline std::vector<Primitive> layout(const Run& r,const Style& s){
 for(double v:{s.height,s.arrow,s.gap,s.extensionOffset,s.extensionBeyond,s.factor,s.rounding,s.tick,s.scale})if(!std::isfinite(v))throw std::runtime_error("TCH nonfinite style");
 if(!std::isfinite(s.height)||s.height<=0||s.scale<=0||r.anchor.z!=0)throw std::runtime_error("TCH unsupported dimension plane/style");
 const double pi=3.14159265358979323846,scale=r.scale*s.scale,h=s.height*scale,gap=std::abs(s.gap)*scale;
 double ux=cos(r.angle),uy=sin(r.angle),nx=-uy,ny=ux,sign=r.offset<0?-1:1;
 double textAngle=std::remainder(r.angle,2*pi);bool flip=textAngle>pi/2+1e-9||textAngle<-pi/2-1e-9;if(flip)textAngle=std::remainder(textAngle+pi,2*pi);
 std::vector<Primitive> out;Point from=r.anchor;
 auto move=[](Point p,double x,double y){return Point{p.x+x,p.y+y,p.z};};
 auto line=[&](Point a,Point b,int role){if(hypot(a.x-b.x,a.y-b.y)>1e-10)out.push_back({0,role,a,b});};
 for(unsigned i=0;i<r.lengths.size();i++){
  Point to=move(from,ux*r.lengths[i],uy*r.lengths[i]);Point a=move(from,nx*r.offset,ny*r.offset),b=move(to,nx*r.offset,ny*r.offset);
  if(!s.suppressFirst)line(move(from,nx*sign*s.extensionOffset*scale,ny*sign*s.extensionOffset*scale),move(a,nx*sign*s.extensionBeyond*scale,ny*sign*s.extensionBeyond*scale),1);
  if(!s.suppressSecond)line(move(to,nx*sign*s.extensionOffset*scale,ny*sign*s.extensionOffset*scale),move(b,nx*sign*s.extensionBeyond*scale,ny*sign*s.extensionBeyond*scale),1);
  line(a,b,0);
  if(s.tick>0){double d=s.tick*scale;for(auto p:{a,b})line(move(p,-d*(ux+nx),-d*(uy+ny)),move(p,d*(ux+nx),d*(uy+ny)),0);}
  else if(s.arrow>0){out.push_back({2,0,a,{},r.angle,s.arrow*scale});out.push_back({2,0,b,{},r.angle+pi,s.arrow*scale});}
  Point label{(a.x+b.x)/2,(a.y+b.y)/2,0};
  if(s.above)label=move(label,nx*(flip?-1:1)*(gap+h/2),ny*(flip?-1:1)*(gap+h/2));
  auto p=r.textPositions.find(i);if(p!=r.textPositions.end())label=p->second;
  std::string value=measured(r.lengths[i],s);auto t=r.labels.find(i);if(t!=r.labels.end()){auto mark=t->second.find("<>");value=mark==std::string::npos?t->second:t->second.substr(0,mark)+value+t->second.substr(mark+2);}
  if(value!=" ")out.push_back({1,2,label,{},textAngle,h,value});from=to;
 }
 return out;
}
}
