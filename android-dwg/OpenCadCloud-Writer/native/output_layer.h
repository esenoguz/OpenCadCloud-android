#pragma once

#define OCC_DRAWING "OpenCadCloud-Drawing"
#define OCC_TEXT "OpenCadCloud-Text"
#define OCC_MARKUP "OpenCadCloud-Markup"
#define OCC_COORDINATE "OpenCadCloud-Coordinate"
#define OCC_DIMENSION "OpenCadCloud-Dimension"

int cg_output_layer(Dwg_Data *, const char *, uint64_t *, uint64_t *, int *);

static inline const char *draft_layer(long kind) {
    if (kind == 7) return OCC_COORDINATE;
    if (kind == 6) return OCC_TEXT;
    if (kind >= 3 && kind <= 5) return OCC_DIMENSION;
    return OCC_DRAWING;
}
