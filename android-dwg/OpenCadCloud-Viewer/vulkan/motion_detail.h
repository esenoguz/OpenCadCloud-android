#pragma once
#include <cmath>
#include <algorithm>

// Only affects navigation. A settled frame always requests the exact level.
// Timings are gathered after image fences signal, never by stalling for a query.
class MotionDetail {
  double mean = 0, recent = 0;
  unsigned samples = 0;
  bool active = false;
 public:
  void sample(double ms) {
    if (!(ms > 0) || !std::isfinite(ms)) {
      *this = {};
      return;
    }
    mean = samples ? mean * .875 + ms * .125 : ms;
    // Slow frames hold us back even after switching to a cheap preview.
    recent = std::max(ms, recent * .975);
    if (samples < 8) ++samples;
  }
  bool allow(double frameMs) {
    if (samples < 8 || !(frameMs > 0) || !std::isfinite(frameMs)) return active = false;
    const double budget = std::min(frameMs, 1000.0 / 60.0);
    if (active) {
      if (mean > budget * .65 || recent > budget * .8) active = false;
    } else if (mean < budget * .35 && recent < budget * .5) active = true;
    return active;
  }
};
