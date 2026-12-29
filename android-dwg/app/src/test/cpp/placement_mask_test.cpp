#include "geometry/cad_masks.h"
#include <cassert>

static double area(const std::vector<ClipPolygon>& pieces){
    double sum=0;
    for(const auto& p:pieces){
        double a=0;
        for(size_t i=2;i<p.size();++i)a+=clipCross(p[0],p[i-1],p[i]);
        sum+=std::abs(a)*.5;
    }
    return sum;
}
static double length(const std::vector<Edge2>& edges){
    double sum=0;
    for(auto e:edges)sum+=std::hypot(e.u-e.x,e.v-e.y);
    return sum;
}
static CadClip box(double x,double end,bool inverted=true){
    CadClip c;
    c.inverted=inverted;
    c.polygon={{x,0},{x,2},{end,2},{end,0}};
    c.prepare();
    return c;
}
int main(){
    auto clip=box(1,4,false);
    assert(clip.rectangle&&clip.contains({2,1})&&clip.contains({4,2}));
    assert(clip.contains({4+5e-10,1})&&!clip.contains({4+2e-9,1}));
    using D = CadClip::Decision;
    const std::array<ClipPoint,3> inside{{{1,0},{2,1},{4,0}}};
    const std::array<ClipPoint,3> outside{{{6,1},{7,1},{6,2}}};
    assert(clip.classify(inside)==D::Keep && clip.classify(outside)==D::Discard);
    assert(clip.classifyLine({1,1,4,1})==D::Keep);
    assert(clip.classifyLine({0,1,5,1})==D::Split);
    assert(clip.classifyLine({4+5e-10,0,4+5e-10,1})==D::Discard);
    clip.inverted=true;
    assert(clip.classify(inside)==D::Split && clip.classify(outside)==D::Keep);
    assert(clip.classifyLine({7,2,8,2})==D::Keep);
    assert(!clip.contains({2,1})&&clip.contains({9,1}));
    clip.inverted=false;
    clip.polygon={{0,1},{1,2},{2,1},{1,0}};
    clip.prepare();
    assert(!clip.rectangle&&!clip.contains({0.1,0.1})&&clip.contains({1,1}));
    clip.polygon={{0,0},{5,0},{5,3},{4,3},{4,1},{3,1},{3,3},{2,3},{2,1},{1,1},{1,3},{0,3}};
    clip.prepare();
    const auto strips=clip.line({-1,2,6,2});
    assert(strips.size()==3&&std::abs(length(strips)-3)<1e-10);
    assert(clip.line({1.5,2,1.5,2}).empty());
    assert(clip.line({0.5,2,0.5,2}).size()==1);
    std::vector<CadMask> masks{{box(1,4),5},{box(3,6),9}};
    for(int i=10;i<40;i++)masks.push_back({box(i,i+1),12});
    CadMaskIndex index(masks);
    assert(index.lastOrder() == 12);
    assert(index.intersects(10,0,11,2,11));
    assert(!index.intersects(10,0,11,2,index.lastOrder()));
    assert(CadMaskIndex({}).lastOrder() == 0);
    auto subject=box(0,7,false).polygon;
    Edge2 edge{0,1,7,1};
    assert(index.candidates(0,0,7,2,0)==std::vector<size_t>({0,1}));
    for(int order:{0,5,9}){
        double visible=order==0?2:order==5?4:7;
        assert(std::abs(length(index.line(edge,order))-visible)<1e-8);
        assert(std::abs(area(index.fill(subject,order))-2*visible)<1e-8);
        assert(std::abs(length(maskLine(edge,order,masks))-visible)<1e-8);
        assert(std::abs(area(maskFill(subject,order,masks))-2*visible)<1e-8);
        assert(index.hides({2,1},order)==(order<5));
        assert(index.hides({3.5,1},order)==(order<9));
        assert(!index.hides({.5,1},order));
    }
    CadClip corner;
    corner.inverted=true;
    corner.polygon={{1,0},{1,2},{2,2},{2,1},{4,1},{4,0}};
    corner.prepare();
    std::vector<CadMask> nested{{corner,5}};
    CadMaskIndex clipped(nested);
    double total=0;
    for(auto& p:box(0,3,false).fill(subject))total+=area(clipped.fill(p,1));
    assert(std::abs(total-3)<1e-8);
    assert(!clipped.hides({2.5,1.5},1));
    assert(clipped.hides({1.5,1.5},1));
    ClipWorkBudget budget{1};
    try { index.fill(subject,0,&budget); assert(false); }
    catch(const std::runtime_error&) {}
}
