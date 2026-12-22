/* Link with the Android reader's bits.c using section garbage collection. */
#include "config.h"
#include "bits.h"
#include <assert.h>
#include <stdint.h>
#include <string.h>

unsigned int loglevel;
static unsigned warnings;
void log_error(const char *restrict fmt, ...) { (void)fmt; }
void log_warn(const char *restrict fmt, ...) { (void)fmt; ++warnings; }
void logger(const unsigned level,const char *restrict fmt, ...) { (void)level; (void)fmt; }

static uint16_t reference(uint16_t value,const unsigned char *p,size_t length){
  while(length--){
    value^=*p++;
    for(int bit=0;bit<8;bit++)
      value=(value>>1)^((value&1)?0xa001:0);
  }
  return value;
}
int main(void){
  unsigned char buf[4120];
  uint32_t state=42;
  for(size_t i=0;i<sizeof(buf);i++){
    state=state*1664525u+1013904223u;
    buf[i]=state>>24;
  }
  assert(bit_calc_CRC(0,(unsigned char*)"123456789",9)==0xbb3d);
  for(int at=0;at<8;at++){
    for(int n=0;n<=4096;n+=n<256?1:17){
      uint16_t seed=(uint16_t)(at*31013u+n*47u);
      assert(bit_calc_CRC(seed,buf+at,n)==reference(seed,buf+at,n));
    }
    for(int n=0;n<80;n++){
      Bit_Chain chain={0};
      chain.chain=buf;chain.size=at+n+2;chain.byte=at+n;
      uint16_t crc=reference(0xc0c1,buf+at,n);
      buf[at+n]=crc&255;buf[at+n+1]=crc>>8;
      assert(bit_check_CRC(&chain,at,0xc0c1)==1);
      assert(chain.byte==chain.size && chain.bit==0);
      chain.byte=at+n;buf[at+n]^=1;
      assert(!bit_check_CRC(&chain,at,0xc0c1));
      assert(chain.byte==chain.size);
    }
  }
  return 0;
}
