#include "palette.h"
/* Isolated annotation producer. Output is an untrusted donor until the gate passes. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <stdint.h>
#include <time.h>
#include <unistd.h>
#include "dwg.h"
#include "dwg_api.h"
#include "box_note.h"
#include "batch.h"
#include "ac15_append.h"
#include "output_layer.h"
extern int cg_block_json(Dwg_Data *,const char *);
extern int cg_layer_json(Dwg_Data *,const char *);
extern int cg_model_json(Dwg_Data *,const char *);
extern int cg_annotation_headers_only;
extern uint64_t cg_annotation_target;
extern int cg_ac21_donor_sections(Dwg_Data *,const char *);

// Standalone text is written before its frame, in the opposite order to cloud notes.
// Recheck the pair on the actual input file before allowing either operation.
static Dwg_Object *text_frame(Dwg_Data *dwg, Dwg_Object *text) {
  if(!text || text->fixedtype!=DWG_TYPE_MTEXT || !text->handle.value ||
     text->handle.value==UINT64_MAX)return NULL;
  Dwg_Object *frame=dwg_resolve_handle_silent(dwg,text->handle.value+1);
  if(!frame || frame->fixedtype!=DWG_TYPE_LWPOLYLINE)return NULL;
  Dwg_Object_Entity *a=text->tio.entity,*b=frame->tio.entity;
  if(!a || !b || a->entmode!=2 || b->entmode!=2 || !a->layer || !b->layer ||
     a->layer->absolute_ref!=b->layer->absolute_ref || a->color.index!=b->color.index)return NULL;
  Dwg_Entity_LWPOLYLINE *p=b->tio.LWPOLYLINE;
  Dwg_Entity_MTEXT *m=a->tio.MTEXT;
  if(!p || !m || !p->points || p->num_points!=4 || !(p->flag&512) ||
     p->num_bulges || p->num_widths || p->const_width || p->elevation ||
     m->attachment!=5 || m->ins_pt.z!=0)return NULL;
  BITCODE_2RD *v=p->points;
  double width=fabs(v[2].x-v[0].x),height=fabs(v[2].y-v[0].y);
  if(!(width>0 && height>0 && isfinite(width) && isfinite(height)) ||
     v[1].x!=v[2].x || v[1].y!=v[0].y || v[3].x!=v[0].x || v[3].y!=v[2].y ||
     m->ins_pt.x!=(v[0].x+v[2].x)*.5 || m->ins_pt.y!=(v[0].y+v[2].y)*.5 ||
     m->rect_width!=width*.8 || (dwg->header.version>=R_2007 && m->rect_height!=height*.8))return NULL;
  Dwg_Object *layer=dwg_resolve_handle_silent(dwg,a->layer->absolute_ref);
  if(!layer || layer->fixedtype!=DWG_TYPE_LAYER)return NULL;
  Dwg_Object_LAYER *l=layer->tio.object->tio.LAYER;
  if(l->locked || l->off || l->frozen)return NULL;
  char *name=NULL;int allocated=0;
  int match=dwg_dynapi_entity_utf8text(l,"LAYER","name",&name,&allocated,NULL) &&
            name && (!strcasecmp(name,OCC_TEXT) || !strcasecmp(name,"OpenCadCloud"));
  if(allocated)free(name);
  if(!match)return NULL;
  char *value=NULL;allocated=0;
  const char *prefix="{\\fArial|b0|i0;\\W1;\\Q0;";
  match=dwg_dynapi_entity_utf8text(m,"MTEXT","text",&value,&allocated,NULL) &&
        value && !strncmp(value,prefix,strlen(prefix));
  if(allocated)free(value);
  return match?frame:NULL;
}

static Dwg_Object *markup_pair(Dwg_Data *dwg,Dwg_Object *o) {
  if(!o || o->fixedtype!=DWG_TYPE_LWPOLYLINE)return NULL;
  Dwg_Entity_LWPOLYLINE *p=o->tio.entity->tio.LWPOLYLINE;
  if(p->num_points!=32 || !p->points || p->num_bulges!=32 || !p->bulges || !(p->flag&512))return NULL;
  for(unsigned j=0;j<32;j++)if(fabs(p->bulges[j]-0.414213562373095)>1e-8)return NULL;
  Dwg_Object *t=dwg_resolve_handle_silent(dwg,o->handle.value+1);
  if(!t || t->fixedtype!=DWG_TYPE_MTEXT)return NULL;
  char *text=NULL;int allocated=0;
  if(!dwg_dynapi_entity_utf8text(t->tio.entity->tio.MTEXT,"MTEXT","text",&text,&allocated,NULL) || !text)return NULL;
  const char *prefix="{\\fArial|b0|i0;\\W1;\\Q0;";
  int match=!strncmp(text,prefix,strlen(prefix));if(allocated)free(text);
  return match?t:NULL;
}

/* Only private, identity-transform blocks containing exactly our annotation pair. */
static int group_info(Dwg_Data *d,Dwg_Object *cloud,uint64_t group[4]) {
  memset(group,0,4*sizeof(uint64_t));
  Dwg_Object *model=dwg_model_space_object(d);
  if(cloud->tio.entity->entmode==2)return 1;
  if(!cloud->tio.entity->ownerhandle)return 0;
  uint64_t owner=cloud->tio.entity->ownerhandle->absolute_ref;
  if(owner==model->handle.value)return 1;
  Dwg_Object *o=dwg_resolve_handle_silent(d,owner);
  if(!o || o->fixedtype!=DWG_TYPE_BLOCK_HEADER)return 0;
  Dwg_Object_BLOCK_HEADER *b=o->tio.object->tio.BLOCK_HEADER;
  char *name=NULL;int allocated=0;
  int named=dwg_dynapi_entity_utf8text(b,"BLOCK_HEADER","name",&name,&allocated,NULL) && name && !strncmp(name,"CGMARKUP_",9);
  if(allocated)free(name);
  if(!named || (d->header.version!=R_2000 && b->num_owned!=2) || !b->block_entity || !b->endblk_entity || b->num_inserts!=1)return 0;
  if(d->header.version==R_2000) {
    Dwg_Object *first=get_first_owned_entity(o), *second=first?get_next_owned_entity(o,first):NULL;
    if(first!=cloud || !second || second->handle.value!=cloud->handle.value+1 || get_next_owned_entity(o,second))return 0;
  } else if(!b->entities[0] || !b->entities[1] || b->entities[0]->absolute_ref!=cloud->handle.value || b->entities[1]->absolute_ref!=cloud->handle.value+1)return 0;
  Dwg_Object *ref=dwg_ref_object(d,b->inserts[0]);
  if(!ref || ref->fixedtype!=DWG_TYPE_INSERT)return 0;
  Dwg_Entity_INSERT *ins=ref->tio.entity->tio.INSERT;
  if(!ins->block_header || ins->block_header->absolute_ref!=owner || ins->rotation!=0 ||
      ins->ins_pt.x!=0 || ins->ins_pt.y!=0 || ins->ins_pt.z!=0 || ins->scale.x!=1 || ins->scale.y!=1 || ins->scale.z!=1)return 0;
  unsigned found=0;Dwg_Object_BLOCK_HEADER *m=model->tio.object->tio.BLOCK_HEADER;
  if(d->header.version==R_2000) {
    unsigned steps=0;
    for(Dwg_Object *e=get_first_owned_entity(model);e && steps++<d->num_objects;e=get_next_owned_entity(model,e))if(e==ref)found++;
  } else for(unsigned i=0;i<m->num_owned;i++)if(m->entities[i] && m->entities[i]->absolute_ref==ref->handle.value)found++;
  if(found!=1)return 0;
  group[0]=owner;group[1]=b->block_entity->absolute_ref;group[2]=b->endblk_entity->absolute_ref;group[3]=ref->handle.value;
  return 1;
}
static void remove_model_refs(Dwg_Object_BLOCK_HEADER *b,uint64_t a,uint64_t c) {
  unsigned n=0;
  for(unsigned i=0;i<b->num_owned;i++) {
    Dwg_Object_Ref *r=b->entities[i];
    if(r && (r->absolute_ref==a || r->absolute_ref==c))continue;
    b->entities[n++]=r;
  }
  b->num_owned=n;
}
/* Read on demand in the isolated writer process, never during scene preparation.
 * Match the cloud geometry and text format emitted by this writer (including v1.1.1).
 * Do not misclassify arbitrary drawing MTEXT as application annotations. */
