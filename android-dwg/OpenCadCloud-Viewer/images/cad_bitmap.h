#pragma once
#include "cad_ole.h"
namespace cad_ole {
struct Bitmap{uint32_t width,height;Bytes rgba;};
inline Bitmap bitmap(View source){
 if(source.u16(0)!=0x4d42||source.u32(14)<40||source.u16(26)!=1)throw std::runtime_error("Unsupported saved BMP header");
 int32_t width=source.i32(18),height=source.i32(22);uint32_t compression=source.u32(30),bits=source.u16(28),offset=source.u32(10);
 if(width<=0||height==0||height==INT32_MIN||uint64_t(width)*std::abs(int64_t(height))>32*1024*1024)throw std::runtime_error("Saved BMP exceeds pixel budget");
 // Standard 32-bit BI_BITFIELDS without alpha has the same byte layout
 // as BGRX. Reject other masks instead of interpreting them as RGB.
 const bool bgrx = compression == 3 && bits == 32 && source.u32(14) == 40 &&
                   offset == 66 && source.u32(54) == 0xff0000 &&
                   source.u32(58) == 0xff00 && source.u32(62) == 0xff;
 if ((compression != 0 && !bgrx) ||
     (bits!=1 && bits!=4 && bits!=8 && bits!=16 && bits!=24 && bits!=32))
  throw std::runtime_error("Unsupported saved BMP compression/pixel format");
 uint32_t rows=uint32_t(std::abs(int64_t(height)));size_t stride=((size_t(width)*bits+31)/32)*4;source.check(offset,stride*rows);
 uint32_t palette=source.u32(46);if(bits<=8){if(!palette)palette=1u<<bits;if(palette>(1u<<bits))throw std::runtime_error("Invalid BMP palette count");source.check(14+source.u32(14),size_t(palette)*4);}
 if(uint64_t(offset)<14ull+source.u32(14)+(bits<=8?uint64_t(palette)*4:0))throw std::runtime_error("BMP pixels overlap header/palette");
 Bitmap out{uint32_t(width),rows,Bytes(size_t(width)*rows*4)};
 for(uint32_t y=0;y<rows;y++)for(uint32_t x=0;x<uint32_t(width);x++){
  size_t p=offset+stride*(height>0?rows-1-y:y),dst=(size_t(y)*width+x)*4;
  if (bits == 16) {
   // BI_RGB uses BGR555. Its high bit is padding, never transparency.
   const auto value = source.u16(p + 2*x);
   for (unsigned channel=0; channel<3; ++channel)
    out.rgba[dst+channel] = ((value >> (10-5*channel)) & 31) * 255 / 31;
   out.rgba[dst+3] = 255;
   continue;
  }
  if(bits<=8){uint32_t index=bits==8?source.data[p+x]:bits==4?(source.data[p+x/2]>>(x%2?0:4))&15:(source.data[p+x/8]>>(7-x%8))&1;
   if(index>=palette)throw std::runtime_error("BMP palette index outside table");p=14+source.u32(14)+size_t(index)*4;
  }else p+=size_t(x)*(bits/8);
  out.rgba[dst]=source.data[p+2];out.rgba[dst+1]=source.data[p+1];out.rgba[dst+2]=source.data[p];out.rgba[dst+3]=255;
 }
 return out;
}
}
