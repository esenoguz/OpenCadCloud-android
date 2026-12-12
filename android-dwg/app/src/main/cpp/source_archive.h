#pragma once
#include "parallel_pages.h"
#ifdef __cplusplus
extern "C" {
#endif
void cg_archive_input(const char*);
void cg_archive_register(unsigned char*,size_t,const CgPage2007*,size_t);
int cg_archive_release(void*);
void cg_archive_reset(void);
#ifdef __cplusplus
}
#endif
