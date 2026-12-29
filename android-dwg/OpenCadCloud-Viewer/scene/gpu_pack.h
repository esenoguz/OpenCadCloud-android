#pragma once
#include <cstdint>
#include <cstring>
#include <algorithm>
inline void cg_pack_vertices(const unsigned char* s,unsigned char* p,unsigned char* c,int count){for(int i=0;i<count;i++){memcpy(p+int64_t(i)*8,s+int64_t(i)*12,8);memcpy(c+int64_t(i)*4,s+int64_t(i)*12+8,4);}}
inline void cg_pack_repeat(uint32_t* p,int count,uint32_t value){std::fill_n(p,count,value);}
