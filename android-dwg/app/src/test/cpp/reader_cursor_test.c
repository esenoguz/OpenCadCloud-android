/* Compile with bits.c and the Android allocator flag. Compare the optimized
   cursor and object-reference windows to independent MSB-first reads. */
#include "config.h"
#include "bits.h"
#include <assert.h>
#include <stdint.h>
#include <string.h>
unsigned int loglevel;
void log_error(const char *restrict fmt, ...) { (void)fmt; }
void log_warn(const char *restrict fmt, ...) { (void)fmt; }
void logger(const unsigned level,const char *restrict fmt, ...) { (void)level; (void)fmt; }

static unsigned readByte(const unsigned char* p,unsigned bit){
  return ((p[0]<<bit)|(p[1]>>(8-bit)))&255;
}
int main(void){
  unsigned char buf[24];
  Bit_Chain chain={0};
  chain.chain=buf;
  chain.from_version=R_2018;
  for(unsigned k=0;k<65536;k++)for(unsigned bit=0;bit<8;bit++){
    buf[0]=k>>8;buf[1]=k;
    unsigned expected=readByte(buf,bit);
    chain.size=2;
    chain.byte=0;chain.bit=bit;
    assert(bit_read_B(&chain)==(expected>>7));
    assert(chain.byte*8+chain.bit==bit+1);
    chain.byte=0;chain.bit=bit;
    assert(bit_read_BB(&chain)==(expected>>6));
    assert(chain.byte*8+chain.bit==bit+2);
    chain.byte=0;chain.bit=bit;
    assert(bit_read_RC(&chain)==expected);
    assert(chain.byte==1 && chain.bit==bit);
  }
  for(unsigned bit=0;bit<8;bit++)for(unsigned len=0;len<=8;len++)
    for(unsigned code=0;code<15;code++)for(unsigned extra=0;extra<10;extra++){
      unsigned head=code*16+len;
      for(unsigned i=0;i<sizeof buf;i++)buf[i]=i*179+len*11+extra;
      buf[0]=head>>bit;
      buf[1]=(head<<(8-bit))|(buf[1]>>bit);
      uint64_t expected=0;
      for(unsigned i=0;i<len;i++)expected=(expected<<8)|readByte(buf+1+i,bit);
      chain.byte=0;chain.bit=bit;chain.size=1+len+(bit!=0)+extra;
      Dwg_Handle h={0};
      assert(!bit_read_H(&chain,&h));
      assert(h.code==code && h.size==len && h.value==expected);
      assert(chain.byte==len+1 && chain.bit==bit);
    }
  chain.size=1;chain.byte=0;chain.bit=7;buf[0]=1;
  assert(bit_read_BB(&chain)==2 && chain.byte==1 && chain.bit==1);
  chain.byte=0;chain.bit=1;
  assert(!bit_read_RC(&chain) && chain.byte==0 && chain.bit==1);
  chain.byte=0;chain.bit=0;buf[0]=0xff;Dwg_Handle h={0};
  assert(bit_read_H(&chain,&h)==DWG_ERR_INVALIDHANDLE);
  return 0;
}
