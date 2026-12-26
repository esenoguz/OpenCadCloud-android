/* Append-only batch. The managed container verifies the complete sparse donor
 * against the original before the application can publish any output. */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <inttypes.h>
#include "dwg.h"
#include "dwg_api.h"
#include "batch.h"
#include "ac15_append.h"

extern int cg_append_draft(Dwg_Data *, const CgBatchItem *, uint64_t);
extern int cg_append_cloud(Dwg_Data *, const CgBatchItem *, uint64_t);
extern int cg_ac21_donor_sections(Dwg_Data *,const char *);
#include "output_layer.h"
extern int cg_model_json(Dwg_Data *,const char *);
extern int cg_layer_json(Dwg_Data *,const char *);
extern int cg_block_json(Dwg_Data *,const char *);
extern int cg_annotation_headers_only;

static int proof(Dwg_Data *dwg, const char *donor, const char *stage, int layer, int blocks) {
    char path[4096];
    snprintf(path,sizeof path,"%s.%s-model.json",donor,stage);
    if (cg_model_json(dwg,path)) return 1;
    if (layer) {
        snprintf(path,sizeof path,"%s.%s-layer.json",donor,stage);
        if (cg_layer_json(dwg,path)) return 1;
    }
    if (blocks) {
        snprintf(path,sizeof path,"%s.%s-block.json",donor,stage);
        if (cg_block_json(dwg,path)) return 1;
    }
    return 0;
}

static int links(Dwg_Data *dwg, Dwg_Object *object, uint64_t previous, uint64_t next) {
    if (object->supertype!=DWG_SUPERTYPE_ENTITY) return 1;
    Dwg_Object_Entity *entity=object->tio.entity;
    entity->nolinks=0;
    entity->prev_entity=dwg_add_handleref(dwg,4,previous,NULL);
    entity->next_entity=dwg_add_handleref(dwg,4,next,NULL);
    return !entity->prev_entity || !entity->next_entity;
}

/* R2000 stores a linked list instead of a model-space entity vector. Only
 * the old tail is patched by the managed writer, which verifies its source bits. */
static int link_ac15(Dwg_Data *dwg, unsigned first, unsigned count, unsigned width, uint64_t tail) {
    for (unsigned i=0;i<count;i++) {
        Dwg_Object *item=&dwg->object[first+i*width];
        Dwg_Object *owner=&item[width-1];
        uint64_t next=i+1<count ? owner[width].handle.value : 0;
        if (links(dwg,owner,tail,next)) return 1;
        tail=owner->handle.value;
        if (width==6 && (links(dwg,&item[2],0,item[3].handle.value) ||
                         links(dwg,&item[3],item[2].handle.value,0))) return 1;
    }
    return 0;
}

static int valid_cloud(const Dwg_Object *records) {
    static const unsigned kinds[]={DWG_TYPE_BLOCK_HEADER,DWG_TYPE_BLOCK,DWG_TYPE_LWPOLYLINE,
                                    DWG_TYPE_MTEXT,DWG_TYPE_ENDBLK,DWG_TYPE_INSERT};
    for (unsigned i=0;i<6;i++) if (records[i].fixedtype!=kinds[i]) return 0;
    const Dwg_Entity_INSERT *insert=records[5].tio.entity->tio.INSERT;
    return records[2].handle.value+1==records[3].handle.value &&
           insert->block_header && insert->block_header->absolute_ref==records[0].handle.value;
}

