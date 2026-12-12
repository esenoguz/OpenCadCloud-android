#pragma once
#ifdef __cplusplus
extern "C" {
#endif
#include "dwg.h"
#include "bits.h"
void cg_lazy_reset(void);
void cg_lazy_register_stream(unsigned char*,size_t);
int cg_lazy_pin_stream(void*);
int cg_lazy_defer_eed(Bit_Chain*,Dwg_Object_Object*);
int cg_lazy_defer_unknown(Bit_Chain*,Dwg_Object*,size_t);
int cg_lazy_materialize_eed(Dwg_Object_Object*);
int cg_lazy_materialize_unknown(Dwg_Object*);
size_t cg_lazy_eed_count(void);
size_t cg_lazy_unknown_count(void);
size_t cg_lazy_source_bytes(void);
#ifdef __cplusplus
}
#endif
