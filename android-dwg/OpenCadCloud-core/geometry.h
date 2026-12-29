#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <vector>

namespace opencadcloud::core {
inline constexpr double angularStep = 0x1.921fb54442d18p+1 / 90.0;

struct Point {
    double x, y;
};

// Column-major. The third column represents translation on the web and
// the transformed Z axis in the Android affine adapter.
using Matrix3 = std::array<double, 9>;

inline Matrix3 multiply(const Matrix3& left, const Matrix3& right) {
    Matrix3 result;
    for (unsigned column = 0; column < 9; column += 3) {
        for (unsigned row = 0; row < 3; ++row) {
            result[column + row] = left[row] * right[column] +
                                   left[row + 3] * right[column + 1] +
                                   left[row + 6] * right[column + 2];
        }
    }
    return result;
}

// Use signed area without normalization. Each consumer applies its own
// tolerance in drawing units, including after reflection or scaling.
template<class Vertex>
inline double signedArea2(const Vertex& a, const Vertex& b, const Vertex& c) {
    return (b.x - a.x) * (c.y - a.y) - (b.y - a.y) * (c.x - a.x);
}

template<class Vertex>
inline Vertex edgeIntersection(Vertex a, Vertex b, double da, double db, bool clampToEdge = false) {
    const double ratio = da / (da - db);
    const double t = clampToEdge ? std::clamp(ratio, 0., 1.) : ratio;
    return {a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t};
}

// Four alternating, nonzero axis-aligned edges form a rectangle.
template<class Ring>
inline bool axisAlignedRectangle(const Ring& ring) {
    if (ring.size() != 4) return false;
    for (std::size_t i = 0; i < 4; ++i) {
        const auto a = ring[i], b = ring[(i + 1) % 4], c = ring[(i + 2) % 4];
        const bool vertical = a.x == b.x;
        const bool horizontal = a.y == b.y;
        if (vertical == horizontal || vertical == (b.x == c.x)) return false;
    }
    return true;
}

// The caller supplies either signed area or signed distance and its matching
// tolerance. Emit in winding order so callers can charge before each append.
template<class Ring, class Distance, class Emit>
inline void clipHalfPlane(const Ring& input, Distance distance, double tolerance,
                          bool clampToEdge, Emit emit) {
    if (input.empty()) return;
    auto previous = input.back();
    double before = distance(previous);
    for (auto current : input) {
        const double after = distance(current);
        const bool keep = after >= -tolerance;
        if ((before >= -tolerance) != keep)
            emit(edgeIntersection(previous, current, before, after, clampToEdge));
        if (keep) emit(current);
        previous = current;
        before = after;
    }
}

template<class Vertex, class VertexAt, class OnEdge>
inline bool ringContains(Vertex p, std::size_t count, VertexAt at, OnEdge onEdge,
                         double tolerance, bool rectangle = false) {
    bool inside = false;
    for (std::size_t i = 0, j = count - 1; i < count; j = i++) {
        const auto a = at(j), b = at(i);
        if (onEdge(j, signedArea2(a, b, p)) &&
            p.x >= std::min(a.x, b.x) - tolerance && p.x <= std::max(a.x, b.x) + tolerance &&
            p.y >= std::min(a.y, b.y) - tolerance && p.y <= std::max(a.y, b.y) + tolerance)
            return true;
        // Rectangle callers already tested the exact interior.
        if (!rectangle && (a.y > p.y) != (b.y > p.y) &&
            p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x)
            inside = !inside;
    }
    return inside;
}

// Keep both endpoints and up to four rectangle intersections on the stack.
// The caller controls the parallel-edge threshold and temporary vertex budget.
template<class Vertex, class VertexAt, class Parallel, class Charge, class Interval>
inline void splitSegment(Vertex start, double dx, double dy, std::size_t count,
                         VertexAt at, Parallel parallel, Charge charge,
                         double minSpan, Interval interval) {
    double local[6] = {0., 1.};
    std::size_t used = 2;
    std::vector<double> overflow;
    for (std::size_t i = 0; i < count; ++i) {
        const auto a = at(i), b = at((i + 1) % count);
        const double ex = b.x - a.x, ey = b.y - a.y;
        const double det = dx * ey - dy * ex;
        if (parallel(i, det)) continue;
        const double t = ((a.x - start.x) * ey - (a.y - start.y) * ex) / det;
        const double u = ((a.x - start.x) * dy - (a.y - start.y) * dx) / det;
        if (!(t > 0 && t < 1 && u >= 0 && u <= 1)) continue;
        charge();
        if (used < 6) {
            local[used] = t;
        } else {
            if (overflow.empty()) overflow.assign(local, local + used);
            overflow.push_back(t);
        }
        ++used;
    }
    auto* cuts = overflow.empty() ? local : overflow.data();
    std::sort(cuts, cuts + used);
    for (std::size_t i = 1; i < used; ++i) {
        const double a = cuts[i - 1], b = cuts[i];
        if (b - a > minSpan) interval(a, b);
    }
}

// A DWG bulge stores tan(sweep/4). The web renderer uses its own atan
// implementation to match the archived viewer's floating-point results.
template<class ArcTangent>
inline double bulgeSweep(double bulge, ArcTangent atanFn) {
    return 4 * atanFn(bulge);
}

inline constexpr double straightBulge = 1e-8;

// Rotate a small angle about a distant center by adding displacement to
// the original vertex. Avoid cancellation in both cos(delta)-1 and C+r*u.
inline Point shallowPoint(Point start, Point center, double delta) {
    const double half = std::sin(delta * 0.5);
    const double dc = -2 * half * half, ds = std::sin(delta);
    const double x = start.x - center.x, y = start.y - center.y;
    return {start.x + (dc*x - ds*y), start.y + (ds*x + dc*y)};
}

// Only for nonzero bulges. Used by Android's drawing and snap moments.
inline Point bulgeCenter(Point start, Point end, double bulge) {
    const double k = (1 - bulge * bulge) / (4 * bulge);
    return {(start.x + end.x) / 2 - (end.y - start.y) * k,
            (start.y + end.y) / 2 + (end.x - start.x) * k};
}

// Keep the original rounding order on each platform. At large world
// coordinates even a one-ULP shift can change a snap or clipping result.
class ArcSamples {
    double start_, sweep_, step_;
    unsigned count_;

public:
    // Callers validate drawing-specific ranges before constructing a sampler.
    ArcSamples(double start, double sweep, unsigned minimum, unsigned maximum = 512)
        : start_(start), sweep_(sweep) {
        minimum = std::max(1u, minimum);
        maximum = std::max(minimum, maximum);
        const double steps = std::abs(sweep) / angularStep;
        count_ = std::isfinite(steps)
            ? static_cast<unsigned>(std::clamp(steps, double(minimum), double(maximum)))
            : minimum;
        step_ = sweep / count_;
    }
    unsigned segments() const { return count_; }
    double angle(unsigned i) const { return start_ + sweep_ * i / count_; }
    double steppedAngle(unsigned i) const { return start_ + i * step_; }
};
} // namespace opencadcloud::core
