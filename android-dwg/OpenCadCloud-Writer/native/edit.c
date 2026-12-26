#include "palette.h"
/* Bounded additive drafting donor; existing object bytes are never published from here. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <unistd.h>
#include "dwg.h"
#include "dwg_api.h"
extern int cg_ac21_donor_sections(Dwg_Data *,const char *);
#include "output_layer.h"
extern int cg_model_json(Dwg_Data *,const char *);
extern int cg_layer_json(Dwg_Data *,const char *);
extern int cg_block_json(Dwg_Data *,const char *);
static dwg_point_3d pt(double x,double y){return (dwg_point_3d){x,y,0};}
static int segment(Dwg_Object_BLOCK_HEADER *b,double x,double y,double u,double v){
 dwg_point_3d a=pt(x,y),z=pt(u,v);return dwg_add_LINE(b,&a,&z)!=NULL;
}
#include "box_note.h"
#include "pen_widths.h"
#include "pen_identity.h"
#include "batch.h"
#include "ac15_append.h"
#include "dimension_style.h"
#include "dimension_block.h"
#include "dimension_cleanup.h"

/* Only independent, visible 2-D primitives supported by this editor are selectable. */
static int editable(Dwg_Data *d,Dwg_Object *o,dwg_point_2d *points,unsigned *n,double *height,int *closed){
 if(!o || o->supertype!=DWG_SUPERTYPE_ENTITY)return -1;
 Dwg_Object_Entity *e=o->tio.entity;
 if(e->num_reactors || (e->xdicobjhandle && e->xdicobjhandle->absolute_ref) || e->has_ds_data || e->has_full_visualstyle || e->has_face_visualstyle || e->has_edge_visualstyle || e->shadow_flags || e->invisible || e->preview_exists || e->color.flag || !valid_palette_color(e->color.index))return -1;
 Dwg_Object *layer=e->layer?dwg_ref_object(d,e->layer):NULL;
 if(layer && layer->fixedtype==DWG_TYPE_LAYER){Dwg_Object_LAYER *l=layer->tio.object->tio.LAYER;if(l->off||l->frozen||l->locked)return -1;}
 *closed=0;*height=0;*n=2;
 if(o->fixedtype==DWG_TYPE_LINE){
  Dwg_Entity_LINE *v=e->tio.LINE;
  if(e->num_eed || v->start.z || v->end.z || v->thickness || v->extrusion.x || v->extrusion.y || (v->extrusion.z!=0 && v->extrusion.z!=1))return -1;
  points[0]=(dwg_point_2d){v->start.x,v->start.y};points[1]=(dwg_point_2d){v->end.x,v->end.y};return 0;
 }
 if(o->fixedtype==DWG_TYPE_LWPOLYLINE){
  Dwg_Entity_LWPOLYLINE *v=e->tio.LWPOLYLINE;
  if(e->num_eed || v->num_points<2 || v->num_points>256 || v->const_width || v->num_widths || v->num_vertexids || v->elevation || v->thickness || v->extrusion.x || v->extrusion.y || (v->extrusion.z!=0 && v->extrusion.z!=1))return -1;
  for(unsigned i=0;i<v->num_bulges;i++)if(v->bulges[i])return -1;
  *n=v->num_points;*closed=(v->flag&512)!=0;memcpy(points,v->points,*n*sizeof(*points));return 1;
 }
 if(o->fixedtype==DWG_TYPE_DIMENSION_LINEAR || o->fixedtype==DWG_TYPE_DIMENSION_ALIGNED){
  if(!cg_dimension_style_matches(d,e) || !dimension_display(d,e,height))return -1;
  if(o->fixedtype==DWG_TYPE_DIMENSION_LINEAR){Dwg_Entity_DIMENSION_LINEAR *q=e->tio.DIMENSION_LINEAR;points[0]=(dwg_point_2d){q->xline1_pt.x,q->xline1_pt.y};points[1]=(dwg_point_2d){q->xline2_pt.x,q->xline2_pt.y};return 3;}
  Dwg_Entity_DIMENSION_ALIGNED *q=e->tio.DIMENSION_ALIGNED;points[0]=(dwg_point_2d){q->xline1_pt.x,q->xline1_pt.y};points[1]=(dwg_point_2d){q->xline2_pt.x,q->xline2_pt.y};return 4;
 }
 return -1;
}
// Read only OpenCadCloud coordinate grids. Never infer ownership from text alone.
static int coordinate_grid(Dwg_Data *d,Dwg_Object *o,dwg_point_2d *points,unsigned *n,double *height,double *z){
 if(!o || o->fixedtype!=DWG_TYPE_INSERT || !o->tio.entity)return 0;
 Dwg_Object_Entity *e=o->tio.entity;
 Dwg_Entity_INSERT *ins=e->tio.INSERT;
 if(!ins || !ins->block_header || !e->layer || e->num_eed || e->num_reactors || e->invisible ||
    (e->xdicobjhandle && e->xdicobjhandle->absolute_ref) || ins->rotation || ins->has_attribs ||
    ins->scale.x!=1 || ins->scale.y!=1 || ins->scale.z!=1 || ins->ins_pt.z ||
    !isfinite(ins->ins_pt.x) || !isfinite(ins->ins_pt.y))return 0;
 Dwg_Object *hdr=dwg_ref_object(d,ins->block_header);
 if(!hdr || hdr->fixedtype!=DWG_TYPE_BLOCK_HEADER)return 0;
 Dwg_Object_BLOCK_HEADER *b=hdr->tio.object->tio.BLOCK_HEADER;
 if(!b || b->num_inserts!=1 || b->blkisxref || b->base_pt.x || b->base_pt.y)return 0;
 char *name=NULL;int alloc=0;
 int named=dwg_dynapi_entity_utf8text(b,"BLOCK_HEADER","name",&name,&alloc,NULL) && name;
 unsigned cols=named && !strncmp(name,"OCC_XYZ_",8)?4:3;
 named=named && (cols==4 || !strncmp(name,"OCC_XY_",7));
 if(alloc)free(name);
 if(!named)return 0;
 Dwg_Object *layer=dwg_ref_object(d,e->layer);
 if(!layer || layer->fixedtype!=DWG_TYPE_LAYER)return 0;
 Dwg_Object_LAYER *l=layer->tio.object->tio.LAYER;
 if(!l || l->frozen || l->locked || l->off)return 0;
 name=NULL;alloc=0;
 named=dwg_dynapi_entity_utf8text(l,"LAYER","name",&name,&alloc,NULL) && name && (!strcasecmp(name,"OpenCadCloud") || !strcasecmp(name,OCC_COORDINATE));
 if(alloc)free(name);
 if(!named)return 0;
 // R2000 stores a linked chain instead of an array of owned handles.
 Dwg_Object *linked[1286];
 unsigned owned=b->num_owned;
 if(d->header.version==R_2000){
  owned=0;
  for(Dwg_Object *obj=get_first_owned_entity(hdr);obj;obj=get_next_owned_entity(hdr,obj)){
   if(owned>=1286)return 0;
   linked[owned++]=obj;
  }
 }else if(!b->entities)return 0;
 if(owned<13 || owned>1286 || (owned-cols-2)%(cols+1))return 0;
 *n=(owned-cols-2)/(cols+1);
 if(*n<2 || *n>256)return 0;
 points[0]=(dwg_point_2d){ins->ins_pt.x,ins->ins_pt.y};
 unsigned grid=*n+cols+2;
 for(unsigned k=0;k<owned;k++){
  Dwg_Object *obj=d->header.version==R_2000?linked[k]:
      (b->entities[k]?dwg_ref_object(d,b->entities[k]):NULL);
  if(!obj || obj->fixedtype!=(k<grid?DWG_TYPE_LINE:DWG_TYPE_MTEXT))return 0;
  Dwg_Object_Entity *child=obj->tio.entity;
  if(!child || !child->layer || child->layer->absolute_ref!=e->layer->absolute_ref)return 0;
  if(k<grid)continue;
  unsigned row=(k-grid)/cols,col=(k-grid)%cols;
  Dwg_Entity_MTEXT *cell=child->tio.MTEXT;
  if(!cell || !isfinite(cell->text_height) || cell->text_height<=0)return 0;
  if(k==grid)*height=cell->text_height;
  if(cell->text_height!=*height)return 0;
  char *text=NULL;alloc=0;
  if(!dwg_dynapi_entity_utf8text(cell,"MTEXT","text",&text,&alloc,NULL) || !text)return 0;
  int ok=1;
  if(!row)ok=!strcmp(text,col==0?"No":col==1?"X":col==2?"Y":"Z");
  else if(!col){char id[12];snprintf(id,sizeof id,"%u",row);ok=!strcmp(text,id);}
  else{
   char *end=NULL;double value=strtod(text,&end);
   ok=end!=text && !*end && isfinite(value);
   if(col==1)points[row].x=value;
   else if(col==2)points[row].y=value;
   else {
    if(!strcmp(text,"-")){ok=1;value=NAN;}
    if(z)z[row]=value;
   }
  }
  if(alloc)free(text);
  if(!ok)return 0;
 }
 return cols;
}
static int coordinate_color(unsigned i){
 // Alternate hues first, then use additional ACI shades for long schedules.
 static const int shades[]={0,1,2,3,4,5,6,7,8,9};
 if(i>=240)return i<249?i-239:i+1;
 return 10+((i*11+14)%24)*10+shades[i/24];
}
int cg_edit_list(const char *input,const char *output,int mode){
 const int tables=mode==7, pens=mode==8;
 Dwg_Data d={0};if(dwg_read_file(input,&d)>=DWG_ERR_CRITICAL)return 1;
 Dwg_Object *model=dwg_model_space_object(&d);
 if(!model || model->fixedtype!=DWG_TYPE_BLOCK_HEADER){dwg_free(&d);return 1;}
 Dwg_Object_BLOCK_HEADER *b=model->tio.object->tio.BLOCK_HEADER;
 FILE *f=fopen(output,"w");if(!f){dwg_free(&d);return 2;}fputs("[",f);unsigned count=0;
 // AC1015 stores model ownership as a chain. Bound traversal even if the
 // original contains a cyclic reference. Later formats use an entity array.
 const int linked=d.header.version==R_2000;
 Dwg_Object *next=linked?get_first_owned_entity(model):NULL;
 unsigned remaining=linked?d.num_objects:b->num_owned;
 while(remaining){
  --remaining;
  Dwg_Object *o;
  if(linked){
   if(!next)break;
   o=next;
   next=get_next_owned_entity(model,o);
  }else{
   if(!b->entities)break;
   o=dwg_ref_object(&d,b->entities[remaining]);
  }
  dwg_point_2d points[256];unsigned n;double height;int closed;
  int kind;
  double z[256];
  if(pens){
   if(!pen_candidate(&d,o))continue;
   Dwg_Object_Entity *e=o->tio.entity;
   Dwg_Entity_LWPOLYLINE *p=e->tio.LWPOLYLINE;
   if(count++)fputc(',',f);
   fprintf(f,"{\"handle\":%llu,\"marked\":%d,\"color\":%d,\"width\":%d,\"points\":[",
       (unsigned long long)o->handle.value,marked_pen(&d,e),e->color.index,
       p->num_widths?25:dxf_cvt_lweight(e->linewt));
   for(unsigned i=0;i<p->num_points;i++)
    fprintf(f,"%s[%.17g,%.17g]",i?",":"",p->points[i].x,p->points[i].y);
   if(p->num_widths){
    fputs("],\"widths\":[",f);
    for(unsigned i=0;i<p->num_points;i++)fprintf(f,"%s%.17g",i?",":"",p->widths[i].start);
   }
   fputs("]}",f);
   if(ftell(f)>16*1024*1024){fclose(f);dwg_free(&d);return 3;}
   continue;
  }
  if(tables){int cols=coordinate_grid(&d,o,points,&n,&height,z);if(!cols)continue;closed=cols==4;kind=7;}
  else {kind=editable(&d,o,points,&n,&height,&closed);if(kind<0)continue;}
  if(count++)fputc(',',f);
  fprintf(f,"{\"handle\":\"%llX\",\"kind\":%d,\"color\":%d,\"height\":%.17g,\"closed\":%d,\"points\":[",(unsigned long long)o->handle.value,kind,o->tio.entity->color.index,height,closed);
  for(unsigned i=0;i<n;i++){
   fprintf(f,"%s[%.17g,%.17g",i?",":"",points[i].x,points[i].y);
   if(tables && closed && i && isfinite(z[i]))fprintf(f,",%.17g",z[i]);
   fputc(']',f);
  }
  fputs("]}",f);
  if(ftell(f)>16*1024*1024){fclose(f);dwg_free(&d);return 3;}
 }
 fputs("]",f);int err=ferror(f);fclose(f);dwg_free(&d);return err?3:0;
}
typedef struct {
  long kind, closed, n;
  double height;
  dwg_point_2d points[CG_MAX_PEN_VERTICES];
  const char *suffix;
  CgPenStyle pen;
} DraftPayload;

