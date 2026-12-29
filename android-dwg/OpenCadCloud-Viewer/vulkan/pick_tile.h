#pragma once
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>

namespace pick_tile {
constexpr int chunk=64, maxChunks=64, fields=5;
struct Entry {
 double box[4];
 int start;
};

// Same split axis and stable center ordering as SegmentSpatialIndex.Tree.
// Fixed scratch storage keeps JNI allocation-free even on adversarial data.
inline void order(Entry* e,int count,Entry* scratch){
 if(count<=8)return;
 double l=e[0].box[0],b=e[0].box[1],r=e[0].box[2],t=e[0].box[3];
 for(int i=1;i<count;i++){
  l=std::min(l,e[i].box[0]); b=std::min(b,e[i].box[1]);
  r=std::max(r,e[i].box[2]); t=std::max(t,e[i].box[3]);
 }
 const int axis=r-l>=t-b?0:1;
 auto center=[&](const Entry& x){return x.box[axis]+x.box[axis+2];};
 auto less=[&](const Entry& a,const Entry& b){
  double x=center(a),y=center(b);
  return x<y || (x==y && std::signbit(x) && !std::signbit(y));
 };
 for(int size=1;size<count;size*=2){
  for(int i=0;i<count;i+=size*2){
   int mid=std::min(i+size,count),end=std::min(i+2*size,count);
   std::merge(e+i,e+mid,e+mid,e+end,scratch+i,less);
  }
  std::copy_n(scratch,count,e);
 }
 int mid=count/2;
 order(e,mid,scratch);
 order(e+mid,count-mid,scratch);
}

// Preserve the exact double multiply/add sequence of the managed path.
inline int build(const uint8_t* data,int count,const float* m,double* output){
#if defined(__clang__)
 #pragma clang fp contract(off)
#endif
 if(count<=0 || count>chunk*maxChunks || count%2)return -1;
 Entry entries[maxChunks],scratch[maxChunks];
 int used=0;
 for(int first=0;first<count;first+=chunk){
  double l=INFINITY,b=INFINITY,r=-INFINITY,t=-INFINITY;
  for(int i=first;i<std::min(count,first+chunk);++i){
   auto v=data+i*12;
   if((v[11]&6)==4)continue;
   float p[2];std::memcpy(p,v,sizeof(p));
   double x=m[0]*double(p[0])+m[3]*double(p[1])+m[6];
   double y=m[1]*double(p[0])+m[4]*double(p[1])+m[7];
   if(!std::isfinite(x)||!std::isfinite(y))return -1;
   l=std::min(l,x);r=std::max(r,x);b=std::min(b,y);t=std::max(t,y);
  }
  if(l<=r)entries[used++]={{l,b,r,t},first};
 }
 order(entries,used,scratch);
 for(int i=0;i<used;i++){
  std::copy_n(entries[i].box,4,output+i*fields);
  output[i*fields+4]=entries[i].start;
 }
 return used;
}

struct Visibility {
 const uint8_t* bytes;
 uint32_t count;
 bool accepts(const uint8_t* vertex) const {
  // Palette index is RGB in display order. The following byte contains flags.
  const uint32_t id=(uint32_t(vertex[8])<<16)|(uint32_t(vertex[9])<<8)|vertex[10];
  return id<count && bytes[id]!=0;
 }
};

// Single bounded leaf. Return intersecting line candidates in input order.
// Caller owns the priority queue and breaks distance ties as before.
inline int scan(const uint8_t* data,int count,const float* m,double px,double py,
                double max2,bool modelOnly,double* out,Visibility visibility={}){
#if defined(__clang__)
 #pragma clang fp contract(off)
#endif
 if(count<=0 || count>chunk || count%2)return -1;
 int used=0;
 for(int i=0;i<count;i+=2){
  const auto* a=data+i*12;
  const int flag=a[11]&6;
  if(flag==4 || (modelOnly && flag==2))continue;
  if(visibility.bytes && (!visibility.accepts(a) || !visibility.accepts(a+12)))continue;
  float p[2],q[2];
  std::memcpy(p,a,8);std::memcpy(q,a+12,8);
  const double x=m[0]*double(p[0])+m[3]*double(p[1])+m[6];
  const double y=m[1]*double(p[0])+m[4]*double(p[1])+m[7];
  const double u=m[0]*double(q[0])+m[3]*double(q[1])+m[6];
  const double w=m[1]*double(q[0])+m[4]*double(q[1])+m[7];
  const double dx=u-x,dy=w-y,len=dx*dx+dy*dy;
  if(len<=1e-24)continue;
  const double t=std::clamp(((px-x)*dx+(py-y)*dy)/len,0.,1.);
  const double rx=x+t*dx-px,ry=y+t*dy-py,d=rx*rx+ry*ry;
  if(d>max2)continue;
  if(!std::isfinite(d))return -1;
  out[0]=d;out[1]=x;out[2]=y;out[3]=u;out[4]=w;
  // Inverted snap bits 00 mark analytic chords for weights 0..23
  // and snap-only wide centrelines (24). Lower alpha is reserved.
  out[5]=flag==2 ? 1 : (flag==0 && a[11]>=56) ? 2 : 0;
  out+=6;++used;
 }
 return used;
}

// Fixed-size fast path for the interactive pick limit. Mirror the managed
// max heap's insert then remove sequence, including the left child on ties.
// The array can be replayed in heap order without disturbing equal entries.
constexpr int limit=96, width=6;
struct Hit { double v[width]; };
static_assert(sizeof(Hit)==width*sizeof(double));
inline void offer(Hit* heap,int& size,Hit hit){
 if(size==limit && hit.v[0]>=heap[0].v[0])return;
 int i=size++;
 while(i){
  int parent=(i-1)/2;
  if(hit.v[0]<=heap[parent].v[0])break;
  heap[i]=heap[parent];i=parent;
 }
 heap[i]=hit;
 if(size<=limit)return;
 hit=heap[--size];i=0;
 while(i<size/2){
  int child=2*i+1;
  if(child+1<size && heap[child+1].v[0]>heap[child].v[0])++child;
  if(hit.v[0]>=heap[child].v[0])break;
  heap[i]=heap[child];i=child;
 }
 heap[i]=hit;
}

inline int collect(const uint8_t* data,int count,const float* m,const double* rows,int n,
                   double x,double y,double radius,double guard,bool modelOnly,Hit* heap,int size,
                   Visibility visibility={}){
#if defined(__clang__)
 #pragma clang fp contract(off)
#endif
 if(size<0 || size>limit || count<=0 || count>4096 || count%2 || n<0 || n>(count+63)/64)return -1;
 for(int i=0;i<n;i++){
  auto row=rows+i*fields;
  const double bound=size==limit?std::min(radius,std::sqrt(heap[0].v[0])+guard):radius;
  if(row[2]<x-bound || row[0]>x+bound || row[3]<y-bound || row[1]>y+bound)continue;
  if(!(row[4]>=0 && row[4]<count))return -1;
  int first=int(row[4]);
  if(first%chunk || first!=row[4])return -1;
  double batch[chunk*3];
  int matches=scan(data+first*12,std::min(count-first,chunk),m,x,y,
                   size==limit?heap[0].v[0]:radius*radius,modelOnly,batch,visibility);
  if(matches<0)return -1;
  for(int j=0;j<matches;j++){
   Hit h;
   std::copy_n(batch+j*width,width,h.v);
   offer(heap,size,h);
  }
 }
 return size;
}
}