int cg_annotation_list(const char *input, const char *output) {
  Dwg_Data dwg={0};
  FILE *signature=fopen(input,"rb");char magic[6]={0};
  if(!signature)return 1;
  size_t magic_size=fread(magic,1,6,signature);fclose(signature);
  cg_annotation_headers_only=magic_size==6 && !memcmp(magic,"AC1015",6)?0:2;
  int read_error=dwg_read_file(input,&dwg);
  cg_annotation_headers_only=0;
  if(read_error>=DWG_ERR_CRITICAL) {dwg_free(&dwg);return 1;}
  FILE *f=fopen(output,"w");
  if(!f){dwg_free(&dwg);return 2;}
  fputs("[",f);unsigned count=0;
  for(unsigned i=0;i<dwg.num_objects;i++) {
    Dwg_Object *o=&dwg.object[i];
    Dwg_Object *frame=text_frame(&dwg,o);
    Dwg_Object *t=frame?o:markup_pair(&dwg,o);
    uint64_t group[4]={0};
    if(!t || (!frame && !group_info(&dwg,o,group)))continue;
    Dwg_Entity_LWPOLYLINE *p=(frame?frame:o)->tio.entity->tio.LWPOLYLINE;
    char *text=NULL;int allocated=0;
    if(!dwg_dynapi_entity_utf8text(t->tio.entity->tio.MTEXT,"MTEXT","text",&text,&allocated,NULL) || !text)continue;
    const char *prefix="{\\fArial|b0|i0;\\W1;\\Q0;";
    if(strncmp(text,prefix,strlen(prefix))) {if(allocated)free(text);continue;}
    long long created_at=0;
    if(group[0]) {
      Dwg_Object *header=dwg_resolve_handle_silent(&dwg,group[0]);
      char *name=NULL;int name_allocated=0;
      if(header && dwg_dynapi_entity_utf8text(header->tio.object->tio.BLOCK_HEADER,"BLOCK_HEADER","name",&name,&name_allocated,NULL) && name) {
        const char *stamp=strstr(name,"_T");char *end=NULL;
        if(stamp) {long long value=strtoll(stamp+2,&end,10);if(end && !*end && value>0 && value<253402300800LL)created_at=value;}
      }
      if(name_allocated)free(name);
    }
    if(count++)fputc(',',f);
    fprintf(f,"{\"createdAt\":%lld,\"mtext\":%s,",created_at,frame?"true":"false");
    double x=p->points[0].x,y=p->points[0].y;
    double end_x=p->points[frame?2:8].x,end_y=p->points[frame?2:16].y;
    fprintf(f,"\"handle\":\"%llX\",\"rect\":[%.17g,%.17g,%.17g,%.17g],\"color\":%d,\"note\":\"",
      (unsigned long long)o->handle.value,fmin(x,end_x),fmin(y,end_y),
      fabs(end_x-x),fabs(end_y-y),o->tio.entity->color.index);
    for(const unsigned char *s=(const unsigned char*)text;*s;s++) {
      if(*s=='"'||*s=='\\')fputc('\\',f);
      if(*s<32)fprintf(f,"\\u%04x",*s);else fputc(*s,f);
    }
    fputs("\"}",f);if(allocated)free(text);
  }
  fputs("]",f);int failed=ferror(f);fclose(f);dwg_free(&dwg);return failed?3:0;
}

