#pragma once
#include <algorithm>
#include <cmath>
#include <limits>

namespace point_marker {
inline bool supported(unsigned mode) {
    return (mode & 31) <= 4 && (mode & ~127u) == 0;
}

// Positive diameters are in drawing units. Zero defaults to 5 percent of
// viewport height. A negative value specifies that percentage explicitly.
inline bool screenSized(double size) { return !(std::isfinite(size) && size > 0); }

inline double screenRadius(double size) {
    // A viewport is two clip-space units high. The radius therefore equals
    // the requested diameter fraction, independent of the zoom factor.
    const double ratio = -size / 100;
    return ratio > 0 && ratio <= std::numeric_limits<float>::max() ? ratio : .05;
}

// PDMODE combines a base shape (0..4) with optional circle and square bits.
// An unsupported shape must not silently disappear like an intentional mode 1.
// Preserve recognizable frames and let the caller report any approximation.
template <class Line>
bool draw(unsigned mode, double r, Line line) {
    const unsigned shape = supported(mode) ? mode & 31 : 0;
    if (shape == 0) line(-r * .04, 0., r * .04, 0.);
    if (shape == 2) {
        line(-r, 0., r, 0.);
        line(0., -r, 0., r);
    }
    if (shape == 3) {
        line(-r, -r, r, r);
        line(-r, r, r, -r);
    }
    if (shape == 4) line(0., 0., 0., r);
    if (mode & 32) {
        double x = r, y = 0;
        for (int i = 1; i <= 24; ++i) {
            const double angle = i * 3.141592653589793 / 12;
            const double nextX = i == 24 ? r : r * std::cos(angle);
            const double nextY = i == 24 ? 0 : r * std::sin(angle);
            line(x, y, nextX, nextY);
            x = nextX;
            y = nextY;
        }
    }
    if (mode & 64) {
        line(-r, -r, r, -r);
        line(r, -r, r, r);
        line(r, r, -r, r);
        line(-r, r, -r, -r);
    }
    return supported(mode);
}
}