static int create_donor(Dwg_Data *dwg, const char *donor, const CgBatchItem *items,
                        unsigned count, int drawing, uint64_t *seed) {
    const unsigned original=dwg->num_objects;
    const int ac15=dwg->header.version==R_2000, ac21=dwg->header.version==R_2007;
    if (!ac15 && !ac21 && dwg->header.version!=R_2004 && dwg->header.version!=R_2010 &&
        dwg->header.version!=R_2013 && dwg->header.version!=R_2018) return 1;
    Dwg_Object *model=dwg_model_space_object(dwg);
    if (!model || model->fixedtype!=DWG_TYPE_BLOCK_HEADER) return 2;
    Dwg_Object_BLOCK_HEADER *space=model->tio.object->tio.BLOCK_HEADER;
    if (ac15 && cg_ac15_append_proof(dwg,space,donor)) return 3;
    uint64_t tail=ac15 && space->last_entity ? space->last_entity->absolute_ref : 0;
    if (proof(dwg,donor,"before",1,!drawing)) return 4;
    uint64_t layer=0, layer_control=0, block_control=0;
    int created=0;
    for (unsigned i=0;i<original;i++)
        if (dwg->object[i].fixedtype==DWG_TYPE_BLOCK_CONTROL) block_control=dwg->object[i].handle.value;
    const char *output = OCC_MARKUP;
    if (drawing) {
        for (unsigned i=0; i<count; ++i) {
            const char *payload=items[i].payload;
            int text=payload[0]=='6' || (!strncmp(payload,"1 1 ",4) && strstr(payload,"\nTEXT_FRAME"));
            const char *layer_name=text ? OCC_TEXT : OCC_DRAWING;
            if (i && strcmp(output,layer_name)) return 5;
            output=layer_name;
        }
    }
    if (cg_output_layer(dwg,output,&layer,&layer_control,&created)) return 5;
    const unsigned first=dwg->num_objects, width=drawing ? 1 : 6;
    if (first-original!=(unsigned)created || (!drawing && !block_control)) return 6;
    for (unsigned i=0;i<count;i++) {
        unsigned index=dwg->num_objects;
        int status=drawing ? cg_append_draft(dwg,&items[i],layer) : cg_append_cloud(dwg,&items[i],layer);
        if (status || dwg->num_objects-index!=width) return 7;
        if (!drawing && !valid_cloud(&dwg->object[index])) return 8;
    }
    if (ac15 && link_ac15(dwg,first,count,width,tail)) return 9;
    // Appending may relocate the object array. Reacquire all source pointers.
    model=dwg_model_space_object(dwg);
    if (!model) return 10;
    unsigned total=dwg->num_objects;
    unsigned *types=calloc(total,sizeof(*types));
    if (!types) return 11;
    uint64_t high=0;
    for (unsigned i=0;i<total;i++) {
        Dwg_Object *object=&dwg->object[i];
        types[i]=object->type;
        if (object->handle.value>high) high=object->handle.value;
        if (i<original && object!=model && !(created && object->handle.value==layer_control) &&
            !(!drawing && object->handle.value==block_control)) object->type=DWG_TYPE_UNUSED;
    }
    int error=ac21 ? cg_ac21_donor_sections(dwg,donor) : dwg_write_file(donor,dwg);
    for (unsigned i=0;i<total && i<dwg->num_objects;i++) dwg->object[i].type=types[i];
    free(types);
    if (error>=DWG_ERR_CRITICAL || dwg->num_objects!=total || high==UINT64_MAX) return 12;
    *seed=high+1;
    if (dwg->header_vars.HANDSEED && dwg->header_vars.HANDSEED->absolute_ref>*seed)
        *seed=dwg->header_vars.HANDSEED->absolute_ref;
    char path[4096];
    snprintf(path,sizeof path,"%s.annotation.json",donor);
    FILE *out=fopen(path,"w");
    if (!out) return 13;
    fprintf(out,"{\"layer\":%" PRIu64 ",\"layerControl\":%" PRIu64 ",\"layerCreated\":%d,"
                "\"blockControl\":%" PRIu64 ",\"drawingAdded\":[",layer,layer_control,created,block_control);
    for (unsigned i=first;i<total;i++)
        fprintf(out,"%s%" PRIu64,i==first?"":",",(uint64_t)dwg->object[i].handle.value);
    fputs("]}",out);
    int failed=ferror(out);
    if (fclose(out) || failed) return 14;
    if (ac15 || ac21) return proof(dwg,donor,"after",created,!drawing);
    // Match the serial writer: read the encoded sparse model and tables back independently.
    dwg_free(dwg);
    memset(dwg,0,sizeof(*dwg));
    if (dwg_read_file(donor,dwg)>=DWG_ERR_CRITICAL) return 15;
    return proof(dwg,donor,"after",created,!drawing);
}

int cg_batch_donor(const char *input, const char *donor, const CgBatchItem *items,
                   unsigned count, int drawing, uint64_t *next_handle) {
    if (count<2 || count>256 || strlen(donor)>4000 || !strcmp(input,donor) || access(donor,F_OK)==0)
        return 16;
    FILE *source=fopen(input,"rb");
    if (!source) return 17;
    char signature[6];
    size_t length=fread(signature,1,sizeof signature,source);
    fclose(source);
    if (length!=6) return 17;
    Dwg_Data dwg={0};
    cg_annotation_headers_only=drawing || !memcmp(signature,"AC1015",6) ? 0 : 1;
    int status=dwg_read_file(input,&dwg);
    cg_annotation_headers_only=0;
    int result=status>=DWG_ERR_CRITICAL ? 18 : create_donor(&dwg,donor,items,count,drawing,next_handle);
    dwg_free(&dwg);
    return result;
}
