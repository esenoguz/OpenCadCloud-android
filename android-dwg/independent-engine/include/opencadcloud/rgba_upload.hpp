#pragma once
#include <cstddef>
#include <cstdint>
#include <stdexcept>
namespace opencadcloud::independent {
// Converts an owned staging copy of encoded UNORM straight RGBA8 to premultiplied
// RGBA8 before filtering. This is not a linear-light color-space conversion.
// Original font/image bytes must not be passed as mutable staging storage.
inline void premultiply_rgba_upload(std::uint8_t* bytes,std::size_t size) {
 if(size%4||size>32u*1024u*1024u||(!bytes&&size))
  throw std::invalid_argument("RGBA upload buffer");
 for(std::size_t i=0;i<size;i+=4){
  const unsigned alpha=bytes[i+3];
  for(std::size_t c=0;c<3;++c)bytes[i+c]=std::uint8_t((unsigned(bytes[i+c])*alpha+127)/255);
 }
}
}
