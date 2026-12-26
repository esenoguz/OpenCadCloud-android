#pragma once

// Historical saves appended the dimension and seven display records together.
// The decimal suffix was assigned before replacing the model-space handle.
// Require the complete drawing pattern, even on the application layer.
static int historical_label(void *object, const char *type, const char *field, const char *expected) {
    char *value = NULL;
    int allocated = 0;
    int match = dwg_dynapi_entity_utf8text(object, type, field, &value, &allocated, NULL) &&
                value && !strcmp(value, expected);
    if (allocated) free(value);
    return match;
}

static int historical_dimension(Dwg_Data *d, Dwg_Object *header) {
    uint64_t base = header->handle.value;
    Dwg_Object_BLOCK_HEADER *block = header->tio.object->tio.BLOCK_HEADER;
    if (!block || !block->anonymous || !block->block_entity || base < 2 ||
        block->hasattrs || block->xrefoverlaid || block->preview_size ||
        (block->layout && block->layout->absolute_ref)) return 0;
    Dwg_Object *start = dwg_ref_object(d, block->block_entity);
    if (!start || start->fixedtype != DWG_TYPE_BLOCK || !start->tio.entity->layer) return 0;
    char expected[48];
    snprintf(expected, sizeof expected, "*D%llu", (unsigned long long)(base - 1));
    if (!historical_label(start->tio.entity->tio.BLOCK, "BLOCK", "name", expected) ||
        !historical_label(block, "BLOCK_HEADER", "name", "*D")) return 0;
    BITCODE_H layer = start->tio.entity->layer;
    Dwg_Object *owner = dwg_ref_object(d, layer);
    if (!owner || owner->fixedtype != DWG_TYPE_LAYER) return 0;
    Dwg_Object_LAYER *l = owner->tio.object->tio.LAYER;
    if (l->locked || l->off || l->frozen ||
        (!historical_label(l, "LAYER", "name", OCC_DIMENSION) &&
         !historical_label(l, "LAYER", "name", "OpenCadCloud"))) return 0;
    double height = 0;
    if (!dimension_parts(d, header, layer, &height)) return 0;
    Dwg_Entity_LINE *lines[3];
    Dwg_Entity_MTEXT *label = NULL;
    for (int i = 1; i <= 6; ++i) {
        Dwg_Object *part = dwg_resolve_handle_silent(d, base + i);
        if (!part || part->supertype != DWG_SUPERTYPE_ENTITY) return 0;
        Dwg_Object_Entity *e = part->tio.entity;
        if (!e->ownerhandle || e->ownerhandle->absolute_ref != base || e->num_eed ||
            !e->layer || e->layer->absolute_ref != layer->absolute_ref ||
            e->color.index != start->tio.entity->color.index) return 0;
        if (i >= 2 && i <= 4) lines[i - 2] = e->tio.LINE;
        if (i == 5) label = e->tio.MTEXT;
    }
    // Reconstruct the two 45-degree ticks and the centered numeric label.
    double x = lines[0]->start.x, y = lines[0]->start.y;
    double end_x = lines[0]->end.x, end_y = lines[0]->end.y;
    double length = hypot(end_x - x, end_y - y);
    if (!isfinite(length) || length <= 0 || !label || label->attachment != 5) return 0;
    double ux = (end_x - x) / length, uy = (end_y - y) / length;
    double tx = (ux - uy) * (height * .5), ty = (uy + ux) * (height * .5);
    for (int i = 0; i < 2; ++i) {
        double cx = i ? end_x : x, cy = i ? end_y : y;
        Dwg_Entity_LINE *tick = lines[i + 1];
        if (tick->start.x != cx - tx || tick->start.y != cy - ty ||
            tick->end.x != cx + tx || tick->end.y != cy + ty) return 0;
    }
    snprintf(expected, sizeof expected, "%.2f", length);
    return label->ins_pt.x == (x + end_x) / 2 - uy * height &&
           label->ins_pt.y == (y + end_y) / 2 + ux * height &&
           historical_label(label, "MTEXT", "text", expected);
}

// Candidates are sorted so all incoming references can be checked in one pass.
typedef struct {
    uint64_t base;
    BITCODE_H allowed[32];
    unsigned count;
    int used;
} DisplayCandidate;

static int compare_displays(const void *a, const void *b) {
    uint64_t left = ((const DisplayCandidate *)a)->base;
    uint64_t right = ((const DisplayCandidate *)b)->base;
    return (left > right) - (left < right);
}

static DisplayCandidate *display_for(DisplayCandidate *items, unsigned n, uint64_t handle) {
    unsigned low = 0, high = n;
    while (low < high) {
        unsigned mid = low + (high - low) / 2;
        if (items[mid].base > handle) high = mid;
        else low = mid + 1;
    }
    return low && handle - items[low - 1].base <= 6 ? &items[low - 1] : NULL;
}

static void protect_display(DisplayCandidate *items, unsigned n, uint64_t handle, BITCODE_H ref) {
    DisplayCandidate *item = display_for(items, n, handle);
    if (!item || item->used) return;
    if (ref) for (unsigned i = 0; i < item->count; ++i)
        if (item->allowed[i] == ref) return;
    item->used = 1;
}

// EED 1005 and XRECORD object IDs are numeric, outside the normal handle array.
static void protect_data_links(Dwg_Data *d, DisplayCandidate *items, unsigned n) {
    for (unsigned i = 0; i < d->num_objects; ++i) {
        Dwg_Object *obj = &d->object[i];
        unsigned count = 0;
        Dwg_Eed *eed = NULL;
        if (obj->supertype == DWG_SUPERTYPE_ENTITY && obj->tio.entity) {
            eed = obj->tio.entity->eed;
            count = obj->tio.entity->num_eed;
        } else if (obj->supertype == DWG_SUPERTYPE_OBJECT && obj->tio.object) {
            eed = obj->tio.object->eed;
            count = obj->tio.object->num_eed;
        }
        for (unsigned j = 0; eed && j < count; ++j)
            if (eed[j].data && eed[j].data->code == 5)
                protect_display(items, n, eed[j].data->u.eed_5.entity, NULL);
        if (obj->fixedtype != DWG_TYPE_XRECORD) continue;
        Dwg_Object_XRECORD *record = obj->tio.object->tio.XRECORD;
        for (Dwg_Resbuf *p = record->xdata; p; p = p->nextrb) {
            int type = dwg_resbuf_value_type(p->type);
            if (type == DWG_VT_HANDLE || type == DWG_VT_OBJECTID)
                protect_display(items, n, p->value.absref, NULL);
        }
    }
}

#include "dimension_batches.h"
