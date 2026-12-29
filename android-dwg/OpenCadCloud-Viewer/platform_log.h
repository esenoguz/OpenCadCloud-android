#pragma once
#ifdef __ANDROID__
#include <android/log.h>
#else
#include <stdio.h>
#include <stdarg.h>
#define ANDROID_LOG_INFO 4
static inline int __android_log_print(int priority, const char* tag, const char* format, ...) {
 (void)priority;fprintf(stderr,"%s: ",tag);
 va_list args;va_start(args,format);const int n=vfprintf(stderr,format,args);va_end(args);
 fputc('\n',stderr);return n;
}
#endif

// Discard diagnostic arguments before evaluation, including per-frame counters.
#ifdef OCC_PRODUCTION
#define OCC_LAB_LOG(...) ((void)0)
#else
#define OCC_LAB_LOG(...) __android_log_print(__VA_ARGS__)
#endif
