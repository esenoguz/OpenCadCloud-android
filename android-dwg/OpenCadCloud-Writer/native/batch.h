#pragma once
#include <stdint.h>

typedef struct {
    int color;
    double x, y, width, height;
    const char *payload;
} CgBatchItem;

#ifdef __cplusplus
extern "C" {
#endif
int cg_batch_donor(const char *input, const char *donor, const CgBatchItem *items,
                   unsigned count, int drawing, uint64_t *next_handle);
#ifdef __cplusplus
}
#endif
