// Application-owned capability bridge; no DWG codec dependency.
#include <fcntl.h>
#include <unistd.h>
extern "C" int __wrap_open(const char*,int,...);
extern "C" int cg_markup_open(const char* path,int flags) {return __wrap_open(path,flags,0600);}
extern "C" int __wrap_access(const char* path,int) {
    int fd=__wrap_open(path,O_RDONLY);
    if(fd<0)return -1;
    close(fd);
    return 0;
}
