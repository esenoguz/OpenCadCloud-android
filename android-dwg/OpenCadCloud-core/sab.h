#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <vector>

namespace opencadcloud::core::sab {
using Point = std::array<double, 3>;

inline bool ellipseMinor(Point normal, const Point& major, double ratio, Point& minor) {
    const double length = std::hypot(normal[0], normal[1], normal[2]);
    const double radius = std::hypot(major[0], major[1], major[2]);
    if (!std::isfinite(length) || !std::isfinite(radius) || !std::isfinite(ratio) ||
        length < 1e-12 || radius < 1e-12 || ratio <= 0) return false;
    for (double& coordinate : normal) coordinate /= length;
    double projection = 0;
    for (int i = 0; i < 3; ++i) projection += major[i] * normal[i];
    if (std::abs(projection) > radius * 1e-8) return false;
    for (int i = 0; i < 3; ++i) {
        const int j = (i + 1) % 3;
        const int k = (i + 2) % 3;
        minor[i] = ratio * (normal[j] * major[k] - normal[k] * major[j]);
        if (!std::isfinite(minor[i])) return false;
    }
    return true;
}

inline std::size_t ellipseSegments(double start, double end) {
    constexpr double pi = 3.14159265358979323846;
    const double radians = std::abs(end - start);
    if (!(radians <= 2 * pi + 1e-8)) return 0;
    return std::max<std::size_t>(16, std::size_t(std::ceil(radians / (pi / 90))));
}

inline Point evaluate(Point origin, const Point& direction, const Point* minor, double parameter) {
    const double along = minor ? std::cos(parameter) : parameter;
    for (int i = 0; i < 3; ++i) origin[i] += along * direction[i];
    if (minor) {
        const double across = std::sin(parameter);
        for (int i = 0; i < 3; ++i) origin[i] += across * (*minor)[i];
    }
    return origin;
}

// The leading BS3 in an ASM intersection record describes its 3D boundary.
// Later control nets in the same subtype belong to parameter-space curves.
struct Spline {
    int degree = 0;
    std::vector<double> weights;
    std::vector<double> knots;
    std::vector<Point> poles;
    bool periodic = false;

    template<class Integer, class Scalar>
    bool read(int orderDegree, bool rational, int closure, int count, Integer integer, Scalar scalar) {
        if (orderDegree != 2 && orderDegree != 3) return false;
        degree = orderDegree;
        if ((closure != 0 && closure != 2) || count < 2 || count > 4096) return false;
        periodic = closure == 2;
        for (int i = 0; i < count; ++i) {
            const double knot = scalar();
            const int copies = integer();
            if (!std::isfinite(knot) || (!knots.empty() && knot <= knots.back())) return false;
            const bool endpoint = i == 0 || i == count - 1;
            if (copies < 1 || copies > degree || (endpoint && copies != degree)) return false;
            // ASM omits one copy of each clamped end knot.
            knots.insert(knots.end(), copies + int(endpoint), knot);
        }
        poles.resize(knots.size() - degree - 1);
        for (auto& point : poles) {
            for (double& coordinate : point) coordinate = scalar();
            const double w = rational ? scalar() : 1;
            if (!(w > 0) || !std::isfinite(w)) return false;
            weights.push_back(w);
        }
        if (periodic) {
            for (int i = 0; i < 3; ++i)
                if (std::abs(poles.front()[i] - poles.back()[i]) > 1e-8) return false;
        }
        return std::isfinite(knots.back() - knots.front());
    }

    Point evaluate(double t) const {
        // Homogeneous de Boor interpolation preserves rational conic arcs.
        const auto upper = std::upper_bound(knots.begin(), knots.end(), t);
        const auto span = std::min(poles.size() - 1, std::size_t(upper - knots.begin() - 1));
        std::array<double, 4> work[4];
        for (int j = 0; j <= degree; ++j) {
            const auto k = span - degree + j;
            const double w = weights[k];
            work[j] = {poles[k][0] * w, poles[k][1] * w, poles[k][2] * w, w};
        }
        for (int level = 1; level <= degree; ++level) {
            for (int j = degree; j >= level; --j) {
                const auto k = span - degree + j;
                const double fraction = (t - knots[k]) / (knots[k + degree + 1 - level] - knots[k]);
                for (int axis = 0; axis < 4; ++axis)
                    work[j][axis] = (1 - fraction) * work[j - 1][axis] + fraction * work[j][axis];
            }
        }
        const auto& p = work[degree];
        return {p[0] / p[3], p[1] / p[3], p[2] / p[3]};
    }
    bool sample(double start, double end, std::vector<Point>& points, std::size_t budget) const {
        if (poles.empty() || budget < 2) return false;
        double lo = std::min(start, end), hi = std::max(start, end);
        const double period = knots.back() - knots.front();
        if (periodic) {
            if (hi - lo > period * (1 + 1e-10)) return false;
            const double offset = std::floor((lo - knots.front()) / period) * period;
            lo -= offset;
            hi -= offset;
        }
        if (!(lo >= knots.front() && lo <= knots.back() && hi >= lo)) return false;
        if (!periodic && hi > knots.back()) return false;
        points.push_back(evaluate(lo));
        // Split at every distinct knot so short, high-curvature spans survive.
        for (int pass = 0; pass <= int(periodic); ++pass) {
            const double shift = pass * period;
            for (std::size_t i = 1; i < knots.size(); ++i) {
                const double left = std::max(knots[i-1], lo - shift);
                const double right = std::min(knots[i], hi - shift);
                if (right <= left) continue;
                constexpr int steps = 16;
                if (points.size() + steps > budget) return false;
                for (int j = 1; j <= steps; ++j)
                    points.push_back(evaluate(j == steps ? right : left + (right - left) * j / steps));
            }
            if (hi <= knots.back()) break;
        }
        for (const auto& p : points)
            for (double v : p) if (!std::isfinite(v)) return false;
        if (start > end) std::reverse(points.begin(), points.end());
        return points.size() > 1;
    }
};

struct Helix {
    double lower = 0, upper = 0;
    Point center{}, cosine{}, sine{}, pitch{};

    bool sample(double start, double end, std::vector<Point>& points, std::size_t budget) const {
        constexpr double turn = 6.28318530717958647692;
        if (std::min(start, end) < lower || std::max(start, end) > upper) return false;
        const double steps = std::ceil(std::abs(end - start) * 180 / turn);
        if (!(steps >= 1 && steps < budget)) return false;
        const auto count = std::size_t(steps);
        points.resize(count + 1);
        for (std::size_t i = 0; i <= count; ++i) {
            const double angle = i == count ? end : start + (end - start) * i / count;
            auto p = evaluate(center, cosine, &sine, angle);
            for (int k = 0; k < 3; ++k) {
                p[k] += pitch[k] * (angle / turn);
                if (!std::isfinite(p[k])) return false;
            }
            points[i] = p;
        }
        return true;
    }
};
}
