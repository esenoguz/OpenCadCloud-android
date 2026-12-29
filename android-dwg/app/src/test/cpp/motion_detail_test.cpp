#include "vulkan/motion_detail.h"
#include <cassert>
#include <limits>

int main() {
  MotionDetail quality;
  const double frame = 1000.0/60;
  for (int i=0;i<8;++i) {
    assert(!quality.allow(frame));
    quality.sample(3.0);
  }
  assert(quality.allow(frame));
  quality.sample(9.0);
  assert(quality.allow(frame));
  quality.sample(15.0);
  assert(!quality.allow(frame));
  for (int i=0;i<12;++i) {
    quality.sample(2.0);
    assert(!quality.allow(frame));
  }
  for (int i=0;i<30;++i) quality.sample(2.0);
  assert(quality.allow(frame));
  quality.sample(7.0);
  assert(!quality.allow(frame/2));
  quality.sample(std::numeric_limits<double>::quiet_NaN());
  assert(!quality.allow(frame));
  for (int i=0;i<12;++i) quality.sample(7.0);
  assert(!quality.allow(frame*2));
  assert(!quality.allow(0));
}
