/* Build hash.c with CG_DWG_ALLOCATOR and force-include dwg_arena.h.
   Link this fixture with CG_DWG_ALLOCATOR but without the forced header. */
#include <assert.h>
#include <pthread.h>
#include <stdlib.h>
#include "hash.h"
static int fail;
void *cg_calloc(size_t n,size_t size) { return fail ? NULL : calloc(n,size); }
void *cg_malloc(size_t size) { return malloc(size); }
void cg_free(void *p) { free(p); }
static uint64_t key(unsigned i) {
  return i%3 ? i : (UINT64_C(1)<<48)+i;
}
static void *reader(void *data){
  dwg_inthash *map=data;
  for(unsigned i=1;i<=120000;i++)
    assert(hash_get(map,key(i))==(i%7 ? (uint64_t)i-1 : UINT64_MAX-i));
  return NULL;
}
int main(void){
  dwg_inthash *map=hash_new(16);
  assert(map);
  cg_hash_direct(map,2000);
  assert(!map->direct);
  fail=1;
  cg_hash_direct(map,30000);
  assert(!map->direct && !map->direct_size);
  fail=0;
  assert(!hash_set(map,1,0));
  cg_hash_direct(map,30000);
  assert(!map->direct && hash_get(map,1)==0);
  hash_free(map);
  map=hash_new(16);
  cg_hash_direct(map,30000);
  assert(map->direct && map->direct_size==60000);
  assert(hash_set(map,0,7)==-1 && hash_get(map,0)==HASH_NOT_FOUND);
  assert(hash_get(map,59999)==HASH_NOT_FOUND);
  assert(!hash_set(map,60000,0) && hash_get(map,60000)==0);
  assert(!hash_set(map,UINT64_MAX,17));
  for(unsigned i=1;i<=120000;i++){
    assert(!hash_set(map,key(i),i-1));
    if(!(i%7))assert(!hash_set(map,key(i),UINT64_MAX-i));
  }
  assert(hash_get(map,UINT64_MAX)==17);
  assert(hash_get(map,60000)==0);
  pthread_t thread;
  assert(!pthread_create(&thread,NULL,reader,map));
  reader(map);
  assert(!pthread_join(thread,NULL));
  hash_free(map);
  return 0;
}
