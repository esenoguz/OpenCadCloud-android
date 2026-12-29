#pragma once

#include "../../OpenCadCloud-core/geometry.h"
#include <cstdint>
#include <type_traits>

namespace polyline_width {
using opencadcloud::core::Point;

// DWG indices 0..23 are real lineweights. Reserve 24 for snap-only centreline
// vertices. The low ink bits still carry the ordinary colour and snap flags.
inline constexpr uint32_t snapOnly = 24;
inline constexpr uint32_t centrelineInk(uint32_t ink) {
  return (ink & 0x07ffffffu) | (snapOnly << 27);
}

struct Width {
  double start, end;
  bool valid() const {
    return std::isfinite(start) && std::isfinite(end) && start >= 0 && end >= 0;
  }
};

// Widths belong to the outgoing edge, including the last edge of a closed path.
// They are full widths in object coordinates, independent of display lineweight.
template <class Polyline> Width widthAt(const Polyline &path, std::size_t index) {
  if (path.widths && index < path.num_widths) {
    const auto &width = path.widths[index];
    return {width.start, width.end};
  }
  const double width = (path.flag & 4) ? path.const_width : 0;
  return {width, width};
}

// Stream one trapezoid per centreline span. Keep just the two cross sections
// needed for bevel joins, even for a polyline with millions of vertices.
class Strip {
  struct Section {
    Point centre, normal, left, right;
  };
  Section first{}, previous{};
  bool connected = false;
  bool started = false;

  // A two-point sink receives the outline, a three-point sink the filled strip.
  template <class Emit>
  static constexpr bool outline = std::is_invocable_v<Emit&, Point, Point>;

  static Section section(Point p, Point normal, double halfWidth) {
    const Point offset{normal.x * halfWidth, normal.y * halfWidth};
    return {p, normal, {p.x + offset.x, p.y + offset.y}, {p.x - offset.x, p.y - offset.y}};
  }

  template <class Emit> static void join(const Section &a, const Section &b, Emit &emit) {
    if (a.centre.x != b.centre.x || a.centre.y != b.centre.y)
      return;
    if constexpr (outline<Emit>) {
      emit(a.left, b.left);
      emit(a.right, b.right);
    } else {
      // Only the outside of a bend has a gap. The inside already overlaps.
      const double turn = a.normal.x * b.normal.y - a.normal.y * b.normal.x;
      if (turn > 0)
        emit(a.centre, a.right, b.right);
      else if (turn < 0)
        emit(a.centre, b.left, a.left);
    }
  }

  template <class Emit> void begin(const Section &a, Emit &emit) {
    if (!started) {
      first = a;
      started = true;
    }
    if (connected)
      join(previous, a, emit);
    else if constexpr (outline<Emit>) {
      if (a.centre.x != first.centre.x || a.centre.y != first.centre.y)
        emit(a.left, a.right);
    }
    connected = true;
    previous = a;
  }

  template <class Emit> void extend(const Section &next, Emit &emit) {
    if constexpr (outline<Emit>) {
      emit(previous.left, next.left);
      emit(previous.right, next.right);
    } else {
      emit(previous.left, previous.right, next.right);
      emit(previous.left, next.right, next.left);
    }
    previous = next;
  }

public:
  template <class Emit> void edge(Point a, Point b, double bulge, Width width, Emit emit) {
    namespace geo = opencadcloud::core;
    const double length = std::hypot(b.x - a.x, b.y - a.y);
    if (length < 1e-12)
      return;
    if (!width.valid() || (width.start == 0 && width.end == 0) ||
        !std::isfinite(length) || !std::isfinite(bulge)) {
      if constexpr (outline<Emit>) {
        if (connected) emit(previous.left, previous.right);
      }
      connected = false;
      return;
    }
    const double sweep = geo::bulgeSweep(bulge, [](double x) { return std::atan(x); });
    if (std::abs(bulge) <= geo::straightBulge) {
      const Point normal{(a.y - b.y) / length, (b.x - a.x) / length};
      begin(section(a, normal, width.start / 2), emit);
      extend(section(b, normal, width.end / 2), emit);
      return;
    }

    // Match Scene::edge and Scene::arc. Interpolate by swept angle (arc length),
    // using the exact input vertices at both joins to avoid rounding cracks.
    const auto centre = geo::bulgeCenter(a, b, bulge);
    const double radius = std::hypot(a.x - centre.x, a.y - centre.y);
    if (!std::isfinite(radius) || radius == 0) {
      connected = false;
      return;
    }
    const double start = std::atan2(a.y - centre.y, a.x - centre.x);
    const geo::ArcSamples samples(start, sweep, 16);
    const unsigned count = samples.segments();
    const double sign = sweep > 0 ? -1 : 1;
    for (unsigned i = 0; i <= count; ++i) {
      const double angle = samples.angle(i);
      const Point unit{std::cos(angle), std::sin(angle)};
      const Point sample = std::abs(sweep) < geo::angularStep
          ? geo::shallowPoint(a, centre, sweep * i / count)
          : Point{centre.x + radius * unit.x, centre.y + radius * unit.y};
      const Point at = i == 0 ? a : (i == count ? b : sample);
      const double t = double(i) / count;
      const double half = ((1 - t) * width.start + t * width.end) / 2;
      Section current = section(at, {sign * unit.x, sign * unit.y}, half);
      // At a tight bend a negative inner radius would fold the strip over itself.
      if (half >= radius) {
        if (sweep > 0)
          current.left = centre;
        else
          current.right = centre;
      }
      if (i == 0)
        begin(current, emit);
      else
        extend(current, emit);
    }
  }

  template <class Emit> void close(Emit emit) const {
    if (connected)
      join(previous, first, emit);
  }

  template <class Emit> void finishOutline(bool closed, Emit emit) const {
    if (!started) return;
    if (closed && connected && previous.centre.x == first.centre.x &&
        previous.centre.y == first.centre.y) {
      join(previous, first, emit);
    } else {
      emit(first.left, first.right);
      if (connected) emit(previous.left, previous.right);
    }
  }
};
} // namespace polyline_width
