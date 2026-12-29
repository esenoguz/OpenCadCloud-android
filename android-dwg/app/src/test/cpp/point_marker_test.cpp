#include "../../../../OpenCadCloud-Viewer/geometry/point_marker.h"
#include <cassert>

int main() {
    assert(!point_marker::screenSized(4));
    assert(point_marker::screenSized(-2));
    assert(point_marker::screenSized(0));
    assert(point_marker::screenRadius(-2) == .02);
    assert(point_marker::screenRadius(0) == .05);
    assert(point_marker::screenRadius(NAN) == .05);
    assert(point_marker::screenRadius(-INFINITY) == .05);
    // The two crossed strokes occupy the same number of pixels along both
    // axes, including on a rotated device. Only the center follows the zoom.
    for (double aspect : {.5, 1., 2.}) {
        const double height = 800, width = height * aspect;
        for (double zoom : {.5, 1., 16.}) {
            const double cx = .25 * zoom, cy = -.3 * zoom;
            point_marker::draw(2, point_marker::screenRadius(-10), [&](double x, double y, double u, double v) {
                const double ax = cx + x / aspect, ay = cy + y;
                const double bx = cx + u / aspect, by = cy + v;
                assert(std::abs((ax + bx) / 2 - cx) < 1e-10);
                assert(std::abs((ay + by) / 2 - cy) < 1e-10);
                const double pixels = std::hypot((bx - ax) * width / 2, (by - ay) * height / 2);
                assert(std::abs(pixels - 80) < 1e-10);
            });
        }
    }
    auto strokes = [](unsigned mode, bool expectedSupport) {
        int count = 0;
        const bool supported = point_marker::draw(mode, 1, [&](double x, double y, double u, double v) {
            assert(std::hypot(u - x, v - y) > 0);
            ++count;
        });
        assert(supported == expectedSupport);
        return count;
    };
    const int base[] = {1, 0, 2, 2, 1};
    for (unsigned mode = 0; mode <= 4; ++mode) {
        assert(strokes(mode, true) == base[mode]);
        assert(strokes(32 | mode, true) == base[mode] + 24);
        assert(strokes(64 | mode, true) == base[mode] + 4);
        assert(strokes(96 | mode, true) == base[mode] + 28);
    }
    assert(strokes(5, false) == 1);
    assert(strokes(32 | 31, false) == 25);
    assert(strokes(64 | 6, false) == 5);
    assert(strokes(128 | 1, false) == 1);
}