static double number(const char *s) {
  char *end; double v = strtod(s, &end);
  if (*end || !isfinite(v)) { fprintf(stderr, "Invalid coordinate\n"); exit(2); }
  return v;
}
/* Return an editable shared layer without changing the drawing's current layer. */
int cg_output_layer(Dwg_Data *d,const char *output,uint64_t *handle,uint64_t *control,int *created) {
  unsigned count=d->num_objects;
  Dwg_Object_LAYER *base=NULL;
  for(unsigned i=0;i<count;i++) {
    Dwg_Object *o=&d->object[i];
    if(o->fixedtype==DWG_TYPE_LAYER_CONTROL)*control=o->handle.value;
    if(o->fixedtype!=DWG_TYPE_LAYER)continue;
    Dwg_Object_LAYER *layer=o->tio.object->tio.LAYER;
    char *name=NULL;int allocated=0;
    if(dwg_dynapi_entity_utf8text(layer,"LAYER","name",&name,&allocated,NULL) && name) {
      if(!strcmp(name,"0"))base=layer;
      if(!strcasecmp(name,output)) {
        if(allocated)free(name);
        if(layer->off || layer->frozen || layer->locked)return 1;
        *handle=o->handle.value;
        return !*handle;
      }
    }
    if(allocated)free(name);
  }
  if(!*control || !base)return 1;
  Dwg_Object_LAYER *layer=dwg_add_LAYER(d,output);if(!layer)return 1;
  layer->color.index=1;layer->color.method=0xc3;layer->color.rgb=0xc3000001;layer->linewt=dxf_revcvt_lweight(100);
  if(base->plotstyle)layer->plotstyle=dwg_add_handleref(d,5,base->plotstyle->absolute_ref,NULL);
  if(base->ltype)layer->ltype=dwg_add_handleref(d,5,base->ltype->absolute_ref,NULL);
  *handle=d->object[layer->parent->objid].handle.value;*created=1;
  return !*handle;
}

