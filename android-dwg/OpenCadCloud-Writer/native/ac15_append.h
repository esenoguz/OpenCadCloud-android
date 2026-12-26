#pragma once

static Dwg_Object *cg_ac15_explicit_entity(Dwg_Data *drawing, uint64_t handle) {
    Dwg_Object *object = dwg_resolve_handle_silent(drawing, handle);
    if (!object || object->supertype != DWG_SUPERTYPE_ENTITY || !object->tio.entity ||
        object->tio.entity->nolinks) return NULL;
    return object;
}

// The predecessor points to the first removed record. The successor points
// back to the last, which is a separate frame for standalone text.
static int cg_ac15_splice(Dwg_Data *drawing, Dwg_Object_BLOCK_HEADER *block,
                          Dwg_Object *first, Dwg_Object *last, const char *donor) {
    uint64_t begin = first->handle.value, end = last->handle.value;
    Dwg_Object_Ref *before = first->tio.entity->prev_entity;
    Dwg_Object_Ref *after = last->tio.entity->next_entity;
    uint64_t prev = before ? before->absolute_ref : 0;
    uint64_t next = after ? after->absolute_ref : 0;
    if (prev == begin || prev == end || next == begin || next == end || (prev && prev == next)) return 20;
    uint64_t head = block->first_entity ? block->first_entity->absolute_ref : 0;
    uint64_t tail = block->last_entity ? block->last_entity->absolute_ref : 0;
    if (!head || !tail || (head == begin) != (prev == 0) || (tail == end) != (next == 0)) return 20;
    if (first != last && (head == end || tail == begin)) return 20;

    uint64_t neighbors[2] = {prev, next}, removed[2] = {begin, end};
    size_t start[2], stop[2];
    for (int i = 0; i < 2; ++i) {
        if (!neighbors[i]) continue;
        Dwg_Object *neighbor = cg_ac15_explicit_entity(drawing, neighbors[i]);
        if (!neighbor) return 20;
        start[i] = i ? neighbor->cg_prev_start : neighbor->cg_next_start;
        stop[i] = i ? neighbor->cg_prev_end : neighbor->cg_next_end;
        Dwg_Object_Ref *old = i ? neighbor->tio.entity->prev_entity : neighbor->tio.entity->next_entity;
        if (!start[i] || stop[i] <= start[i] || !old || old->absolute_ref != removed[i]) return 20;
    }

    char path[4096];
    int length = snprintf(path, sizeof path, "%s.ac15.json", donor);
    if (length < 0 || (size_t)length >= sizeof path) return 10;
    FILE *links = fopen(path, "w");
    if (!links) return 10;
    fprintf(links, "{\"removed\":%llu,\"removedLast\":%llu,\"previous\":%llu,\"next\":%llu,\"patches\":[",
            (unsigned long long)begin, (unsigned long long)end, (unsigned long long)prev, (unsigned long long)next);
    int emitted = 0;
    for (int i = 0; i < 2; ++i) {
        if (!neighbors[i]) continue;
        fprintf(links, "%s{\"handle\":%llu,\"start\":%zu,\"end\":%zu,\"old\":%llu,\"value\":%llu}",
                emitted++ ? "," : "", (unsigned long long)neighbors[i], start[i], stop[i],
                (unsigned long long)removed[i], (unsigned long long)neighbors[1-i]);
    }
    fputs("]}", links);
    int failed = ferror(links);
    if (fclose(links) || failed) return 10;
    if (head == begin) block->first_entity = dwg_add_handleref(drawing, 4, next, NULL);
    if (tail == end) block->last_entity = dwg_add_handleref(drawing, 4, prev, NULL);
    return block->first_entity && block->last_entity ? 0 : 20;
}

static int cg_ac15_remove(Dwg_Data *drawing, Dwg_Object_BLOCK_HEADER *block,
                          uint64_t target, const char *donor) {
    Dwg_Object *removed = cg_ac15_explicit_entity(drawing, target);
    return removed ? cg_ac15_splice(drawing, block, removed, removed, donor) : 20;
}

static inline int cg_ac15_remove_pair(Dwg_Data *drawing, Dwg_Object_BLOCK_HEADER *block,
                                     uint64_t target, const char *donor) {
    if (!target || target == UINT64_MAX) return 20;
    Dwg_Object *text = cg_ac15_explicit_entity(drawing, target);
    Dwg_Object *frame = cg_ac15_explicit_entity(drawing, target + 1);
    if (!text || text->fixedtype != DWG_TYPE_MTEXT || !frame || frame->fixedtype != DWG_TYPE_LWPOLYLINE)
        return 20;
    Dwg_Object_Ref *forward = text->tio.entity->next_entity;
    Dwg_Object_Ref *back = frame->tio.entity->prev_entity;
    if (!forward || forward->absolute_ref != target + 1 || !back || back->absolute_ref != target) return 20;
    return cg_ac15_splice(drawing, block, text, frame, donor);
}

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
