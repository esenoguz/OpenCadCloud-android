#include "geometry/cad_clip.h"
#include "geometry/cad_transform.h"
#include "images/cad_bitmap.h"
#include "../../../../OpenCadCloud-core/sab.h"
#include <cassert>

namespace geo = opencadcloud::core;

static void checkNestedPlacement() {
    const Mat parent = basis({0,2,1}, {-3,0,0}, {1,0,3}, {100,200,-8});
    const Mat child = basis({-2,1,0}, {0,3,1}, {1,2,4}, {-5,3,9});
    const CadVector point{5,-8,2};
    const auto expected = transform(parent, transform(child, point));
    const auto placed = transform(mul(parent,child),point);
    assert(placed.x == expected.x && placed.y == expected.y && placed.z == expected.z);
}

static void checkClip() {
    const geo::Point a{1,0}, b{1,4}, p{-2,3}, q{2,3};
    const double dp = geo::signedArea2(a,b,p), dq = geo::signedArea2(a,b,q);
    assert(dp > 0 && dq < 0);
    const auto hit = geo::edgeIntersection(p,q,dp,dq);
    assert(hit.x == 1 && hit.y == 3);
    assert(geo::edgeIntersection(p,q,1.,2.,true).x == p.x);
}

static void checkClipIntervals() {
    CadClip mask;
    mask.polygon = {{1,0},{6,0},{6,4},{5,4},{5,1},{4,1},
                    {4,4},{3,4},{3,1},{2,1},{2,4},{1,4}};
    mask.prepare();
    assert(!mask.rectangle && !mask.convex);
    assert(mask.contains({1 - 5e-10, 2}));
    assert(!mask.contains({1 - 2e-9, 2}));

    // Two endpoints, six cuts (beyond the stack buffer), three output pairs.
    ClipWorkBudget budget{14};
    const auto pieces = mask.line({8,2,0,2}, &budget);
    assert(budget.remaining == 0 && pieces.size() == 3);
    assert(pieces[0].x == 6 && pieces[0].u == 5);
    assert(pieces[1].x == 4 && pieces[1].u == 3);
    assert(pieces[2].x == 2 && pieces[2].u == 1);
    budget.remaining = 7;
    bool rejected = false;
    try {
        mask.line({8,2,0,2}, &budget);
    } catch (const std::runtime_error&) {
        rejected = true;
    }
    assert(rejected && budget.remaining == 0);

    budget.remaining = 4;
    const auto half = clipHalf({{-1,0},{1,0},{1,1},{-1,1}}, {0,0}, {0,1}, true, &budget);
    assert(half.size() == 4 && budget.remaining == 0);
    assert(half[0].x == -1 && half[1].x == 0 && half[2].x == 0 && half[3].x == -1);
}

static void checkCurves() {
    namespace sab = geo::sab;
    sab::Point minor{};
    assert(sab::ellipseMinor({0,0,2},{4,0,0},0.5,minor));
    assert((minor == sab::Point{0,2,0}));
    assert(!sab::ellipseMinor({0,0,0},{4,0,0},0.5,minor));
    const double turn = 2 * M_PI;
    sab::Helix helix{0,turn,{10,20,30},{2,0,0},{0,2,0},{0,0,4}};
    std::vector<sab::Point> points;
    assert(!helix.sample(0,turn,points,180));
    assert(helix.sample(turn,0,points,181));
    assert(points.size() == 181 && points.front()[2] == 34 && points.back()[2] == 30);
    assert(points[90][0] == 8 && points[90][2] == 32);
    sab::Spline spline;
    const double data[] = {0,2,1,2, 0,0,0,1, 1,2,0,2, 2,0,0,1};
    unsigned cursor = 0;
    assert(spline.read(2,true,0,2,[&]{return int(data[cursor++]);},[&]{return data[cursor++];}));
    const auto mid = spline.evaluate(0.5);
    assert(mid[0] == 1 && std::abs(mid[1]-4./3.) < 1e-12);
}

static void checkBitmap() {
    cad_ole::Bytes bytes(70);
    bytes[0]='B'; bytes[1]='M'; bytes[14]=40;
    bytes[18]=1; bytes[22]=1; bytes[26]=1;
    bytes[10]=54; bytes[28]=16; bytes[55]=0xfc;
    const auto rgb555=cad_ole::bitmap(cad_ole::view(bytes));
    assert((rgb555.rgba==cad_ole::Bytes{255,0,0,255}));
    bytes[10]=66; bytes[28]=32; bytes[30]=3; bytes[55]=0;
    bytes[56]=bytes[59]=bytes[62]=255;
    bytes[66]=13; bytes[67]=14; bytes[68]=15;
    const auto bgrx=cad_ole::bitmap(cad_ole::view(bytes));
    assert((bgrx.rgba==cad_ole::Bytes{15,14,13,255}));
    bytes[56]=0;
    bool rejected=false;
    try { cad_ole::bitmap(cad_ole::view(bytes)); }
    catch (const std::runtime_error&) { rejected=true; }
    assert(rejected);
}

int main() {
    checkNestedPlacement();
    checkClip();
    checkClipIntervals();
    checkCurves();
    checkBitmap();
}