static int parse_draft(const char *payload, int operation, DraftPayload *result) {
 /* type, closed, text height, point count, coordinates, newline, optional UTF-8 text. */
 const char *s=payload;char *end;long kind=strtol(s,&end,10);s=end;
 long closed=strtol(s,&end,10);s=end;double height=strtod(s,&end);s=end;
 long n=strtol(s,&end,10);s=end;
 if(kind<0||kind>7||n<2||n>CG_MAX_PEN_VERTICES||!isfinite(height)||height<=0)return 30;
 if((kind==3||kind==4)?n!=3:kind!=1&&kind!=7&&n!=2)return 30;
 dwg_point_2d *points=result->points;
 for(int i=0;i<n;i++){points[i].x=strtod(s,&end);if(end==s)return 30;s=end;points[i].y=strtod(s,&end);if(end==s)return 30;s=end;if(!isfinite(points[i].x)||!isfinite(points[i].y))return 30;}
 if(*s!='\n')return 30;s++;
 result->pen.lineweight=25;
 if(kind==1 && operation==3 && !(closed && !strcmp(s,"TEXT_FRAME"))){
  if(!cg_parse_pen_style(s,n,&result->pen))return 30;
 }else if(kind!=6 && !strncmp(s,"PENWIDTHS",9))return 30;
 result->kind=kind;
 result->closed=closed;
 result->height=height;
 result->n=n;
 result->suffix=s;
 return 0;
}

