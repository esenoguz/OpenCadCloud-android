#pragma once
#include <stddef.h>
#include <stdint.h>
typedef struct {
 uint64_t input, inputBytes, output, compressed, uncompressed, encoding;
} CgPage2007;
#ifdef __cplusplus
extern "C" {
#endif
int cg_parallel_r2007(const unsigned char*,size_t,unsigned char*,size_t,const CgPage2007*,size_t);
#ifdef __cplusplus
}
#endif
