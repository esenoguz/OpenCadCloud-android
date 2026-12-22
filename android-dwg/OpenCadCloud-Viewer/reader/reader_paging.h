#pragma once
#include <stddef.h>
#ifdef __cplusplus
extern "C" {
#endif
void cg_reader_paging_path(const char* path);
unsigned char* cg_page_objects(unsigned char* data,size_t size);
void cg_cool_objects(unsigned char* data);
void cg_free_objects(void* data);
size_t cg_paged_bytes(void);
#ifdef __cplusplus
}
#endif
