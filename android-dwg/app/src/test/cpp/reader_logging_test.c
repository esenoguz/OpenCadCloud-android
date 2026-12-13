/* Compile for ARM64 with CG_DWG_ALLOCATOR and NDEBUG, then repeat
 * with USE_TRACING. Link bits.c with --gc-sections. Verify that even omitted log arguments run once. */
#include "config.h"
#include "bits.h"
#include "logging.h"

unsigned int loglevel;
static unsigned calls[10];
void logger(const unsigned level, const char *restrict fmt, ...) {
  (void)fmt;
  ++calls[level];
}
static unsigned errors, warnings;
void log_error(const char *restrict fmt, ...) { (void)fmt; ++errors; }
void log_warn(const char *restrict fmt, ...) { (void)fmt; ++warnings; }

int main(void) {
  unsigned char data[] = {0x80,0};
  Bit_Chain reader = {0};
  reader.chain = data;
  reader.size = sizeof data;
  unsigned cursor = 0;
  LOG_INFO("%u", ++cursor);
  LOG_TRACE("%u %u", ++cursor, (unsigned)bit_read_B(&reader));
  if(reader.byte != 0 || reader.bit != 1) return 2;
  LOG_HANDLE("%u", ++cursor);
  LOG_INSANE("%u", ++cursor);
  LOG_ALL("%u", ++cursor);
  LOG_ERROR("%u", ++cursor);
  LOG_WARN("%u", ++cursor);
  if (cursor != 7 || errors != 1 || warnings != 1 || calls[DWG_LOGLEVEL_INFO] != 1)
    return 1;
#if defined(__ANDROID__) && defined(CG_DWG_ALLOCATOR) && defined(NDEBUG) && !defined(USE_TRACING)
  const unsigned expected = 0;
#else
  const unsigned expected = 1;
#endif
  return calls[DWG_LOGLEVEL_TRACE] != expected || calls[DWG_LOGLEVEL_HANDLE] != expected
      || calls[DWG_LOGLEVEL_INSANE] != expected || calls[DWG_LOGLEVEL_ALL] != expected;
}
