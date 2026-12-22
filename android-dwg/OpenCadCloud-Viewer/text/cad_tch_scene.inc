 bool tchDimension(Dwg_Object* o,Mat m,Dwg_Object_LAYER* layer,uint32_t blockColor){
  if(o->fixedtype!=DWG_TYPE_UNKNOWN_ENT)return false;
  bool match=false;for(unsigned k=0;k<dwg->num_classes;k++)if(dwg->dwg_class[k].number==o->type&&dwg->dwg_class[k].dxfname&&!strcmp(dwg->dwg_class[k].dxfname,"TCH_DIMENSION2"))match=true;
  if(!match)return false;
  cad_tch::Run run;cad_tch::Style style;std::vector<cad_tch::Primitive> plan;Dwg_Object_DIMSTYLE* d=nullptr;Dwg_Object* arrow=nullptr;
  try{
   if(cg_lazy_materialize_unknown(o))throw std::runtime_error("cannot restore dimension data");
   run=cad_tch::decode((unsigned char*)o->unknown_bits,(o->num_unknown_bits+7)/8,o->num_unknown_bits,o->bitsize-(o->size*8-o->num_unknown_bits));
   auto so=dwg_resolve_handle(dwg,run.style);if(!so||so->fixedtype!=DWG_TYPE_DIMSTYLE)throw std::runtime_error("missing style");d=so->tio.object->tio.DIMSTYLE;
   if(d->DIMALT||d->DIMTOL||d->DIMLIM||d->DIMSAH||d->DIMLUNIT!=2)throw std::runtime_error("unsupported style options");
   style.height=d->DIMTXT;style.arrow=d->DIMASZ;style.gap=d->DIMGAP;style.extensionOffset=d->DIMEXO;style.extensionBeyond=d->DIMEXE;
   style.factor=d->DIMLFAC;style.rounding=d->DIMRND;style.tick=d->DIMTSZ;style.scale=d->DIMSCALE;style.decimals=d->DIMDEC;style.zeroSuppression=d->DIMZIN;style.above=d->DIMTAD;style.suppressFirst=d->DIMSE1;style.suppressSecond=d->DIMSE2;
   char* post=nullptr;int allocated=0;if(dwg_dynapi_entity_utf8text(d,"DIMSTYLE","DIMPOST",&post,&allocated,nullptr)&&post)style.post=post;if(allocated)cg_free(post);
   if(d->DIMBLK&&d->DIMBLK->absolute_ref){arrow=dwg_ref_object(dwg,d->DIMBLK);if(!arrow||arrow->fixedtype!=DWG_TYPE_BLOCK_HEADER)throw std::runtime_error("missing arrow block");}
   auto font=dwg_ref_object(dwg,d->DIMTXSTY);if(!font||font->fixedtype!=DWG_TYPE_STYLE)throw std::runtime_error("missing text style");
   plan=cad_tch::layout(run,style);
  }catch(const std::exception& ex){__android_log_print(ANDROID_LOG_INFO,"OpenCadCloudTCH","%llX: %s",(unsigned long long)o->handle.value,ex.what());return false;}
  const uint32_t base=ink;const bool oldSnap=snapExcluded,oldCrossing=leaderCrossing;snapExcluded=true;leaderCrossing=true;
  for(const auto& p:plan){
   ink=resolve(p.role==0?d->DIMCLRD:p.role==1?d->DIMCLRE:d->DIMCLRT,base,blockColor);
   if(p.kind==0)line(m,p.a.x,p.a.y,p.b.x,p.b.y);
   else if(p.kind==1)text(o->tio.entity->tio.POINT,"UNKNOWN_ENT","",m,p.a.x,p.a.y,p.size,p.angle,1,1,2,0,0,p.text.c_str(),d->DIMTXSTY);
   else{double c=cos(p.angle)*p.size,s=sin(p.angle)*p.size;Mat t{c,s,-s,c,p.a.x,p.a.y};
    if(arrow){auto b=arrow->tio.object->tio.BLOCK_HEADER->base_pt;t.x-=t.a*b.x+t.c*b.y;t.y-=t.b*b.x+t.d*b.y;block(arrow,mul(m,t),ink,layer);}
    else triangle(mul(m,t),0,0,1,.15,1,-.15);
   }
  }
  ink=base;snapExcluded=oldSnap;leaderCrossing=oldCrossing;return true;
 }