// The serial and batch paths construct exactly the same owned cloud, MTEXT and INSERT.
static int apply_annotation(Dwg_Data *drawing, const CgBatchItem *item, uint64_t markup_layer,
                            int operation, uint64_t target, int old_grouped, uint64_t group[4],
                            Dwg_Entity_LWPOLYLINE **cloud_out, Dwg_Entity_MTEXT **text_out) {
  Dwg_Object *model=dwg_model_space_object(drawing);
  if(!model || model->fixedtype!=DWG_TYPE_BLOCK_HEADER)return 4;
  Dwg_Object_BLOCK_HEADER *block=model->tio.object->tio.BLOCK_HEADER;
  Dwg_Entity_LWPOLYLINE *cloud=*cloud_out;
  Dwg_Entity_MTEXT *text=*text_out;
  double x=item->x, y=item->y, w=item->width, h=item->height;
  int color=item->color;
  const int group_created=!old_grouped;
  Dwg_Object_BLOCK_HEADER *annotation=block;
  char group_name[64]={0};
  if(!old_grouped) {
    uint64_t highest=0;for(unsigned i=0;i<drawing->num_objects;i++)if(drawing->object[i].handle.value>highest)highest=drawing->object[i].handle.value;
    snprintf(group_name,sizeof(group_name),"CGMARKUP_%llX",(unsigned long long)(highest+1));
    if(operation==0) {
      time_t now=time(NULL);
      if(now>0)snprintf(group_name,sizeof(group_name),"CGMARKUP_%llX_T%lld",(unsigned long long)(highest+1),(long long)now);
    }
    annotation=dwg_add_BLOCK_HEADER(drawing,group_name);if(!annotation)return 19;
    group[0]=drawing->object[annotation->parent->objid].handle.value;
    Dwg_Entity_BLOCK *begin=dwg_add_BLOCK(annotation,group_name);if(!begin)return 19;
    group[1]=drawing->object[begin->parent->objid].handle.value;
    if(operation==1) {
      model=dwg_model_space_object(drawing);if(!model)return 4;block=model->tio.object->tio.BLOCK_HEADER;
      remove_model_refs(block,target,target+1);
      annotation->num_owned=2;annotation->entities=calloc(2,sizeof(BITCODE_H));if(!annotation->entities)return 19;
      annotation->entities[0]=dwg_add_handleref(drawing,3,target,NULL);
      annotation->entities[1]=dwg_add_handleref(drawing,3,target+1,NULL);
      cloud->parent->entmode=0;text->parent->entmode=0;
      cloud->parent->ownerhandle=dwg_add_handleref(drawing,4,group[0],NULL);
      text->parent->ownerhandle=dwg_add_handleref(drawing,4,group[0],NULL);
    }
  }
  dwg_point_2d pts[32];
  for (int i=0;i<8;i++) {
    double t=i/8.0;
    pts[i]=(dwg_point_2d){x+t*w,y};
    pts[8+i]=(dwg_point_2d){x+w,y+t*h};
    pts[16+i]=(dwg_point_2d){x+(1-t)*w,y+h};
    pts[24+i]=(dwg_point_2d){x,y+(1-t)*h};
  }
  if(!operation)cloud=dwg_add_LWPOLYLINE(annotation,32,pts);
  if (!cloud) return 5;
  cloud->flag |= 512 | 16;
  cloud->num_bulges=32;
  if(!operation)cloud->bulges=calloc(32,sizeof(double));
  if (!cloud->bulges) return 5;
  for(int i=0;i<32;i++) {cloud->bulges[i]=0.414213562373095;cloud->points[i].x=pts[i].x;cloud->points[i].y=pts[i].y;}
  cloud->parent->color.index=color;cloud->parent->color.rgb=0;cloud->parent->color.flag=0;
  cloud->parent->linewt=dxf_revcvt_lweight(100);
  cloud->parent->layer=dwg_add_handleref(drawing,5,markup_layer,NULL);
  char note[8192]; unsigned maxcol,lines;
  if(!cg_box_note(item->payload,note,&maxcol,&lines))return 10;
  char stored_note[8192];
  if(!cg_encode_box_text(note,stored_note,sizeof stored_note,drawing->header.version<R_2007))return 10;
  dwg_point_3d insertion={x+w*0.5,y+h*0.5,0};
  if(!operation)text=dwg_add_MTEXT(annotation,&insertion,w*0.8,stored_note);
  else {
    BITCODE_T replacement=dwg_add_u8_input(drawing,stored_note);if(!replacement)return 17;
    free(text->text);text->text=replacement;
    text->ins_pt.x=insertion.x;text->ins_pt.y=insertion.y;text->ins_pt.z=0;
    text->rect_width=w*0.8;
  }
  if(!text)return 6;
  cg_box_layout(text,w,h,maxcol,lines);
  text->parent->color.index=color;text->parent->color.rgb=0;text->parent->color.flag=0;
  text->parent->linewt=dxf_revcvt_lweight(100);
  text->parent->layer=dwg_add_handleref(drawing,5,markup_layer,NULL);
  if(group_created) {
    Dwg_Entity_ENDBLK *end=dwg_add_ENDBLK(annotation);if(!end)return 19;
    group[2]=drawing->object[end->parent->objid].handle.value;
    model=dwg_model_space_object(drawing);if(!model)return 4;block=model->tio.object->tio.BLOCK_HEADER;
    dwg_point_3d zero={0,0,0};
    Dwg_Entity_INSERT *insert=dwg_add_INSERT(block,&zero,group_name,1,1,1,0);if(!insert)return 19;
    group[3]=drawing->object[insert->parent->objid].handle.value;
    insert->parent->layer=dwg_add_handleref(drawing,5,markup_layer,NULL);
    insert->parent->linewt=dxf_revcvt_lweight(100);
  }
  *cloud_out=cloud;
  *text_out=text;
  return 0;
}

