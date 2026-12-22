#include "scene/placement_style.h"
#include <cassert>
#include <initializer_list>

int main(){
  Dwg_Object_LAYER zero{},red{},blue{};
  red.color.flag=blue.color.flag=0x80;
  red.color.rgb=0xff0000;
  blue.color.rgb=0xff;
  auto palette=[](unsigned index){return 1000u+index;};
  Dwg_Color c{};
  {
    Dwg_Object_Ref reference{};
    Dwg_Color source{};
    source.flag=0x40;
    source.handle=&reference;
    source.index=256;
    Dwg_Object object{};
    Dwg_Object_Object payload{};
    Dwg_Object_DBCOLOR book{};
    int calls=0;
    auto lookup=[&](BITCODE_H ref){
      assert(ref==&reference);
      ++calls;
      return &object;
    };
    auto ink=[&]{return placementColor(placementBookColor(source,lookup),123,456,palette);};
    assert(ink()==123);
    object.supertype=DWG_SUPERTYPE_OBJECT;
    object.fixedtype=DWG_TYPE_DBCOLOR;
    assert(ink()==123);
    object.tio.object=&payload;
    assert(ink()==123);
    payload.tio.DBCOLOR=&book;
    book.color.method=DWG_COLOR_METHOD_ACI;
    book.color.rgb=0xc2112233;
    book.color.handle=&reference;
    book.color.flag=0x40;
    assert(ink()==0x112233 && calls==4);
    book.color.method=DWG_COLOR_METHOD_BYBLOCK;
    assert(ink()==456);
    object.supertype=DWG_SUPERTYPE_ENTITY;
    assert(ink()==123);
    source.handle=nullptr;
    assert(ink()==123 && calls==6);
  }
  for(auto parent:{&red,&blue}){
    auto layer=placementLayer(&zero,parent,true);
    assert(layer==parent && placementLayer(&red,parent,false)==&red);
    auto ink=placementColor(layer->color,0,0,palette);
    assert(ink==parent->color.rgb);
    c.method=DWG_COLOR_METHOD_BYLAYER;
    assert(placementColor(c,ink,42,palette)==ink);
    c.method=DWG_COLOR_METHOD_BYBLOCK;
    assert(placementColor(c,ink,42,palette)==42);
    assert(!placementHidden(layer));
    parent->off=1;
    assert(placementHidden(layer));
    parent->off=0;
    parent->frozen=1;
    assert(placementHidden(layer));
    parent->frozen=0;
    parent->color.index=-1;
    assert(placementHidden(layer));
  }
  assert(placementLayer(&zero,nullptr,true)==&zero && !placementHidden(nullptr));
  c.method=DWG_COLOR_METHOD_TRUECOLOR;
  for(unsigned index:{0u,7u,23u,256u}){
    c.rgb=index;
    assert(placementColor(c,11,22,palette)==(index==0?22:index==7?0x1ffffff:index==256?11:1023));
  }
  c.flag=0x80;
  c.rgb=0;
  assert(placementColor(c,11,22,palette)==0);
  c.rgb=0xffffff;
  assert(placementColor(c,11,22,palette)==0xffffff);
}
