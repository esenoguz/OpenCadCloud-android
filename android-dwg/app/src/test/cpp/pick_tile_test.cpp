#include "vulkan/pick_tile.h"
#include <cassert>
#include <random>
#include <vector>

using namespace pick_tile;
static void reference(std::vector<Entry>& items,int lo,int hi){
 if(hi-lo<=8)return;
 double l=INFINITY,b=INFINITY,r=-INFINITY,t=-INFINITY;
 for(int i=lo;i<hi;++i){
  l=std::min(l,items[i].box[0]); b=std::min(b,items[i].box[1]);
  r=std::max(r,items[i].box[2]); t=std::max(t,items[i].box[3]);
 }
 int axis=(r-l>=t-b)?0:1;
 std::stable_sort(items.begin()+lo,items.begin()+hi,[axis](const Entry& a,const Entry& b){
  return a.box[axis]+a.box[axis+2]<b.box[axis]+b.box[axis+2];
 });
 int half=(lo+hi)/2;
 reference(items,lo,half);reference(items,half,hi);
}
int main(){
 std::mt19937 rng(314159);
 std::vector<uint8_t> storage(4096*12+1);
 auto data=storage.data()+1;
 double rows[320]{};
 const float matrix[]={1.23f,-.7f,0,.8f,-3.7f,0,-1.22f,.43f};
 assert(build(data,4097,matrix,rows)<0 && build(data,0,matrix,rows)<0);
 assert(build(data,3,matrix,rows)<0);
 for(int pass=1;pass<=2048;++pass){
  int count=pass*2;
  std::vector<Entry> expected;
  for(int i=0;i<count;i+=64){
   Entry item{{INFINITY,INFINITY,-INFINITY,-INFINITY},i};
   bool skip=rng()%5==0;
   for(int k=i;k<std::min(i+64,count);++k){
    float x=float(rng()%13),y=float(rng()%17);
    int flag=skip?252+rng()%2:250+rng()%6;
    auto p=data+k*12;
    std::memcpy(p,&x,4);std::memcpy(p+4,&y,4);p[11]=flag;
    if(flag==252 || flag==253)continue;
    for(int axis=0;axis<2;++axis){
     double v=double(x)*matrix[axis]+double(y)*matrix[axis+3]+matrix[axis+6];
     item.box[axis]=std::min(item.box[axis],v);
     item.box[axis+2]=std::max(item.box[axis+2],v);
    }
   }
   if(std::isfinite(item.box[0]))expected.push_back(item);
  }
  reference(expected,0,expected.size());
  int n=build(data,count,matrix,rows);
  assert(n==expected.size());
  for(int i=0;i<n;++i){
   assert(rows[i*5+4]==expected[i].start);
   for(int j=0;j<4;++j)assert(rows[i*5+j]==expected[i].box[j]);
  }
 }
 const float identity[]={1,0,0,0,1,0,0,0};
 for(int i=0;i<64;i+=2){
  float a[]={-1.f,float(i)},b[]={1.f,float(i)};
  if(i==0)a[0]=1; // zero length
  auto p=data+i*12;
  std::memcpy(p,a,8);std::memcpy(p+12,b,8);
  p[11]=p[23]=i==2?250:i==4?253:255;
 }
 assert(scan(data,64,identity,0,0,36,false,rows)==2);
 assert(rows[0]==4 && rows[1]==-1 && rows[2]==2 && rows[3]==1 && rows[4]==2 && rows[5]==1);
 assert(rows[6]==36 && rows[11]==0);
 for(int weight=0;weight<=24;++weight) for(int contrast=0;contrast<=1;++contrast){
  data[6*12+11]=248-8*weight+contrast;
  assert(scan(data,64,identity,0,0,36,false,rows)==2 && rows[11]==2);
  data[6*12+11]=254-8*weight+contrast;
  assert(scan(data,64,identity,0,0,36,false,rows)==2 && rows[11]==0);
 }
 data[6*12+11]=255;
 assert(scan(data,64,identity,0,0,36,true,rows)==1 && rows[0]==36);
 assert(scan(data,64,identity,0,0,35,true,rows)==0);
 assert(scan(data,6,identity,2,2,1,false,rows)==1 && rows[0]==1);
 assert(scan(data,64,identity,0,0,INFINITY,false,rows)==30);
 assert(scan(data,63,identity,0,0,4,false,rows)<0);
 assert(scan(data,66,identity,0,0,4,false,rows)<0);
 Hit heap[limit+1]{};
 int size=0;
 std::vector<double> sorted;
 for(int i=0;i<16000;++i){
  double d=(rng()%500)*.0625;
  sorted.push_back(d);
  offer(heap,size,Hit{{d,double(i)}});
  assert(size==std::min(i+1,limit));
  for(int j=1;j<size;++j)assert(heap[(j-1)/2].v[0]>=heap[j].v[0]);
 }
 std::sort(sorted.begin(),sorted.end());
 std::vector<double> got;
 for(int i=0;i<size;++i)got.push_back(heap[i].v[0]);
 std::sort(got.begin(),got.end());
 assert(std::equal(got.begin(),got.end(),sorted.begin()));
 assert(build(data,64,identity,rows)==1);
 int a=collect(data,64,identity,rows,1,0,0,6,1e-12,false,heap,0);
 assert(a==2 && heap[0].v[0]==36 && heap[1].v[5]==1);
 rows[4]=64;
 assert(collect(data,64,identity,rows,1,0,0,6,1e-12,false,heap,0)<0);
 rows[4]=NAN;
 assert(collect(data,64,identity,rows,1,0,0,6,1e-12,false,heap,0)<0);
 float invalid=NAN;std::memcpy(data,&invalid,4);data[11]=255;
 assert(build(data,2,matrix,rows)<0);

 // A full heap of closer hidden lines must not displace a visible candidate.
 // Check both endpoints, including an out-of-range ID and an unsigned low byte.
 uint8_t mask[0x181]{};
 mask[0x180]=1;
 const Visibility visibility{mask,sizeof(mask)};
 constexpr int count=(limit+3)*2;
 for(int i=0;i<count;++i){
  auto v=data+i*12;
  float xy[]={i%2 ? 1.f : -1.f, i>=count-2 ? .5f : 0.f};
  std::memcpy(v,xy,8);
  const int id=(i<limit*2 || i==limit*2+1) ? 0 : (i==limit*2+3 ? 0x181 : 0x180);
  v[8]=uint8_t(id>>16);v[9]=uint8_t(id>>8);v[10]=uint8_t(id);v[11]=0x46; // Straight line at DWG weight 23.
 }
 assert(scan(data+limit*24,6,identity,0,0,1,false,rows,visibility)==1 && rows[0]==.25);
 int chunks=build(data,count,identity,rows);
 assert(chunks==4);
 assert(collect(data,count,identity,rows,chunks,0,0,1,1e-12,false,heap,0,visibility)==1);
 assert(heap[0].v[0]==.25 && heap[0].v[5]==0);
 assert(collect(data,count,identity,rows,chunks,0,0,1,1e-12,false,heap,0)==limit);
}
