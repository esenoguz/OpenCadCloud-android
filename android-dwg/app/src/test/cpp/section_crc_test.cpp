#include "vulkan/section_crc.h"
#include <cassert>
#include <vector>

#if defined(__aarch64__)
static uint32_t reference(uint32_t seed,const uint8_t* p,size_t length){
  uint32_t crc=~seed;
  for(size_t i=0;i<length;++i){
    crc^=p[i];
    for(int j=0;j<8;++j)crc=(crc>>1)^((crc&1)?0xedb88320u:0u);
  }
  return ~crc;
}
#endif

int main(){
#if defined(__aarch64__)
  if(!hasSectionCrc())return 77;
  assert(sectionCrc(0,reinterpret_cast<const uint8_t*>("123456789"),9)==0xcbf43926);
  std::vector<uint8_t> data(524317);
  for(size_t i=0;i<data.size();++i)data[i]=uint8_t(i*31+i/53);
  for(size_t off=0;off<8;off++){
    auto p=data.data()+off;
    for(size_t n=0;n<=257;++n){
      uint32_t seed=0x87654321u+n;
      assert(sectionCrc(seed,p,n)==reference(seed,p,n));
    }
    auto n=data.size()-off;
    auto prefix=sectionCrc(0,p,262144);
    assert(sectionCrc(prefix,p+262144,n-262144)==reference(0,p,n));
    auto original=sectionCrc(0,p,n);
    p[n-1]^=1;
    assert(sectionCrc(0,p,n)!=original);
    p[n-1]^=1;
  }
#endif
}