static int add_pen_or_mtext(Dwg_Data *drawing, Dwg_Object_BLOCK_HEADER *b, DraftPayload *draft, Dwg_Object_Entity **out) {
 long kind=draft->kind, n=draft->n, closed=draft->closed;
 dwg_point_2d *points=draft->points;
 const char *s=draft->suffix;
 dwg_point_3d a=pt(points[0].x,points[0].y),z=pt(points[1].x,points[1].y);
 Dwg_Object_Entity *entity=NULL;
 if(kind==1){
  Dwg_Entity_LWPOLYLINE *v=dwg_add_LWPOLYLINE(b,n,points);
  if(!v || !v->points || v->num_points!=n)return 33;
  if(closed)v->flag|=512;
  if(!cg_apply_pen_style(v,n,&draft->pen))return 33;
  entity=v->parent;
  if(!closed && !strncmp(s,"PEN",3) && !mark_pen(drawing,entity))return 33;
 }
 if(kind==6){
  char note[8192];unsigned columns,rows;
  double w=fabs(z.x-a.x),h=fabs(z.y-a.y);
  if(w<=0 || h<=0 || !cg_box_note(s,note,&columns,&rows))return 30;
  dwg_point_3d center=pt((a.x+z.x)*.5,(a.y+z.y)*.5);
  char stored_note[8192];
  if(!cg_encode_box_text(note,stored_note,sizeof stored_note,drawing->header.version<R_2007))return 30;
  Dwg_Entity_MTEXT *v=dwg_add_MTEXT(b,&center,w*.8,stored_note);
  if(v){cg_box_layout(v,w,h,columns,rows);entity=v->parent;}
 }
 if(!entity)return 33;
 *out=entity;
 return 0;
}

