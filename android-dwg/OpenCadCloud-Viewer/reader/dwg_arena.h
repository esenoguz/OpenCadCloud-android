#pragma once
// This allocator header is force-included before LibreDWG's source headers.
// Enable GNU declarations before libc's first include: otherwise memmem can
// receive an implicit int return type and truncate SAB pointers on 64-bit Linux.
#ifndef _GNU_SOURCE
#define _GNU_SOURCE 1
#endif
#include <stdlib.h>
#include <string.h>
#ifdef __cplusplus
extern "C" {
#endif
int cg_arena_begin(const char* path);
void cg_arena_limit(size_t bytes);
void cg_arena_ram_first(int enabled);
size_t cg_arena_spilled(void);
void cg_arena_end(void);
void cg_arena_cool(void);
size_t cg_arena_bytes(void);
size_t cg_arena_requested(void);
int cg_arena_owns(const void* ptr);
void* cg_malloc(size_t n);
void* cg_new_handle(size_t size);
void* cg_calloc(size_t n,size_t size);
void* cg_realloc(void* ptr,size_t n);
char* cg_strdup(const char* text);
void cg_free(void* ptr);
#ifdef __cplusplus
}
#endif
// Applied only to the pinned C reader, not Android/JNI/C++ runtime allocations.
#ifdef CG_DWG_ALLOCATOR
#define malloc(n) cg_malloc(n)
#define calloc(n,s) cg_calloc(n,s)
#define realloc(p,n) cg_realloc(p,n)
#define free(p) cg_free(p)
#define strdup(s) cg_strdup(s)
#endif
