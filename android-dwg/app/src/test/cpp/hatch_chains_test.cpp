#include "geometry/hatch_chains.h"
#include "geometry/hatch_pattern.h"
#include <algorithm>
#include <cassert>
#include <vector>

static bool sameDirection(const Edge2& a, const Edge2& b) {
    return a.x == b.x && a.y == b.y && a.u == b.u && a.v == b.v;
}

// Even-odd filling permits either orientation and any component order.
static void expectEdges(const std::vector<Edge2>& actual, const std::vector<Edge2>& expected) {
    assert(actual.size() == expected.size());
    for (const Edge2& edge : expected) {
        const Edge2 reversed{edge.u, edge.v, edge.x, edge.y};
        const auto matches = [&](const Edge2& candidate) {
            return sameDirection(candidate, edge) || sameDirection(candidate, reversed);
        };
        assert(std::count_if(actual.begin(), actual.end(), matches) == 1);
    }
}

static void closeDisjointChains() {
    // Two interleaved U shapes with reversed sides and an unrelated line.
    const Edge2 prior{-4, 1, -3, 1};
    std::vector<Edge2> edges{
        prior, {2, 0, 0, 0}, {10, 3, 10, 0}, {2, 3, 2, 0},
        {6, 1, 7, 1}, {12, 0, 10, 0}, {0, 3, 0, 0}, {12, 3, 12, 0}
    };
    assert(closeHatchChains(edges, {1, 2, 3, 4, 5, 6, 7}));
    expectEdges(edges, {
        prior,
        {0, 3, 0, 0}, {0, 0, 2, 0}, {2, 0, 2, 3}, {2, 3, 0, 3},
        {10, 3, 10, 0}, {10, 0, 12, 0}, {12, 0, 12, 3}, {12, 3, 10, 3}
    });
    assert(sameDirection(edges.front(), prior));
}

int main() {
    closeDisjointChains();

    std::vector<Edge2> isolated{{0, 0, 1, 1}, {3, 3, 4, 4}};
    std::vector<Edge2> open{{0, 0, 0, 3}, {4, 0, 4, 3}};
    auto patterned = open;
    size_t count = 0;
    assert(closeHatchChains(patterned, {0, 1}, &count, true));
    assert(count == 2);
    expectEdges(patterned, open);
    struct XY { double x, y; };
    struct Pattern { double angle; XY pt0, offset; unsigned num_dashes; double* dashes; };
    double dots[]{0., -2.};
    size_t hits = 0;
    cadHatchPattern(patterned, Pattern{0, {1, 0}, {0, 1}, 2, dots},
        [&](double x, double y, double u, double v) {
            assert(x == u && y == v);
            assert(x == 1 + 2 * (hits % 2) && y == hits / 2);
            ++hits;
        }, [](const char*) { assert(false); });
    assert(hits == 6);
    assert(closeHatchChains(isolated, {0, 1}));
    assert(isolated.empty());

    std::vector<Edge2> branch{{0, 0, 1, 0}, {1, 0, 2, 0}, {1, 0, 1, 1}};
    assert(!closeHatchChains(branch, {0, 1, 2}));

    // A short step can be smaller than the join tolerance of the sheet.
    // Both of its endpoints already have exact mates, even out of order.
    std::vector<Edge2> step{{100,0,100,.05},{0,0,100,0},{100,.05,0,10}};
    auto expected = step;
    expected.push_back({0,10,0,0});
    assert(closeHatchChains(step, {0,1,2}));
    expectEdges(step, expected);

    // An unpaired end near a corner must not steal either exact match.
    std::vector<Edge2> nearCorner{{0,0,20,0},{20,0,20,400},{20,400,0,400},
                                  {0,400,0,.00001},{0,.00001,20,.00001}};
    auto closed = nearCorner;
    closed.push_back({20,.00001,0,0});
    assert(closeHatchChains(nearCorner, {0,1,2,3,4}));
    expectEdges(nearCorner, closed);

    std::vector<Edge2> uncertain{{0,0,1,0},{1.0001,0,2,0},{1.0002,0,1,1}};
    const auto original = uncertain;
    assert(!closeHatchChains(uncertain, {0,1,2}));
    expectEdges(uncertain, original);

    std::vector<Edge2> arc{{-5, 0, -3, 4}, {-3, 4, 3, 4}, {3, 4, 5, 0}};
    auto closedArc = arc;
    closedArc.push_back({5, 0, -5, 0});
    assert(closeHatchChains(arc, {0}));
    expectEdges(arc, closedArc);
}
