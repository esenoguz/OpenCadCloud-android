#include "geometry/polygon_fill.h"
#include <array>
#include <cassert>

using Faces = std::vector<std::array<double,6>>;

static void rectangle(std::vector<Edge2>& edges,double x,double y,double size) {
    edges.push_back({x,y,x+size,y});
    edges.push_back({x+size,y,x+size,y+size});
    edges.push_back({x+size,y+size,x,y+size});
    edges.push_back({x,y+size,x,y});
}

int main() {
    // The counter belongs to the first glyph even with an intervening glyph.
    std::vector<Edge2> outline;
    rectangle(outline,0,0,10);
    rectangle(outline,20,0,3);
    rectangle(outline,2,2,6);
    rectangle(outline,40,0,1);
    Faces actual,expected;
    auto collect=[](Faces& faces){
        return [&faces](double a,double b,double c,double d,double e,double f){
            faces.push_back({a,b,c,d,e,f});
        };
    };
    fillText(outline,collect(actual));
    // A shared scratch buffer must preserve the original group order.
    std::vector<Edge2> ring;
    rectangle(ring,0,0,10);
    rectangle(ring,2,2,6);
    fillPolygon(ring,collect(expected));
    fillPolygon({outline.begin()+4,outline.begin()+8},collect(expected));
    fillPolygon({outline.begin()+12,outline.end()},collect(expected));
    assert(!actual.empty() && actual==expected);
}
