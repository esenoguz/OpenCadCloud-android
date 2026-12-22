#pragma once
static int cg_ac15_append_proof(Dwg_Data *drawing,Dwg_Object_BLOCK_HEADER *block,const char *donor) {
    Dwg_Object *last=block->last_entity ? dwg_ref_object(drawing,block->last_entity) : NULL;
    char path[4096];snprintf(path,sizeof path,"%s.ac15.json",donor);
    FILE *proof=fopen(path,"w");if(!proof)return 10;
    if(last && (last->supertype!=DWG_SUPERTYPE_ENTITY || last->tio.entity->nolinks ||
       !last->cg_next_start || last->cg_next_end<=last->cg_next_start)) {fclose(proof);return 20;}
    fprintf(proof,"{\"last\":%llu,\"nextStart\":%zu,\"nextEnd\":%zu,\"oldNext\":%llu}\n",
      (unsigned long long)(last?last->handle.value:0),last?last->cg_next_start:0,last?last->cg_next_end:0,
      (unsigned long long)(last && last->tio.entity->next_entity?last->tio.entity->next_entity->absolute_ref:0));
    fclose(proof);
    return 0;
}
