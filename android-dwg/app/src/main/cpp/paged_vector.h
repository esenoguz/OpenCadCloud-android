#pragma once
#include <vector>
#include <string>
#include <stdexcept>
#include <sys/mman.h>
#include <unistd.h>
#include <fcntl.h>
#include <cstdlib>
// Append-only, lossless temporary storage. Resident working set is one chunk.
template<class T> class PagedVector {
 static constexpr size_t N=65536;
 std::vector<T*> chunks;size_t length=0;int fd=-1;
 public:
 PagedVector()=default;PagedVector(const PagedVector&)=delete;
 ~PagedVector(){clear();if(fd>=0)close(fd);}
 void open(const std::string& path){std::string name=path+"-XXXXXX";std::vector<char> p(name.begin(),name.end());p.push_back(0);fd=mkstemp(p.data());if(fd<0)throw std::runtime_error("Cannot create paged geometry");unlink(p.data());}
 size_t size()const{return length;}
 void push_back(const T& t){
  size_t c=length/N;
  if(c==chunks.size()){
   if(fd<0||ftruncate(fd,(c+1)*N*sizeof(T))||fallocate(fd,0,c*N*sizeof(T),N*sizeof(T)))throw std::runtime_error("Paged geometry storage full");
   auto p=mmap(nullptr,N*sizeof(T),PROT_READ|PROT_WRITE,MAP_SHARED,fd,c*N*sizeof(T));if(p==MAP_FAILED)throw std::runtime_error("Cannot map geometry page");
   if(c)madvise(chunks.back(),N*sizeof(T),MADV_DONTNEED);chunks.push_back(static_cast<T*>(p));
  }
  chunks[c][length%N]=t;length++;
 }
 void clear(){for(auto p:chunks)munmap(p,N*sizeof(T));chunks.clear();length=0;if(fd>=0)ftruncate(fd,0);}
 void shrink_to_fit(){}
 struct Iterator {PagedVector* v;size_t i;T& operator*(){return v->chunks[i/N][i%N];}Iterator& operator++(){++i;if(i%N==0)madvise(v->chunks[i/N-1],N*sizeof(T),MADV_DONTNEED);return *this;}bool operator!=(const Iterator& b)const{return i!=b.i;}};
 Iterator begin(){return {this,0};}Iterator end(){return {this,length};}
};
