/* Link against bits.c with and without the Android window optimization.
 * Compare every value and cursor with a bytewise oracle on complete inputs.
 * The printed digest includes truncated inputs for differential checks. */
#include "bits.h"
#include <assert.h>
#include <stdio.h>
#include <string.h>

int main(void) {
  unsigned char data[96];
  uint32_t seed = 439;
  uint64_t digest = 0;
  unsigned cases = 0;
  for (int sample = 0; sample < 64; ++sample) {
    for (unsigned i = 0; i < sizeof data; ++i) {
      seed = seed * 1664525u + 1013904223u;
      data[i] = seed >> 24;
    }
    for (unsigned w = 2; w <= 8; w *= 2)
      for (unsigned start = 0; start < 32; ++start)
        for (unsigned bit = 0; bit < 8; ++bit)
          for (unsigned n = 0; n <= w + 2; ++n) {
            Bit_Chain dat = {0};
            dat.chain = data;
            dat.size = start + n;
            dat.byte = start;
            dat.bit = bit;
            uint64_t value = w == 8 ? bit_read_RLL(&dat)
                           : w == 4 ? bit_read_RL(&dat) : bit_read_RS(&dat);
            if (n >= w + (bit != 0)) {
              uint64_t expected = 0;
              for (unsigned j = 0; j < w; ++j) {
                unsigned i = start + j;
                unsigned byte = (data[i] << bit) | (data[i+1] >> (8-bit));
                expected |= (uint64_t)(byte & 255) << (8*j);
              }
              assert(expected == value && dat.byte == start+w && dat.bit == bit);
            }
            digest = (digest * 1099511628211ULL) ^ value;
            digest = (digest * 1099511628211ULL) ^ (dat.byte * 8 + dat.bit);
            ++cases;
          }
  }
  printf("%u %llx\n", cases, (unsigned long long)digest);
}
