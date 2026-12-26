#pragma once

enum { MAX_DISPLAY_CLEANUP = 1024 };
static int protect_batch(Dwg_Data *d, DisplayCandidate *items, unsigned n) {
    qsort(items, n, sizeof(*items), compare_displays);
    for (unsigned i = 1; i < n; ++i)
        if (items[i].base - items[i-1].base <= 6) return 0;
    for (unsigned i = 0; i < d->num_object_refs; ++i) {
        BITCODE_H ref = d->object_ref[i];
        if (ref) protect_display(items, n, ref->absolute_ref, ref);
    }
    protect_data_links(d, items, n);
    return 1;
}

// Limit removals and scratch memory, not the number of live dimensions preceding an orphan.
static unsigned cleanup_displays(Dwg_Data *d, Dwg_Object_BLOCK_CONTROL *table, uint64_t *removed) {
    unsigned limit = table->num_entries < MAX_DISPLAY_CLEANUP ? table->num_entries : MAX_DISPLAY_CLEANUP;
    DisplayCandidate *items = (DisplayCandidate *)calloc(limit, sizeof(*items));
    if (!items) return 0;
    unsigned indices[MAX_DISPLAY_CLEANUP];
    unsigned count = 0, cursor = 0;
    while (cursor < table->num_entries && count < limit) {
        unsigned first = cursor, n = 0;
        memset(items, 0, limit * sizeof(*items));
        while (cursor < table->num_entries && n < limit) {
            BITCODE_H ref = table->entries[cursor++];
            Dwg_Object *header = ref ? dwg_ref_object(d, ref) : NULL;
            if (!header || header->fixedtype != DWG_TYPE_BLOCK_HEADER || !historical_dimension(d, header)) continue;
            items[n].base = header->handle.value;
            items[n].count = private_display(d, header, ref, NULL, items[n].allowed);
            if (items[n].count) ++n;
        }
        if (!n) break;
        if (!protect_batch(d, items, n)) { free(items); return 0; }
        for (unsigned i = first; i < cursor && count < limit; ++i) {
            BITCODE_H ref = table->entries[i];
            DisplayCandidate *item = ref ? display_for(items, n, ref->absolute_ref) : NULL;
            if (!item || item->used || item->allowed[1] != ref) continue;
            indices[count] = i;
            removed[count++] = item->base;
        }
    }
    // Do not touch the table until every batch has passed validation.
    unsigned kept = 0, next = 0;
    for (unsigned i = 0; i < table->num_entries; ++i) {
        if (next < count && indices[next] == i) ++next;
        else table->entries[kept++] = table->entries[i];
    }
    table->num_entries = kept;
    free(items);
    return count;
}
