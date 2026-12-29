#include "../../../../OpenCadCloud-Viewer/geometry/snap_curve.h"
#include "../../../../OpenCadCloud-Viewer/geometry/cad_masks.h"
#include <cassert>

static CadClip rectangle(double left, double bottom, double right, double top, bool inverted = false) {
    CadClip clip;
    clip.inverted = inverted;
    clip.polygon = {{left, bottom}, {right, bottom}, {right, top}, {left, top}};
    clip.prepare();
    return clip;
}

static std::vector<SnapCurve> clipCurve(const SnapCurve &curve, const std::vector<CadClip> &clips) {
    std::vector<SnapCurve> parts;
    auto clip = [&](size_t i) -> const CadClip & { return clips[i]; };
    bool ok = visibleCurveParts(curve, clips.size(), clip, [&](auto part) { parts.push_back(part); });
    assert(ok);
    return parts;
}

static bool closeEnough(double a, double b) { return std::abs(a - b) < 1e-10; }

int main() {
    const SnapCurve circle{{0, 0, 1}, {2, 0, 0}, {0, 2, 0}, 0, 2 * M_PI};
    const auto east = rectangle(0, -3, 3, 3);
    const auto north = rectangle(-3, 0, 3, 3);
    const auto eraseEast = rectangle(0, -3, 3, 3, true);

    // One visible quadrant under two nested insert clips.
    auto parts = clipCurve(circle, {east, north});
    assert(parts.size() == 1 && closeEnough(parts[0].start, 0));
    assert(closeEnough(parts[0].sweep, M_PI / 2));
    assert(clipCurve(circle, {east, eraseEast}).empty());

    // The same clip crosses the 0/2pi seam twice on a full circle.
    parts = clipCurve(circle, {east});
    assert(parts.size() == 2 && closeEnough(parts[0].sweep, M_PI / 2));
    assert(closeEnough(parts[1].start, 1.5 * M_PI) && closeEnough(parts[1].sweep, M_PI / 2));

    auto clockwise = circle;
    clockwise.sweep = -M_PI;
    parts = clipCurve(clockwise, {eraseEast});
    assert(parts.size() == 1 && closeEnough(parts[0].start, -M_PI / 2));
    assert(closeEnough(parts[0].sweep, -M_PI / 2));

    // Tangent boundaries must not replace an entire circle with a single snap.
    parts = clipCurve(circle, {rectangle(-2, -2, 2, 2)});
    assert(parts.size() == 1 && closeEnough(parts[0].sweep, 2 * M_PI));

    // Captured local geometry followed by a mirrored, tilted placement must
    // retain world Z in the center and both axes when XY is normalized.
    Mat local = basis({1, 0, 1}, {0, 2, 2}, {0, 0, 1}, {10, 5, 2});
    Mat placement = basis({-3, 0, 1}, {0, 2, 0}, {0, 0, 1}, {40, 7, 2});
    const auto replay = circle.transformed(local).transformed(placement);
    const auto direct = circle.transformed(mul(placement, local));
    assert(replay.valid() && direct.valid());
    assert(closeEnough(replay.at(0.37).x, direct.at(0.37).x));
    assert(closeEnough(replay.at(0.37).y, direct.at(0.37).y));
    const auto record = replay.normalizedXY(8, 15, 2);
    assert(record.center.x == 1 && record.center.y == 1 && record.center.z == 15);
    assert(record.cosine.x == -3 && record.cosine.y == 0 && record.cosine.z == 4);
    assert(record.sine.x == 0 && record.sine.y == 4 && record.sine.z == 4);
    assert(sizeof(record) == 88);

    // A tilted insert projects the ellipse elevation and both Z axes into
    // XY. Its new bounds intersect this wipeout, unlike the unplaced ellipse.
    const SnapCurve ellipse{{3, 4, 10}, {2, 0, -2}, {0, 1, 1}, 0, 2 * M_PI};
    const Mat tilted = basis({1, 0, 0}, {0, 1, 0}, {0.5, -0.5, 1});
    assert(xyDependsOnZ(tilted) && !xyDependsOnZ(placement));
    const auto projected = ellipse.transformed(tilted);
    const auto wipeout = rectangle(8, -4, 14, 2, true);
    const auto visible = clipCurve(projected, {wipeout});
    const auto rx = std::hypot(projected.cosine.x, projected.sine.x);
    const auto ry = std::hypot(projected.cosine.y, projected.sine.y);
    assert(visible.size() == 1);
    for (int i = 0; i < 360; ++i) {
        const auto angle = i * M_PI / 180;
        const auto localPoint = ellipse.at(angle);
        const auto expected = transform(tilted, {localPoint.x, localPoint.y,
                                                 10 - 2 * std::cos(angle) + std::sin(angle)});
        const auto point = projected.at(angle);
        assert(closeEnough(point.x, expected.x) && closeEnough(point.y, expected.y));
        assert(std::abs(point.x - projected.center.x) <= rx + 1e-10);
        assert(std::abs(point.y - projected.center.y) <= ry + 1e-10);
        const bool inArc = angle >= visible[0].start && angle <= visible[0].start + visible[0].sweep;
        assert(inArc == wipeout.contains(point));
    }

    // Wipeouts affect only earlier entities. Metadata behind a later wipeout
    // is clipped to its visible interval, never the approximated polyline.
    std::vector<CadMask> masks{{eraseEast, 5}};
    CadMaskIndex index(masks);
    assert(index.candidates(-2, -2, 2, 2, 6).empty());
    const auto ids = index.candidates(-2, -2, 2, 2, 4);
    assert(ids.size() == 1);
    parts = clipCurve(circle, {masks[ids.front()].clip});
    assert(parts.size() == 1 && closeEnough(parts[0].start, M_PI / 2));
    assert(closeEnough(parts[0].sweep, M_PI));

    CadClip oversized;
    oversized.polygon.resize(8193);
    auto clip = [&](size_t) -> const CadClip & { return oversized; };
    bool emitted = false;
    assert(!visibleCurveParts(circle, 1, clip, [&](auto) { emitted = true; }));
    assert(!emitted);
}
