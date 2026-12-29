#pragma clang fp contract(off)
#include "../../../../OpenCadCloud-core/geometry.h"
#include "geometry/snap_geometry.h"
#include <cassert>
#include <cstring>

namespace geo = opencadcloud::core;

static void checkSampling(double start, double sweep, unsigned minimum) {
    const geo::ArcSamples samples(start, sweep, minimum);
    const unsigned count = std::clamp(unsigned(std::abs(sweep) / (M_PI / 90)), minimum, 512u);
    assert(count == samples.segments());
    for (unsigned i = 0; i <= count; ++i) {
        const double android = start + sweep * i / count;
        const double web = start + i * (sweep / count);
        const double actualAndroid = samples.angle(i);
        const double actualWeb = samples.steppedAngle(i);
        assert(std::memcmp(&android, &actualAndroid, sizeof(double)) == 0);
        assert(std::memcmp(&web, &actualWeb, sizeof(double)) == 0);
    }
}

int main() {
    for (double sweep : {0., -0., M_PI / 90, std::nextafter(M_PI / 90, 0.),
                         -M_PI, 2*M_PI, -4.817, 32.}) {
        checkSampling(-0., sweep, 1);
        checkSampling(2.731, sweep, 16);
    }
    assert(geo::ArcSamples(0., 32., 1, 1024).segments() == 916);
    for (double sign : {-1., 1.}) {
        const auto center = geo::bulgeCenter({0.,0.}, {4.,0.}, sign * 0.5);
        assert(center.x == 2. && center.y == sign * 1.5);
        const double sweep = geo::bulgeSweep(sign, [](double b) { return std::atan(b); });
        assert(sweep == sign * M_PI);
        // A semicircle and its straight chord have a known centroid.
        const auto point = [](unsigned i) { return geo::Point{1e8 + 2*i, 1e8}; };
        double x, y;
        assert(cadPolylineCenter(2, point, [sign](unsigned i) { return i ? 0. : sign; }, x, y));
        assert(x == 1e8 + 1 && std::abs(y - (1e8 - sign * 4 / (3*M_PI))) < 2e-8);

        // A shallow segment approaches a parabolic cap. Its centroid lies
        // two fifths of the sagitta from the chord, for either orientation.
        const auto chord = [](unsigned i) { return geo::Point{2000000. * i, 0.}; };
        assert(cadPolylineCenter(2, chord, [sign](unsigned i) { return i ? 0. : sign * 1e-7; }, x, y));
        assert(std::abs(x - 1000000.) < 1e-8 && std::abs(y + sign * 0.04) < 1e-12);
    }
}