int cg_append_draft(Dwg_Data *drawing, const CgBatchItem *item, uint64_t layer) {
  DraftPayload draft;
  if(parse_draft(item->payload,3,&draft) || (draft.kind!=1 && draft.kind!=6))return 30;
  Dwg_Object *model=dwg_model_space_object(drawing);
  if(!model || model->fixedtype!=DWG_TYPE_BLOCK_HEADER)return 31;
  Dwg_Object_Entity *entity=NULL;
  if(add_pen_or_mtext(drawing,model->tio.object->tio.BLOCK_HEADER,&draft,&entity))return 33;
  entity->layer=dwg_add_handleref(drawing,5,layer,NULL);
  if(!entity->layer)return 33;
  entity->color.index=item->color;
  entity->color.rgb=0;
  entity->color.flag=0;
  entity->linewt=dxf_revcvt_lweight(draft.pen.lineweight);
  return 0;
}

int cg_edit_donor(int argc,char **argv){
 if(argc!=11 || access(argv[2],F_OK)==0 || !strcmp(argv[1],argv[2]))return 30;
 int operation=atoi(argv[8]);uint64_t target=strtoull(argv[9],NULL,16);
 if(operation<3||operation>5||((operation==4||operation==5)&&!target))return 30;
 int color=atoi(argv[10]);if(!valid_palette_color(color))return 30;
 DraftPayload draft;
 if(parse_draft(argv[7],operation,&draft))return 30;
 long kind=draft.kind, closed=draft.closed, n=draft.n;
 double height=draft.height;
 dwg_point_2d *points=draft.points;
 int weight=draft.pen.lineweight;
 const char *s=draft.suffix;
 char *end;
 Dwg_Data d={0};
 int read_status=dwg_read_file(argv[1],&d);
 if(read_status>=DWG_ERR_CRITICAL)return 31;
 const int dimension=kind==3 || kind==4;
 const int append=operation==3 && (kind==1 || kind==6 || kind==7 || dimension);
 const int erase_pen=operation==5 && kind==1 && (!strcmp(s,"ERASE_PEN") || !strcmp(s,"ERASE_LEGACY_PEN"));
 const int coordinate_edit=kind==7 && (operation==4 || operation==5);
 const int legacy=append || erase_pen || coordinate_edit || dimension;
 const int ac15=legacy && d.header.version==R_2000;
 const int ac21=legacy && d.header.version==R_2007;
 if(!ac15&&!ac21&&!(legacy&&d.header.version==R_2004)&&d.header.version!=R_2010&&d.header.version!=R_2013&&d.header.version!=R_2018)return 31;
 unsigned count=d.num_objects;Dwg_Object *model=dwg_model_space_object(&d);if(!model)return 31;
 Dwg_Object_BLOCK_HEADER *b=model->tio.object->tio.BLOCK_HEADER;
 unsigned originalOwned=b->num_owned;Dwg_Object_Entity *oldEntity=NULL;
 // R2000 INSERT creation temporarily appends to model space, even for a replacement.
 // Capture the links before creating the new block, especially when replacing the tail.
 Dwg_Object_Ref *originalFirst=b->first_entity,*originalLast=b->last_entity;
 uint64_t previousHandle=0,nextHandle=0;
 if(operation>=4){
  Dwg_Object *old=dwg_resolve_handle(&d,target);dwg_point_2d oldPoints[256];unsigned oldN;double oldH;int oldClosed;
  if(erase_pen){
   if(!pen_candidate(&d,old) || marked_pen(&d,old->tio.entity)!=(!strcmp(s,"ERASE_PEN")))return 36;
   Dwg_Entity_LWPOLYLINE *p=old->tio.entity->tio.LWPOLYLINE;
   if(p->num_points!=n || old->tio.entity->color.index!=color)return 36;
   for(unsigned i=0;i<p->num_points;i++)
    if(p->points[i].x!=points[i].x || p->points[i].y!=points[i].y)return 36;
  }
  else if(kind==7){if(!coordinate_grid(&d,old,oldPoints,&oldN,&oldH,NULL))return 36;}
  else if(editable(&d,old,oldPoints,&oldN,&oldH,&oldClosed)!=kind)return 36;
  unsigned found=0;
  if(ac15){
   Dwg_Object *entry=get_first_owned_entity(model);
   for(unsigned i=0;entry && i<d.num_objects;i++,entry=get_next_owned_entity(model,entry))
    if(entry->handle.value==target)found++;
  }else for(unsigned i=0;i<b->num_owned;i++)if(b->entities[i]&&b->entities[i]->absolute_ref==target)found++;
  if(found!=1)return 36;oldEntity=old->tio.entity;
  if(ac15 && operation==4){
   if(oldEntity->nolinks || !originalFirst || !originalLast)return 36;
   if(oldEntity->prev_entity)previousHandle=oldEntity->prev_entity->absolute_ref;
   if(oldEntity->next_entity)nextHandle=oldEntity->next_entity->absolute_ref;
   if((previousHandle==0)!=(originalFirst->absolute_ref==target) ||
      (nextHandle==0)!=(originalLast->absolute_ref==target))return 36;
  }
 }
 char proof[4096];if(strlen(argv[2])+40>=sizeof proof)return 30;
 uint64_t tail=0;
 if(ac15 && append){
  int status=cg_ac15_append_proof(&d,b,argv[2]);
  if(status)return status;
  if(b->last_entity)tail=b->last_entity->absolute_ref;
 }
 snprintf(proof,sizeof proof,"%s.before-model.json",argv[2]);if(cg_model_json(&d,proof))return 31;
 snprintf(proof,sizeof proof,"%s.before-block.json",argv[2]);if(cg_block_json(&d,proof))return 31;
 uint64_t layer=0,layerControl=0;int layerCreated=0;
 if(operation==3){
  snprintf(proof,sizeof proof,"%s.before-layer.json",argv[2]);if(cg_layer_json(&d,proof))return 31;
  const char *output=kind==1 && closed && !strcmp(s,"TEXT_FRAME") ? OCC_TEXT : draft_layer(kind);
  if(cg_output_layer(&d,output,&layer,&layerControl,&layerCreated))return 36;
  model=dwg_model_space_object(&d);if(!model)return 31;
  b=model->tio.object->tio.BLOCK_HEADER;
 }
 unsigned long long control=0,display=0,primary=0;
 uint64_t retired=0;
 uint64_t unused[MAX_DISPLAY_CLEANUP];
 unsigned unused_count=0;
 for(unsigned i=0;i<count;i++)if(d.object[i].fixedtype==DWG_TYPE_BLOCK_CONTROL)control=d.object[i].handle.value;
 if(dimension){
  Dwg_Object *table=dwg_resolve_handle_silent(&d,control);
  if(!table || table->fixedtype!=DWG_TYPE_BLOCK_CONTROL)return 37;
  Dwg_Object_BLOCK_CONTROL *blocks=table->tio.object->tio.BLOCK_CONTROL;
  if(operation>=4 && !retire_dimension(&d,blocks,oldEntity,&retired))return 37;
  if(!(read_status & (DWG_ERR_INVALIDHANDLE|DWG_ERR_INVALIDEED)))
   unused_count=cleanup_displays(&d,blocks,unused);
 }
 dwg_point_3d a=pt(points[0].x,points[0].y),z=pt(points[1].x,points[1].y);
 Dwg_Object_Entity *entity=NULL;
 unsigned firstNumber=0,cols=kind==7 && closed==1?4:3;
 if(operation==5){
  if(ac15){
   int status=cg_ac15_remove(&d,b,target,argv[2]);
   if(status)return status;
  }else{
   unsigned kept=0;
   for(unsigned i=0;i<b->num_owned;i++)if(b->entities[i]->absolute_ref!=target)b->entities[kept++]=b->entities[i];
   b->num_owned=kept;
  }
  goto serialize;
 }
 /* Coordinate schedule. One INSERT owns the entire grid and its labels. */
 if(kind==7){
  if((operation!=3 && operation!=4) || closed<0 || closed>1 || !isfinite(height*1024))return 30;
  double z[256];
  if(closed)for(int i=1;i<n;i++){
   if(*s=='-' && (s[1]==' ' || !s[1])){z[i]=NAN;s++;}
   else {z[i]=strtod(s,&end);if(end==s || !isfinite(z[i]))return 30;s=end;}
   if(i+1<n){if(*s!=' ')return 30;s++;}
  }
  if(*s)return 30;
  char name[80];snprintf(name,sizeof name,closed?"OCC_XYZ_%u":"OCC_XY_%u",count);
  Dwg_Object_BLOCK_HEADER *grid=dwg_add_BLOCK_HEADER(&d,name);if(!grid)return 33;
  display=d.object[grid->parent->objid].handle.value;
  if(!dwg_add_BLOCK(grid,name))return 33;
  const double col[]={0,6,26,46,66};
  for(unsigned j=0;j<=cols;j++)
   if(!segment(grid,col[j]*height,0,col[j]*height,-n*2.5*height))return 33;
  for(int i=0;i<=n;i++)
   if(!segment(grid,0,-i*2.5*height,col[cols]*height,-i*2.5*height))return 33;
  firstNumber=d.num_objects+cols;
  for(int i=0;i<n;i++){
   char cells[4][48]={"No","X","Y","Z"};
   if(i){
    snprintf(cells[0],sizeof cells[0],"%d",i);
    if(snprintf(cells[1],sizeof cells[1],"%.4f",points[i].x)>18 ||
       snprintf(cells[2],sizeof cells[2],"%.4f",points[i].y)>18)return 30;
   }
   if(i && closed){
    if(!isfinite(z[i]))strcpy(cells[3],"-");
    else if(snprintf(cells[3],sizeof cells[3],"%.4f",z[i])>18)return 30;
   }
   for(unsigned j=0;j<cols;j++){
    dwg_point_3d p=pt((col[j]+.6)*height,-(i*2.5+.6)*height);
    Dwg_Entity_MTEXT *cell=dwg_add_MTEXT(grid,&p,(col[j+1]-col[j]-1)*height,cells[j]);
    if(!cell)return 33;
    cell->text_height=height;cell->attachment=1;
   }
  }
  if(!dwg_add_ENDBLK(grid))return 33;
  b=dwg_model_space_object(&d)->tio.object->tio.BLOCK_HEADER;
  Dwg_Entity_INSERT *ins=dwg_add_INSERT(b,&a,name,1,1,1,0);
  if(!ins || !ins->block_header || ins->block_header->absolute_ref!=display)return 33;
  if(operation==4){
   if(grid->num_inserts!=1 || !grid->inserts)return 33;
   grid->inserts[0]=dwg_add_handleref(&d,4,target,NULL);
  }
  entity=ins->parent;
 }
 if(kind==0){Dwg_Entity_LINE *v=dwg_add_LINE(b,&a,&z);if(v)entity=v->parent;}
 if((kind==1 || kind==6) && add_pen_or_mtext(&d,b,&draft,&entity))return 33;
 if(kind==2){double r=hypot(z.x-a.x,z.y-a.y);if(r<=0)return 30;Dwg_Entity_CIRCLE *v=dwg_add_CIRCLE(b,&a,r);if(v)entity=v->parent;}
 if(kind>=3&&kind<=5){
  /* Reuse an existing style; never synthesize or overwrite unrelated tables. */
  if(!d.header_vars.DIMSTYLE || !dwg_ref_object(&d,d.header_vars.DIMSTYLE) || dwg_ref_object(&d,d.header_vars.DIMSTYLE)->fixedtype!=DWG_TYPE_DIMSTYLE)return 32;
  double dx=z.x-a.x,dy=z.y-a.y,len=hypot(dx,dy);if(len<=0)return 30;
  dwg_point_3d loc=kind==5?pt((a.x+z.x)/2,(a.y+z.y)/2):pt(points[2].x,points[2].y);
  int vertical=kind==3 && fabs(loc.x-(a.x+z.x)/2)>fabs(loc.y-(a.y+z.y)/2);
  Dwg_DIMENSION_common *dim=NULL;
  if(kind==3)dim=(Dwg_DIMENSION_common*)dwg_add_DIMENSION_LINEAR(b,&a,&z,&loc,vertical?1.5707963267948966:0);
  if(kind==4){Dwg_Entity_DIMENSION_ALIGNED *v=dwg_add_DIMENSION_ALIGNED(b,&a,&z,&loc);if(v){v->def_pt.x=loc.x;v->def_pt.y=loc.y;v->def_pt.z=0;}dim=(Dwg_DIMENSION_common*)v;}
  if(kind==5)dim=(Dwg_DIMENSION_common*)dwg_add_DIMENSION_DIAMETER(b,&a,&z,0);
  if(!dim)return 33;entity=dim->parent;if(!dimension_style(&d,entity,height))return 33;primary=d.object[entity->objid].handle.value;
  char name[64];snprintf(name,sizeof name,"*D%llu",primary);
  Dwg_Object_BLOCK_HEADER *block=dwg_add_BLOCK_HEADER(&d,"*D");if(!block)return 33;
  block->flag|=1;block->anonymous=1;display=d.object[block->parent->objid].handle.value;
  if(!dwg_add_BLOCK(block,name))return 33;
  double ux=dx/len,uy=dy/len,x1=a.x,y1=a.y,x2=z.x,y2=z.y;
  if(kind==3){ux=vertical?0:1;uy=vertical?1:0;if(vertical)x1=x2=loc.x;else y1=y2=loc.y;}
  if(kind==4){double offset=(loc.x-a.x)*(-uy)+(loc.y-a.y)*ux;x1=a.x-uy*offset;y1=a.y+ux*offset;x2=z.x-uy*offset;y2=z.y+ux*offset;}
  double value=hypot(x2-x1,y2-y1);if(value<=0)return 30;
  ux=(x2-x1)/value;uy=(y2-y1)/value;
  if(!segment(block,x1,y1,x2,y2))return 33;
  double tick=height*.5;
  for(int k=0;k<2;k++){double x=k?x2:x1,y=k?y2:y1;
   if(!segment(block,x-(ux-uy)*tick,y-(uy+ux)*tick,x+(ux-uy)*tick,y+(uy+ux)*tick))return 33;}
  char label[128];snprintf(label,sizeof label,kind==5?"\\U+2205%.2f":"%.2f",value);
  dwg_point_3d mid=pt((x1+x2)/2-uy*height,(y1+y2)/2+ux*height);
  Dwg_Entity_MTEXT *t=dwg_add_MTEXT(block,&mid,fmax(value,height*12),label);if(!t)return 33;
  t->text_height=height;t->attachment=5;t->x_axis_dir.x=ux;t->x_axis_dir.y=uy;
  dim->text_midpt.x=mid.x;dim->text_midpt.y=mid.y;dim->act_measurement=value;
  dim->ins_scale.x=dim->ins_scale.y=dim->ins_scale.z=1;dim->attachment=5;dim->lspace_style=1;dim->lspace_factor=1;dim->flag1=2;dim->block=dwg_add_handleref(&d,5,display,NULL);
  if(!dwg_add_ENDBLK(block))return 33;
  if(ac15 && !link_dimension_display(&d,block,display))return 33;
 }
 if(!entity)return 33;if(!primary)primary=d.object[entity->objid].handle.value;
 if(ac15 && append){
  entity->nolinks=0;
  entity->prev_entity=dwg_add_handleref(&d,4,tail,NULL);
  entity->next_entity=dwg_add_handleref(&d,4,0,NULL);
 }
 if(operation==4){
  d.object[entity->objid].handle.value=target;primary=target;
  /* Keep the original owner list and common drawing attributes. Only requested geometry/color changes. */
  b=dwg_model_space_object(&d)->tio.object->tio.BLOCK_HEADER;b->num_owned=originalOwned;
  if(ac15){
   b->first_entity=originalFirst;
   b->last_entity=originalLast;
   entity->nolinks=0;
   entity->prev_entity=dwg_add_handleref(&d,4,previousHandle,NULL);
   entity->next_entity=dwg_add_handleref(&d,4,nextHandle,NULL);
   if(!entity->prev_entity || !entity->next_entity)return 33;
  }
  if(kind==3||kind==4)entity->tio.DIMENSION_common->dimstyle=oldEntity->tio.DIMENSION_common->dimstyle;
  if(kind==1)entity->tio.LWPOLYLINE->flag|=oldEntity->tio.LWPOLYLINE->flag&128;
  entity->layer=oldEntity->layer;entity->ltype=oldEntity->ltype;entity->ltype_flags=oldEntity->ltype_flags;
  entity->ltype_scale=oldEntity->ltype_scale;entity->linewt=oldEntity->linewt;
  entity->plotstyle=oldEntity->plotstyle;entity->plotstyle_flags=oldEntity->plotstyle_flags;
  entity->material=oldEntity->material;entity->material_flags=oldEntity->material_flags;
 }
serialize:
 if(kind==7 && operation!=5 ? d.num_objects-count!=6+cols+(cols+1)*n+layerCreated : d.num_objects>count+32)return 33;
 unsigned long long handles[1290];unsigned added=0;uint64_t highest=0;
 for(unsigned i=0;i<d.num_objects;i++){
  Dwg_Object *o=&d.object[i];if(o->handle.value>highest)highest=o->handle.value;
  if(i>=count && !(layerCreated && o->handle.value==layer)){
   if(o->supertype==DWG_SUPERTYPE_ENTITY){
    if(operation==3)o->tio.entity->layer=dwg_add_handleref(&d,5,layer,NULL);
    else if(operation==4)o->tio.entity->layer=oldEntity->layer;
    if(!o->tio.entity->layer)return 33;
   }
   if(!(operation==4&&o->handle.value==target))handles[added++]=o->handle.value;if(o->supertype==DWG_SUPERTYPE_ENTITY){o->tio.entity->color.index=(firstNumber && i>=firstNumber && (i-firstNumber)%cols==0 && o->fixedtype==DWG_TYPE_MTEXT)?coordinate_color((i-firstNumber)/cols):color;o->tio.entity->color.rgb=0;o->tio.entity->color.flag=0;if(!(operation==4&&o->handle.value==target))o->tio.entity->linewt=dxf_revcvt_lweight(weight);}}
 }
 uint64_t seed=highest+1;if(d.header_vars.HANDSEED&&d.header_vars.HANDSEED->absolute_ref>seed)seed=d.header_vars.HANDSEED->absolute_ref;
 model=dwg_model_space_object(&d);unsigned *types=calloc(d.num_objects,sizeof(unsigned));if(!types)return 33;
 const int blockChanged=display || retired;
 for(unsigned i=0;i<d.num_objects;i++){
  Dwg_Object *o=&d.object[i];
  types[i]=o->type;
  if(i<count && o!=model && !(layerCreated && o->handle.value==layerControl) &&
     !(blockChanged && o->handle.value==control))o->type=DWG_TYPE_UNUSED;
 }
 unsigned donorCount=d.num_objects;
 int err=ac21?cg_ac21_donor_sections(&d,argv[2]):dwg_write_file(argv[2],&d);
 for(unsigned i=0;i<donorCount && i<d.num_objects;i++)d.object[i].type=types[i];
 free(types);if(err>=DWG_ERR_CRITICAL || donorCount!=d.num_objects)return 34;
 snprintf(proof,sizeof proof,"%s.annotation.json",argv[2]);FILE *f=fopen(proof,"w");if(!f)return 34;
 fprintf(f,"{\"originalObjects\":%u,\"objects\":%u,\"nextHandle\":%llu,\"layer\":%llu,\"layerControl\":%llu,\"layerCreated\":%d,\"group\":[0,0,0,0],\"groupCreated\":0,\"oldGrouped\":0,\"blockControl\":%llu,\"drawingBlock\":%llu,\"modelAdded\":%llu,\"coordinateColumns\":%u,\"coordinateRows\":%ld,\"drawingAdded\":[",count,d.num_objects,(unsigned long long)seed,(unsigned long long)layer,(unsigned long long)layerControl,layerCreated,control,display,primary,cols,kind==7 && operation!=5?n-1:0L);
 for(unsigned i=0;i<added;i++)fprintf(f,"%s%llu",i?",":"",handles[i]);
 fprintf(f,"],\"drawingTarget\":%llu,\"retiredDimension\":%llu,\"unusedDimensions\":[",
         (unsigned long long)target,(unsigned long long)retired);
 for(unsigned i=0;i<unused_count;i++)fprintf(f,"%s%llu",i?",":"",(unsigned long long)unused[i]);
 fputs("]}",f);
 fclose(f);
 // AC21 transports only the new sections. The container verifies the repacked file.
 if(ac21 || ac15){
  snprintf(proof,sizeof proof,"%s.after-model.json",argv[2]);err=cg_model_json(&d,proof);
  if(layerCreated){snprintf(proof,sizeof proof,"%s.after-layer.json",argv[2]);err|=cg_layer_json(&d,proof);}
  if(blockChanged){snprintf(proof,sizeof proof,"%s.after-block.json",argv[2]);err|=cg_block_json(&d,proof);}
  dwg_free(&d);return err?35:0;
 }
 dwg_free(&d);
 Dwg_Data r={0};if(dwg_read_file(argv[2],&r)>=DWG_ERR_CRITICAL)return 35;
 snprintf(proof,sizeof proof,"%s.after-model.json",argv[2]);err=cg_model_json(&r,proof);
 if(layerCreated){snprintf(proof,sizeof proof,"%s.after-layer.json",argv[2]);err|=cg_layer_json(&r,proof);}
 if(blockChanged){snprintf(proof,sizeof proof,"%s.after-block.json",argv[2]);err|=cg_block_json(&r,proof);}dwg_free(&r);return err?35:0;
}
