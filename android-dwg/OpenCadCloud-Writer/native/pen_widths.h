#pragma once
#include <math.h>
#include <stdlib.h>
#include <string.h>
#include "libredwg/include/dwg.h"

enum { CG_MAX_PEN_VERTICES = 256 };

typedef struct {
    int lineweight; /* Hundredths of a millimetre, or zero for geometric widths. */
    double widths[CG_MAX_PEN_VERTICES]; /* Full widths in drawing units. */
} CgPenStyle;

static int cg_parse_pen_style(const char *suffix, size_t count, CgPenStyle *style) {
    if (count < 2 || count > CG_MAX_PEN_VERTICES) return 0;
    style->lineweight = 25;
    if (!*suffix) return 1;
    char *end;
    if (!strncmp(suffix, "PEN ", 4)) {
        long weight = strtol(suffix + 4, &end, 10);
        if (*end) return 0;
        switch (weight) {
            case 13: case 25: case 40: /* Previously saved pen drafts. */
            case 15: case 30: case 50: case 60: case 70: case 90:
            case 100: case 120: case 140: case 158: case 200: case 211:
                style->lineweight = (int)weight;
                return 1;
            default:
                return 0;
        }
    }
    if (strncmp(suffix, "PENWIDTHS ", 10)) return 0;
    const char *token = suffix + 10;
    for (size_t i = 0; i < count; ++i) {
        double width = strtod(token, &end);
        if (!isfinite(width) || width <= 0 ||
            strspn(token, "+-.0123456789Ee") != (size_t)(end - token)) return 0;
        style->widths[i] = width;
        if (i + 1 < count) {
            if (*end != ' ') return 0;
            token = end + 1;
        } else if (*end) return 0;
    }
    style->lineweight = 0;
    return 1;
}

/* Only attach widths to a freshly created polyline. LibreDWG owns the array. */
static int cg_apply_pen_style(Dwg_Entity_LWPOLYLINE *polyline, size_t count, const CgPenStyle *style) {
    if (style->lineweight != 0) return 1;
    if (count < 2 || count > CG_MAX_PEN_VERTICES || count != polyline->num_points ||
        polyline->widths || polyline->num_widths) return 0;
    Dwg_LWPOLYLINE_width *widths = (Dwg_LWPOLYLINE_width *)calloc(count, sizeof(*widths));
    if (!widths) return 0;
    for (size_t i = 0; i < count; ++i) {
        /* DXF 40 and 41 describe the outgoing segment at this vertex. */
        size_t next = i + 1 < count ? i + 1 : ((polyline->flag & 512) ? 0 : i);
        widths[i].start = style->widths[i];
        widths[i].end = style->widths[next];
    }
    polyline->const_width = 0;
    polyline->flag = (polyline->flag & ~4) | 32;
    polyline->num_widths = (BITCODE_BL)count;
    polyline->widths = widths;
    return 1;
}