int cg_append_cloud(Dwg_Data *drawing, const CgBatchItem *item, uint64_t layer) {
  uint64_t group[4]={0};
  Dwg_Entity_LWPOLYLINE *cloud=NULL;
  Dwg_Entity_MTEXT *text=NULL;
  return apply_annotation(drawing,item,layer,0,0,0,group,&cloud,&text);
}

static int update_text_box(Dwg_Data *drawing, Dwg_Entity_MTEXT *text,
                           Dwg_Entity_LWPOLYLINE *frame, const CgBatchItem *item) {
  char note[8192],stored[8192];
  unsigned columns,rows;
  if(!cg_box_note(item->payload,note,&columns,&rows) ||
     !cg_encode_box_text(note,stored,sizeof stored,drawing->header.version<R_2007))return 10;
  BITCODE_T replacement=dwg_add_u8_input(drawing,stored);
  if(!replacement)return 17;
  free(text->text);
  text->text=replacement;
  double left=item->x,bottom=item->y,right=left+item->width,top=bottom+item->height;
  text->ins_pt.x=(left+right)*.5;
  text->ins_pt.y=(bottom+top)*.5;
  text->rect_width=(right-left)*.8;
  cg_box_layout(text,right-left,top-bottom,columns,rows);
  frame->points[0].x=frame->points[3].x=left;
  frame->points[1].x=frame->points[2].x=right;
  frame->points[0].y=frame->points[1].y=bottom;
  frame->points[2].y=frame->points[3].y=top;
  text->parent->color.index=frame->parent->color.index=item->color;
  text->parent->color.rgb=frame->parent->color.rgb=0;
  text->parent->color.flag=frame->parent->color.flag=0;
  return 0;
}

