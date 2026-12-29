#pragma once
#include "geometry/polygon_fill.h"

// NOT_CLOSED paths can contain independent chains in arbitrary order.
// Match the sampled endpoints once, so spline and arc evaluation stays shared.
inline bool closeHatchChains(std::vector<Edge2>& edges, const std::vector<size_t>& starts,
                             size_t* isolated = nullptr, bool keepOpenPattern = false) {
  if (starts.empty() || starts.size() > 256) return false;
  struct End { double x, y; };
  std::vector<End> ends;
  auto limit = [&](size_t i) { return i + 1 < starts.size() ? starts[i + 1] : edges.size(); };
  for (size_t i = 0; i < starts.size(); ++i) {
    if (starts[i] >= limit(i) || limit(i) > edges.size()) return false;
    const auto& a = edges[starts[i]];
    const auto& b = edges[limit(i) - 1];
    ends.push_back({a.x, a.y});
    ends.push_back({b.u, b.v});
  }
  auto lo = ends.front(), hi = lo;
  for (auto p : ends) {
    if (!std::isfinite(p.x) || !std::isfinite(p.y)) return false;
    lo.x = std::min(lo.x, p.x);
    lo.y = std::min(lo.y, p.y);
    hi.x = std::max(hi.x, p.x);
    hi.y = std::max(hi.y, p.y);
  }
  // After exact matches, lock roundoff-sized gaps before using the
  // relative tolerance. A short return edge can otherwise look like a
  // branch at both ends. Never snap the stored coordinates.
  const double slack = std::hypot(hi.x - lo.x, hi.y - lo.y) * 1e-3;
  const size_t none = ends.size();
  std::vector<size_t> mate(none, none);
  for (size_t i = 0; i < none; ++i) {
    for (size_t j = 0; j < i / 2 * 2; ++j) {
      if (ends[i].x != ends[j].x || ends[i].y != ends[j].y) continue;
      if (mate[i] != none || mate[j] != none) return false;
      mate[i] = j;
      mate[j] = i;
    }
  }
  // Snapshot eligible endpoints. Removing them while searching would
  // silently accept the first candidate in a three-way near match.
  for (double tolerance : {std::min(1e-8, slack), slack}) {
    std::vector<size_t> loose;
    for (size_t i = 0; i < none; ++i)
      if (mate[i] == none) loose.push_back(i);
    for (size_t i : loose) {
      for (size_t j : loose) {
        if (j / 2 >= i / 2) break;
        if (std::hypot(ends[i].x - ends[j].x, ends[i].y - ends[j].y) > tolerance) continue;
        if (mate[i] != none || mate[j] != none) return false;
        mate[i] = j;
        mate[j] = i;
      }
    }
    if (tolerance == slack) break;
  }
  if (keepOpenPattern && starts.size() > 1 && edges.size() == starts.size()) {
    size_t disconnected = 0;
    for (size_t i = 0; i < none; i += 2)
      if (mate[i] == none && mate[i + 1] == none) ++disconnected;
    // Closing a partial chain here could cut across a detached side of
    // the same outline. Let the pattern scan use all original crossings.
    if (disconnected) {
      if (isolated) *isolated = disconnected;
      return true;
    }
  }
  std::vector<Edge2> closed;
  closed.reserve(edges.size() - starts.front() + starts.size());
  std::vector<bool> used(starts.size());
  auto join = [&](End a, End b) {
    if (a.x != b.x || a.y != b.y) closed.push_back({a.x, a.y, b.x, b.y});
  };
  // Walk loose ends first. The remaining components are cycles.
  for (int pass = 0; pass < 2; ++pass) {
    for (size_t start = 0; start < none; ++start) {
      if (used[start / 2] || (!pass && mate[start] != none)) continue;
      size_t entry = start;
      do {
        const size_t i = entry / 2;
        used[i] = true;
        const size_t exit = entry ^ 1;
        if (entry == start && mate[exit] == none && limit(i) == starts[i] + 1) {
          if (isolated) ++*isolated;
          break;
        }
        // Even-odd filling does not depend on edge direction.
        closed.insert(closed.end(), edges.begin() + starts[i], edges.begin() + limit(i));
        entry = mate[exit];
        join(ends[exit], ends[entry == none ? start : entry]);
      } while (entry != none && !used[entry / 2]);
    }
  }
  edges.resize(starts.front());
  edges.insert(edges.end(), closed.begin(), closed.end());
  return true;
}
