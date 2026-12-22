#pragma once
#include <cstdint>
#include <cstdlib>
extern "C" {
#include "dwg.h"
}

// Follow at most one color book reference. Partially decoded objects can
// retain a type tag even when their payload is absent.
template<class Lookup>
inline const Dwg_Color& placementBookColor(const Dwg_Color& c,Lookup lookup){
  if((c.flag&0x40) && c.handle){
    const auto* object=lookup(c.handle);
    if(object && object->supertype==DWG_SUPERTYPE_OBJECT &&
       object->fixedtype==DWG_TYPE_DBCOLOR && object->tio.object &&
       object->tio.object->tio.DBCOLOR)
      return object->tio.object->tio.DBCOLOR->color;
  }
  return c;
}

// Resolve placement state on each visit, even for reused curve samples.
inline Dwg_Object_LAYER* placementLayer(Dwg_Object_LAYER* own,Dwg_Object_LAYER* parent,bool zero){
  return parent && zero ? parent : own;
}
inline bool placementHidden(const Dwg_Object_LAYER* layer){
  return layer && (layer->off || layer->frozen || layer->color.index<0);
}

template<class Palette>
inline uint32_t placementColor(const Dwg_Color& c,uint32_t layer,uint32_t blockColor,Palette palette){
  if(c.flag&0x80)return c.rgb&0xffffff; // ENC explicit RGB, including black.
  if(c.method==DWG_COLOR_METHOD_ACI)return c.rgb&0xffffff; // Library CMC wire method 0xc2.
  if(c.method==DWG_COLOR_METHOD_BYLAYER)return layer;
  if(c.method==DWG_COLOR_METHOD_BYBLOCK)return blockColor;
  // Wire method 0xc3 stores an ACI index, despite LibreDWG's enum name.
  // bit_read_CMC recalculates c.index from RGB, so use the original low byte.
  if(c.method==DWG_COLOR_METHOD_TRUECOLOR){auto index=c.rgb&0xffff;return index==256?layer:index==0?blockColor:index==7?0x1ffffff:palette(index);}
  if(c.method==DWG_COLOR_METHOD_FGCOLOR)return 0x1ffffff;
  if(c.index==256)return layer;
  if(c.index==0)return blockColor;
  if(c.index==7)return 0x1ffffff; // ACI 7 follows the background; explicit white does not.
  return palette(std::abs((int)c.index));
}
