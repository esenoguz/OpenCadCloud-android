#pragma once

// Our display records have consecutive handles: header, BLOCK, three lines,
// label and ENDBLK. Never infer ownership from the anonymous name alone.
static int dimension_parts(Dwg_Data *d, Dwg_Object *header, BITCODE_H layer, double *height) {
    if (!header || header->fixedtype != DWG_TYPE_BLOCK_HEADER || !layer) return 0;
    Dwg_Object_BLOCK_HEADER *block = header->tio.object->tio.BLOCK_HEADER;
    uint64_t base = header->handle.value;
    if (!base || base > UINT64_MAX - 6 || !block->anonymous || block->blkisxref ||
        block->num_inserts || !block->block_entity || !block->endblk_entity ||
        block->block_entity->absolute_ref != base + 1 || block->endblk_entity->absolute_ref != base + 6)
        return 0;
    int linked = d->header.version == R_2000;
    if (!linked && (block->num_owned != 4 || !block->entities)) return 0;
    Dwg_Object *next = linked ? get_first_owned_entity(header) : NULL;
    for (unsigned i = 0; i < 4; ++i) {
        if (!linked && !block->entities[i]) return 0;
        Dwg_Object *child = linked ? next : dwg_ref_object(d, block->entities[i]);
        if (!child || child->handle.value != base + i + 2 ||
            child->fixedtype != (i == 3 ? DWG_TYPE_MTEXT : DWG_TYPE_LINE)) return 0;
        Dwg_Object_Entity *part = child->tio.entity;
        if (!part->ownerhandle || part->ownerhandle->absolute_ref != base ||
            !part->layer || part->layer->absolute_ref != layer->absolute_ref ||
            part->num_reactors || part->num_eed) return 0;
        if (i == 3) *height = part->tio.MTEXT->text_height;
        if (linked) next = get_next_owned_entity(header, child);
    }
    return !next && isfinite(*height) && *height > 0;
}

static int dimension_display(Dwg_Data *d, Dwg_Object_Entity *entity, double *height) {
    Dwg_DIMENSION_common *dim = entity->tio.DIMENSION_common;
    if (!dim->block || dim->extrusion.x || dim->extrusion.y ||
        (dim->extrusion.z && dim->extrusion.z != 1)) return 0;
    return dimension_parts(d, dwg_ref_object(d, dim->block), entity->layer, height);
}

// Every allowed incoming reference has to be a specific field of the block,
// its control table entry or the dimension being replaced.
static int private_display(Dwg_Data *d, Dwg_Object *header, BITCODE_H entry,
                           BITCODE_H reference, BITCODE_H *allowed) {
    uint64_t base = header->handle.value;
    Dwg_Object_BLOCK_HEADER *block = header->tio.object->tio.BLOCK_HEADER;
    if (header->tio.object->num_reactors || header->tio.object->num_eed ||
        (header->tio.object->xdicobjhandle && header->tio.object->xdicobjhandle->absolute_ref)) return 0;
    allowed[0] = reference;
    allowed[1] = entry;
    allowed[2] = block->block_entity;
    allowed[3] = block->endblk_entity;
    allowed[4] = block->first_entity;
    allowed[5] = block->last_entity;
    unsigned count = 6;
    if (d->header.version != R_2000)
        for (int i = 0; i < 4; ++i) allowed[count++] = block->entities[i];
    for (int i = 1; i <= 6; ++i) {
        Dwg_Object *part = dwg_resolve_handle_silent(d, base + i);
        if (!part || part->supertype != DWG_SUPERTYPE_ENTITY ||
            (i == 1 && part->fixedtype != DWG_TYPE_BLOCK) ||
            (i == 6 && part->fixedtype != DWG_TYPE_ENDBLK)) return 0;
        Dwg_Object_Entity *child = part->tio.entity;
        if (child->num_reactors || (child->xdicobjhandle && child->xdicobjhandle->absolute_ref)) return 0;
        allowed[count++] = child->ownerhandle;
        allowed[count++] = child->prev_entity;
        allowed[count++] = child->next_entity;
    }
    return count;
}

static int retire_dimension(Dwg_Data *d, Dwg_Object_BLOCK_CONTROL *control,
                            Dwg_Object_Entity *entity, uint64_t *retired) {
    BITCODE_H reference = entity->tio.DIMENSION_common->block;
    uint64_t base = reference->absolute_ref;
    unsigned index = control->num_entries;
    for (unsigned i = 0; i < control->num_entries; ++i) {
        if (!control->entries[i] || control->entries[i]->absolute_ref != base) continue;
        if (index != control->num_entries) return 0;
        index = i;
    }
    if (index == control->num_entries) return 0;
    BITCODE_H allowed[32];
    unsigned count = private_display(d, dwg_ref_object(d, reference), control->entries[index], reference, allowed);
    if (!count) return 0;
    for (unsigned i = 0; i < d->num_object_refs; ++i) {
        BITCODE_H ref = d->object_ref[i];
        if (!ref || ref->absolute_ref < base || ref->absolute_ref > base + 6) continue;
        unsigned j = 0;
        while (j < count && allowed[j] != ref) ++j;
        if (j == count) return 0;
    }
    --control->num_entries;
    memmove(control->entries + index, control->entries + index + 1,
            (control->num_entries - index) * sizeof(*control->entries));
    *retired = base;
    return 1;
}

static int link_dimension_display(Dwg_Data *d, Dwg_Object_BLOCK_HEADER *block, uint64_t base) {
    block->first_entity = dwg_add_handleref(d, 4, base + 2, NULL);
    block->last_entity = dwg_add_handleref(d, 4, base + 5, NULL);
    if (!block->first_entity || !block->last_entity) return 0;
    for (int i = 2; i <= 5; ++i) {
        Dwg_Object *obj = dwg_resolve_handle_silent(d, base + i);
        if (!obj || obj->fixedtype != (i == 5 ? DWG_TYPE_MTEXT : DWG_TYPE_LINE)) return 0;
        Dwg_Object_Entity *child = obj->tio.entity;
        child->nolinks = 0;
        child->prev_entity = dwg_add_handleref(d, 4, i == 2 ? 0 : base + i - 1, NULL);
        child->next_entity = dwg_add_handleref(d, 4, i == 5 ? 0 : base + i + 1, NULL);
        if (!child->prev_entity || !child->next_entity) return 0;
    }
    return 1;
}
