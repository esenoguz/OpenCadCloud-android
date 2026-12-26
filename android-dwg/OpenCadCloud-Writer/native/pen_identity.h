#pragma once

// ACAD binary XDATA is independent of the DWG text encoding. No new table
// record is needed and the marker follows the entity when the file is moved.
static const unsigned char pen_marker[] = {4, 10, 'O','C','C','_','P','E','N','_','0','1'};

static int mark_pen(Dwg_Data *d, Dwg_Object_Entity *e) {
    BITCODE_H app = dwg_find_tablehandle(d, "ACAD", "APPID");
    if (!app || !app->absolute_ref || e->num_eed) return 0;
    e->eed = calloc(1, sizeof(Dwg_Eed));
    if (!e->eed) return 0;
    e->num_eed = 1;
    e->eed->size = sizeof pen_marker;
    e->eed->handle.code = 5;
    e->eed->handle.value = app->absolute_ref;
    for (uint64_t h = app->absolute_ref; h; h >>= 8) e->eed->handle.size++;
    e->eed->raw = malloc(sizeof pen_marker);
    if (!e->eed->raw) return 0;
    memcpy(e->eed->raw, pen_marker, sizeof pen_marker);
    return 1;
}

static int marked_pen(Dwg_Data *d, Dwg_Object_Entity *e) {
    if (e->num_eed != 1 || !e->eed || !e->eed->raw || e->eed->size != sizeof pen_marker ||
        memcmp(e->eed->raw, pen_marker, sizeof pen_marker)) return 0;
    BITCODE_H app = dwg_find_tablehandle(d, "ACAD", "APPID");
    return app && app->absolute_ref && e->eed->handle.value == app->absolute_ref;
}

// A layer name alone never establishes ownership. Unmarked candidates need
// an independent match in the application's revision-bound pen journal.
static int pen_candidate(Dwg_Data *d, Dwg_Object *o) {
    if (!o || o->fixedtype != DWG_TYPE_LWPOLYLINE || !o->tio.entity) return 0;
    Dwg_Object_Entity *e = o->tio.entity;
    Dwg_Entity_LWPOLYLINE *p = e->tio.LWPOLYLINE;
    if (!p || !p->points || p->num_points < 2 || p->num_points > 256 || (p->flag & 512) ||
        p->num_bulges || p->num_vertexids || p->const_width || p->elevation || p->thickness ||
        p->extrusion.x || p->extrusion.y || (p->extrusion.z && p->extrusion.z != 1) ||
        e->invisible || e->num_reactors || e->has_ds_data || e->color.flag ||
        (e->xdicobjhandle && e->xdicobjhandle->absolute_ref) ||
        !valid_palette_color(e->color.index) || (e->num_eed && !marked_pen(d, e))) return 0;
    if (p->num_widths) {
        if (!p->widths || p->num_widths != p->num_points || e->linewt != 0) return 0;
        for (unsigned i = 0; i < p->num_points; ++i) {
            double width = p->widths[i].start;
            if (!isfinite(width) || width <= 0 || (i && p->widths[i-1].end != width)) return 0;
        }
    } else if (e->linewt > 23) return 0;
    Dwg_Object *lo = e->layer ? dwg_ref_object(d, e->layer) : NULL;
    if (!lo || lo->fixedtype != DWG_TYPE_LAYER) return 0;
    Dwg_Object_LAYER *layer = lo->tio.object->tio.LAYER;
    if (!layer || layer->off || layer->locked || layer->frozen) return 0;
    char *name = NULL;
    int allocated = 0;
    int match = dwg_dynapi_entity_utf8text(layer, "LAYER", "name", &name, &allocated, NULL)
        && name && (!strcasecmp(name, "OpenCadCloud") || !strcasecmp(name, OCC_DRAWING));
    if (allocated) free(name);
    return match;
}
