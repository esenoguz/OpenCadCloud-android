#pragma once

#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include "dwg.h"

// ACAD DSTYLE is entity-local. Never change the drawing's shared DIMSTYLE.
enum { CG_DSTYLE_LEGACY_SIZE = 62, CG_DSTYLE_UNICODE_SIZE = 67 };

static size_t cg_dimension_style_bytes(const Dwg_Data *drawing, double height, unsigned char *raw) {
    const int legacy = drawing->header.version < R_2007;
    const char name[] = "DSTYLE";
    size_t n = 0;
    raw[n++] = 0; // Extended data string (1000).
    raw[n++] = sizeof(name) - 1;
    if (legacy) {
        // R2000/R2004: one-byte length, big-endian DWG codepage, then bytes.
        raw[n++] = (unsigned char)(drawing->header.codepage >> 8);
        raw[n++] = (unsigned char)drawing->header.codepage;
        memcpy(raw + n, name, sizeof(name) - 1);
        n += sizeof(name) - 1;
    } else {
        // R2007+: 16-bit character count and UTF-16LE, without a terminator.
        raw[n++] = 0;
        for (size_t i = 0; i < sizeof(name) - 1; ++i) {
            raw[n++] = (unsigned char)name[i];
            raw[n++] = 0;
        }
    }
    raw[n++] = 2;
    raw[n++] = 0; // Opening control string.
    const unsigned char keys[] = {75, 76, 142, 140, 40};
    const double values[] = {height * 0.5, height, 1.0}; // DIMTSZ, DIMTXT, DIMSCALE.
    for (size_t i = 0; i < sizeof(keys); ++i) {
        raw[n++] = 70;
        raw[n++] = keys[i];
        raw[n++] = 0;
        if (i < 2) {
            raw[n++] = 70;
            raw[n++] = 1;
            raw[n++] = 0;
        } else {
            raw[n++] = 40;
            uint64_t bits;
            memcpy(&bits, &values[i - 2], sizeof(bits));
            for (unsigned j = 0; j < 8; ++j) raw[n++] = (unsigned char)(bits >> (8 * j));
        }
    }
    raw[n++] = 2;
    raw[n++] = 1; // Closing control string.
    return n;
}

static int dimension_style(Dwg_Data *d, Dwg_Object_Entity *e, double height) {
    if (!d || !e || e->num_eed || e->eed || !isfinite(height) || height <= 0) return 0;
    BITCODE_H app = dwg_find_tablehandle(d, "ACAD", "APPID");
    if (!app || !app->absolute_ref) return 0;
    Dwg_Eed *record = (Dwg_Eed *)calloc(1, sizeof(*record));
    if (!record) return 0;
    record->raw = (unsigned char *)malloc(CG_DSTYLE_UNICODE_SIZE);
    if (!record->raw) {
        free(record);
        return 0;
    }
    record->size = (BITCODE_BS)cg_dimension_style_bytes(d, height, record->raw);
    record->handle.code = 5;
    record->handle.value = app->absolute_ref;
    for (uint64_t h = app->absolute_ref; h; h >>= 8) ++record->handle.size;
    e->eed = record;
    e->num_eed = 1;
    return 1;
}

static int cg_dimension_style_matches(Dwg_Data *d, Dwg_Object_Entity *e) {
    // LibreDWG expands the one raw section into 13 values on read. Only the
    // first entry carries the bytes. Any further APPID section must disqualify it.
    if (!d || !e || !e->eed || (e->num_eed != 1 && e->num_eed != 13)) return 0;
    const Dwg_Eed *record = e->eed;
    size_t size = d->header.version < R_2007 ? CG_DSTYLE_LEGACY_SIZE : CG_DSTYLE_UNICODE_SIZE;
    if (!record->raw || record->size != size || record->handle.code != 5) return 0;
    BITCODE_H app = dwg_find_tablehandle(d, "ACAD", "APPID");
    if (!app || !app->absolute_ref || record->handle.value != app->absolute_ref) return 0;
    for (unsigned i = 1; i < e->num_eed; ++i) {
        const Dwg_Eed *part = &e->eed[i];
        if (part->size || part->raw || !part->data || part->handle.code != 5 ||
            part->handle.value != app->absolute_ref) return 0;
    }

    // The DIMTXT double precedes a 12-byte DIMSCALE record and the 2-byte close.
    // Recreate all bytes so a similarly named foreign override cannot pass.
    const unsigned char *encoded = record->raw + size - 2 - 12 - 8;
    uint64_t bits = 0;
    for (unsigned i = 0; i < 8; ++i) bits |= (uint64_t)encoded[i] << (8 * i);
    double height;
    memcpy(&height, &bits, sizeof(height));
    if (!isfinite(height) || height <= 0) return 0;
    unsigned char expected[CG_DSTYLE_UNICODE_SIZE];
    return cg_dimension_style_bytes(d, height, expected) == size &&
           !memcmp(expected, record->raw, size);
}