int cg_annotation_donor(int argc, char **argv) {
  if (argc != 11 || !strcmp(argv[1], argv[2]) || access(argv[2], F_OK) == 0) return 2;
  int color=atoi(argv[10]);if(!valid_palette_color(color))return 2;
  int operation=atoi(argv[8]);uint64_t target=strtoull(argv[9],NULL,16);
  if(operation<0 || operation>2 || (operation && (!target || target==UINT64_MAX)))return 2;
  double x=number(argv[3]), y=number(argv[4]), w=number(argv[5]), h=number(argv[6]);
  if (w <= 0 || h <= 0 || strlen(argv[7]) > 2048 || (operation!=2 && !*argv[7])) return 2;
  Dwg_Data dwg = {0};
  FILE *signature=fopen(argv[1],"rb");char magic[6]={0};
  if(!signature)return 3;
  size_t magic_size=fread(magic,1,6,signature);fclose(signature);
  int ac15=magic_size==6 && !memcmp(magic,"AC1015",6);
  cg_annotation_headers_only = ac15 ? 0 : operation == 0 ? 1 : 2;
  cg_annotation_target = target;
  int err = dwg_read_file(argv[1], &dwg);
  cg_annotation_headers_only = 0;
  cg_annotation_target = 0;
  if (err >= DWG_ERR_CRITICAL || (dwg.header.version != R_2000 && dwg.header.version != R_2004 && dwg.header.version != R_2010 && dwg.header.version != R_2013 && dwg.header.version != R_2018
      && dwg.header.version != R_2007
      )) return 3;
  unsigned count = dwg.num_objects;
  Dwg_Object *model = dwg_model_space_object(&dwg);
  if (!model || model->fixedtype != DWG_TYPE_BLOCK_HEADER) return 4;
  Dwg_Object_BLOCK_HEADER *block = model->tio.object->tio.BLOCK_HEADER;
  if(ac15 && !operation) {
    int status=cg_ac15_append_proof(&dwg,block,argv[2]);
    if(status)return status;
  }
  uint64_t ac15_tail=ac15 && block->last_entity?block->last_entity->absolute_ref:0;
  uint64_t group[4]={0},block_control=0;int group_created=0,old_grouped=0;
  int standalone=0;
  Dwg_Entity_LWPOLYLINE *cloud=NULL;Dwg_Entity_MTEXT *text=NULL;
  if(operation) {
    Dwg_Object *o=dwg_resolve_handle_silent(&dwg,target);
    Dwg_Object *frame=text_frame(&dwg,o);
    standalone=frame!=NULL;
    Dwg_Object *t=standalone?o:markup_pair(&dwg,o);
    if(standalone)o=frame;
    if(!t || (!standalone && !group_info(&dwg,o,group)))return 14;
    old_grouped=group[0]!=0;
    if(ac15 && !old_grouped && !standalone)return 14;
    if(o->tio.entity->num_reactors || t->tio.entity->num_reactors ||
       (o->tio.entity->xdicobjhandle && o->tio.entity->xdicobjhandle->absolute_ref) ||
       (t->tio.entity->xdicobjhandle && t->tio.entity->xdicobjhandle->absolute_ref) ||
       (dwg.header.version>=R_2004 && (!o->tio.entity->is_xdic_missing || !t->tio.entity->is_xdic_missing)))return 15;
    unsigned owned=0;
    for(unsigned i=0;i<block->num_owned;i++)if(block->entities[i] &&
       (block->entities[i]->absolute_ref==target || block->entities[i]->absolute_ref==target+1))owned++;
    if(!ac15 && !old_grouped && owned!=2)return 16;
    cloud=o->tio.entity->tio.LWPOLYLINE;text=t->tio.entity->tio.MTEXT;
  }
  uint64_t markup_layer=0,layer_control=0;int layer_created=0;
  char *proof=malloc(strlen(argv[2])+40);
  if(!proof)return 10;
  sprintf(proof,"%s.before-model.json",argv[2]);
  if(cg_model_json(&dwg,proof))return 10;
  sprintf(proof,"%s.before-layer.json",argv[2]);
  if(cg_layer_json(&dwg,proof))return 10;
  sprintf(proof,"%s.before-block.json",argv[2]);
  if(cg_block_json(&dwg,proof))return 10;
  for(unsigned i=0;i<dwg.num_objects;i++) {
    Dwg_Object *o=&dwg.object[i];
    if(o->fixedtype==DWG_TYPE_BLOCK_CONTROL)block_control=o->handle.value;
  }
  if(standalone && operation==1) {
    const CgBatchItem update={color,x,y,w,h,argv[7]};
    err=update_text_box(&dwg,text,cloud,&update);
    if(err)return err;
    goto persist;
  }
  if(operation!=2) {
    if(cg_output_layer(&dwg,OCC_MARKUP,&markup_layer,&layer_control,&layer_created))return 13;
    model=dwg_model_space_object(&dwg);if(!model)return 13;
    block=model->tio.object->tio.BLOCK_HEADER;
  }
  if(operation==2) {
    if(ac15) {
      int status=standalone?cg_ac15_remove_pair(&dwg,block,target,argv[2]):
                            cg_ac15_remove(&dwg,block,group[3],argv[2]);
      if(status)return status;
    }
    remove_model_refs(block,old_grouped?group[3]:target,old_grouped?group[3]:target+1);
    if(old_grouped) {
      Dwg_Object *control=dwg_resolve_handle_silent(&dwg,block_control);
      Dwg_Object_BLOCK_CONTROL *bc=control->tio.object->tio.BLOCK_CONTROL;unsigned n=0;
      for(unsigned i=0;i<bc->num_entries;i++)if(bc->entries[i] && bc->entries[i]->absolute_ref!=group[0])bc->entries[n++]=bc->entries[i];
      if(n+1!=bc->num_entries)return 18;bc->num_entries=n;
    }
    goto persist;
  }
  const CgBatchItem item={color,x,y,w,h,argv[7]};
  group_created=!old_grouped;
  err=apply_annotation(&dwg,&item,markup_layer,operation,target,old_grouped,group,&cloud,&text);
  if(err)return err;
persist:
  if(ac15 && group_created) {
    /* API postprocessing guesses adjacency across different block owners.
     * Emit explicit links for the new private block and model INSERT. */
    uint64_t handles[3]={dwg.object[cloud->parent->objid].handle.value,dwg.object[text->parent->objid].handle.value,group[3]};
    uint64_t previous[3]={0,handles[0],ac15_tail},next[3]={handles[1],0,0};
    for(unsigned i=0;i<3;i++) {
      Dwg_Object *o=dwg_resolve_handle_silent(&dwg,handles[i]);if(!o || o->supertype!=DWG_SUPERTYPE_ENTITY)return 20;
      o->tio.entity->nolinks=0;
      o->tio.entity->prev_entity=dwg_add_handleref(&dwg,4,previous[i],NULL);
      o->tio.entity->next_entity=dwg_add_handleref(&dwg,4,next[i],NULL);
    }
  }
  if(dwg.num_objects!=count+(operation?0:2)+layer_created+(group_created?4:0))return 7;
  uint64_t highest=0;
  for(unsigned i=0;i<dwg.num_objects;i++) if(dwg.object[i].handle.value>highest)highest=dwg.object[i].handle.value;
  uint64_t seed=highest+1;
  if(dwg.header_vars.HANDSEED && dwg.header_vars.HANDSEED->absolute_ref>seed)seed=dwg.header_vars.HANDSEED->absolute_ref;
  /* The donor is not a drawing to publish. Only these records are consumed by
   * the container overlay; all other original bytes remain in the source.
   * Avoid serializing unrelated (including proprietary) objects into a donor. */
  model=dwg_model_space_object(&dwg); /* Adding entities may relocate the object array. */
  if(!model || (!operation && (cloud->parent->objid>=dwg.num_objects || text->parent->objid>=dwg.num_objects)))return 10;
  uint64_t cloud_handle=operation?target:dwg.object[cloud->parent->objid].handle.value;
  uint64_t note_handle=operation?target+1:dwg.object[text->parent->objid].handle.value;
  const unsigned donor_object_count=dwg.num_objects;
  unsigned *original_types=calloc(donor_object_count,sizeof(*original_types));
  if(!original_types)return 10;
  for(unsigned i=0;i<dwg.num_objects;i++) {
    Dwg_Object *o=&dwg.object[i];original_types[i]=o->type;
    int keep_group=group_created && (o->handle.value==group[0] || o->handle.value==group[1] || o->handle.value==group[2] || o->handle.value==group[3]);
    int keep_control=(group_created || (operation==2 && old_grouped)) && o->handle.value==block_control;
    if(o!=model && !keep_group && !keep_control && !(layer_created && (o->handle.value==markup_layer || o->handle.value==layer_control)) && (operation==2 || (o->handle.value!=cloud_handle && o->handle.value!=note_handle)))
      o->type=DWG_TYPE_UNUSED;
  }
  if(dwg.header.version==R_2007)err=cg_ac21_donor_sections(&dwg,argv[2]);
  else
  err=dwg_write_file(argv[2],&dwg);
  for(unsigned i=0;i<donor_object_count && i<dwg.num_objects;i++)dwg.object[i].type=original_types[i];
  free(original_types);
  if(dwg.num_objects!=donor_object_count)return 7;
  if(err>=DWG_ERR_CRITICAL)return 8;
  char *meta=malloc(strlen(argv[2])+32);
  sprintf(meta,"%s.annotation.json",argv[2]);
  FILE *f=fopen(meta,"w"); if(!f)return 9;
  fprintf(f,"{\"originalObjects\":%u,\"objects\":%u,\"nextHandle\":%llu,\"layer\":%llu,\"layerControl\":%llu,\"layerCreated\":%d,\"group\":[%llu,%llu,%llu,%llu],\"groupCreated\":%d,\"oldGrouped\":%d,\"blockControl\":%llu}\n",count,dwg.num_objects,(unsigned long long)seed,(unsigned long long)markup_layer,(unsigned long long)layer_control,layer_created,(unsigned long long)group[0],(unsigned long long)group[1],(unsigned long long)group[2],(unsigned long long)group[3],group_created,old_grouped,(unsigned long long)block_control);
  fclose(f); free(meta);
  if(dwg.header.version==R_2007 || ac15) {
    /* Intermediate intent only. Final saved objects require independent read-back. */
    sprintf(proof,"%s.after-model.json",argv[2]);int proof_error=cg_model_json(&dwg,proof);
    if(layer_created){sprintf(proof,"%s.after-layer.json",argv[2]);proof_error|=cg_layer_json(&dwg,proof);}
    if(group_created || (operation==2 && old_grouped)){sprintf(proof,"%s.after-block.json",argv[2]);proof_error|=cg_block_json(&dwg,proof);}
    free(proof);dwg_free(&dwg);return proof_error?12:0;
  }
  dwg_free(&dwg);
  Dwg_Data reread={0};
  if(dwg_read_file(argv[2],&reread)>=DWG_ERR_CRITICAL)return 11;
  sprintf(proof,"%s.after-model.json",argv[2]);
  int proof_error=cg_model_json(&reread,proof);
  if(layer_created) {sprintf(proof,"%s.after-layer.json",argv[2]);proof_error|=cg_layer_json(&reread,proof);}
  if(group_created || (operation==2 && old_grouped)) {sprintf(proof,"%s.after-block.json",argv[2]);proof_error|=cg_block_json(&reread,proof);}
  free(proof);dwg_free(&reread);return proof_error?12:0;
}


