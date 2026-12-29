#pragma once
#include <cstdint>
#include <cstring>
#if defined(__aarch64__)
#include <arm_acle.h>
#include <sys/auxv.h>
#include <asm/hwcap.h>

inline bool hasSectionCrc(){return (getauxval(AT_HWCAP)&HWCAP_CRC32)!=0;}

// IEEE CRC32, with the same running seed and final complement as java.util.zip.
__attribute__((target("crc"),noinline))
inline uint32_t sectionCrc(uint32_t seed,const uint8_t* p,size_t bytes){
  uint32_t crc=~seed;
  while(bytes>=8){
    uint64_t word;
    std::memcpy(&word,p,sizeof(word));
    crc=__crc32d(crc,word);
    p+=8;
    bytes-=8;
  }
  while(bytes--)crc=__crc32b(crc,*p++);
  return ~crc;
}
#endif
