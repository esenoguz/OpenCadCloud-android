/* OpenCadCloud: indexed AcDs payload extraction, shared by Android and server.
 * Read documented segment/data pointers, never pair blobs by encounter order.
 * Layout reference: ACadSharp v3.8.0 DwgPrototype1bReader (MIT), ODA DWG spec.
 * This file is distributed with the surrounding LibreDWG GPLv3+ sources.
 */
#ifndef CG_ACDS_PAYLOAD_H
#define CG_ACDS_PAYLOAD_H
#include <stdint.h>
#include <stddef.h>
#include <stdlib.h>
#include <string.h>
typedef int (*cg_acds_sink)(void*, uint64_t, const unsigned char*, size_t);
static uint32_t cg_ds32(const unsigned char *p) {
 return (uint32_t)p[0]|(uint32_t)p[1]<<8|(uint32_t)p[2]<<16|(uint32_t)p[3]<<24;
}
static uint64_t cg_ds64(const unsigned char *p) {
 return cg_ds32(p)|((uint64_t)cg_ds32(p+4)<<32);
}
static int cg_ds_span(size_t size,uint64_t offset,uint64_t length) {
 return offset<=size && length<=size-offset;
}
static const unsigned char *cg_ds_segment(const unsigned char *data,size_t size,
 size_t table,uint32_t count,uint32_t index,const char *name,size_t *offset) {
 uint64_t pos;
 if(index>=count)return NULL;
 pos=cg_ds64(data+table+(size_t)index*12);
 if(!cg_ds_span(size,pos,48))return NULL;
 if(data[pos]!=0xac || data[pos+1]!=0xd5 || memcmp(data+pos+2,name,6)
    || cg_ds32(data+pos+8)!=index)return NULL;
 *offset=(size_t)pos;return data+pos;
}
static int cg_acds_visit(const unsigned char *data,size_t size,cg_acds_sink sink,void *ctx) {
 size_t table,idxpos;uint32_t count,idx,count_entries;const unsigned char *segment;
 int errors=0;
 if(size<72)return -1;
 table=cg_ds32(data+24);count=cg_ds32(data+32);idx=cg_ds32(data+40);
 if(!cg_ds_span(size,table,48) || !cg_ds_span(size,table+48,(uint64_t)count*12))return -1;
 table+=48;
 segment=cg_ds_segment(data,size,table,count,idx,"datidx",&idxpos);
 if(!segment || !cg_ds_span(size,idxpos,56))return -1;
 count_entries=cg_ds32(segment+48);
 if(!cg_ds_span(size,idxpos+56,(uint64_t)count_entries*12))return -1;
 for(uint32_t i=0;i<count_entries;i++) {
  const unsigned char *entry=data+idxpos+56+(size_t)i*12;
  uint32_t si=cg_ds32(entry),relative=cg_ds32(entry+4),length;
  size_t pos;uint64_t record,end,header,ref,owner;unsigned char *joined=NULL;
  const unsigned char *payload;
  if(!si)continue;
  segment=cg_ds_segment(data,size,table,count,si,"_data_",&pos);
  if(!segment){errors++;continue;}
  end=(uint64_t)pos+cg_ds32(segment+16);
  header=(uint64_t)pos+48+relative;
  ref=(uint64_t)pos+((uint64_t)cg_ds32(segment+36)<<4);
  if(end>size || header>end || end-header<20 || ref>end){errors++;continue;}
  owner=cg_ds64(data+header+8);
  record=ref+cg_ds32(data+header+16);
  if(record>end || end-record<4){errors++;continue;}
  length=cg_ds32(data+record);payload=data+record+4;
  if(length==0xbb106bb1) {
   uint64_t total;uint32_t pages;size_t copied=0;int valid=1;
   if(end-record<36){errors++;continue;}
   total=cg_ds64(data+record+4);pages=cg_ds32(data+record+12);
   if(!total || total>size || total>UINT32_MAX || (uint64_t)pages*8>end-record-36){errors++;continue;}
   joined=(unsigned char*)malloc((size_t)total);
   if(!joined)return -1;
   for(uint32_t p=0;p<pages;p++) {
    size_t bp;uint32_t bi=cg_ds32(data+record+36+(size_t)p*8);
    const unsigned char *blob=cg_ds_segment(data,size,table,count,bi,"blob01",&bp);
    uint64_t start,bytes;
    if(!blob || !cg_ds_span(size,bp,80)){valid=0;break;}
    start=cg_ds64(blob+56);bytes=cg_ds64(blob+72);
    if(cg_ds64(blob+48)!=total || cg_ds32(blob+64)!=p || cg_ds32(blob+68)!=pages
       || start!=copied || bytes>total-copied || !cg_ds_span(size,bp+80,bytes)){valid=0;break;}
    memcpy(joined+copied,blob+80,(size_t)bytes);copied+=(size_t)bytes;
   }
   if(!valid || copied!=total){free(joined);errors++;continue;}
   payload=joined;length=(uint32_t)total;
  } else if(length>end-record-4){errors++;continue;}
  if(length>=15 && (!memcmp(payload,"ACIS BinaryFile",15) || !memcmp(payload,"ASM BinaryFile",14)))
   errors+=sink(ctx,owner,payload,length)!=0;
  free(joined);
 }
 return errors;
}
#ifndef CG_ACDS_STANDALONE
static int cg_acds_attach(void *context,uint64_t handle,const unsigned char *bytes,size_t size) {
 Dwg_Data *dwg=(Dwg_Data*)context;
 Dwg_Object *object=dwg_resolve_handle(dwg,handle);
 Dwg_Entity_3DSOLID *solid;unsigned char *copy;
 if(!object || object->supertype!=DWG_SUPERTYPE_ENTITY || !dwg_obj_is_3dsolid(object)
    || !object->tio.entity->has_ds_data)return 1;
 solid=object->tio.entity->tio._3DSOLID;
 if(solid->acis_data && solid->sab_size==size && !memcmp(solid->acis_data,bytes,size))return 0;
 if(solid->acis_data)return 1; /* conflicting payload must not silently win */
 copy=(unsigned char*)malloc(size);if(!copy)return 1;
 memcpy(copy,bytes,size);solid->acis_data=copy;solid->sab_size=(BITCODE_BL)size;
 solid->version=2;solid->acis_empty=0;return 0;
}
#endif
#endif
