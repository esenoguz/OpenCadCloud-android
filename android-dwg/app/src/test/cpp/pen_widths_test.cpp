#include "../../../../OpenCadCloud-Writer/native/pen_widths.h"
#include <cassert>
#include <string>

int main() {
    CgPenStyle pen{};
    Dwg_Entity_LWPOLYLINE line{};
    line.num_points = 3;
    assert(cg_parse_pen_style("", 3, &pen) && pen.lineweight == 25);
    for (int weight : {13, 25, 40, 15, 30, 50, 60, 70, 90, 100, 120, 140, 158, 200, 211}) {
        const auto suffix = "PEN " + std::to_string(weight);
        assert(cg_parse_pen_style(suffix.c_str(), 3, &pen) && pen.lineweight == weight);
        assert(cg_apply_pen_style(&line, 3, &pen));
        assert(!line.widths && !line.num_widths && !line.flag);
    }
    for (auto invalid : {
             "PEN 0", "PEN 250", "PEN 15x", "PENWIDTHS", "PENWIDTHS ", "PENWIDTHS 1 2",
             "PENWIDTHS 1 2 3 4", "PENWIDTHS 1 2 0", "PENWIDTHS -1 2 3", "PENWIDTHS 1 nan 3",
             "PENWIDTHS inf 2 3", "PENWIDTHS 1 2 1e999", "PENWIDTHS 1 2 1e-999",
             "PENWIDTHS 1 2 3abc", "PENWIDTHS 1 2 0x1p4", "PENWIDTHS 1+2 3",
             "PENWIDTHS 1 2 3\n", "PENWIDTHS 1  2 3", "PENWIDTHS 1\t2 3"
         }) assert(!cg_parse_pen_style(invalid, 3, &pen));

    assert(cg_parse_pen_style("PENWIDTHS 0.125 2.5E-1 1.75", 3, &pen));
    assert(pen.lineweight == 0);
    assert(!cg_apply_pen_style(&line, 2, &pen));
    for (int closed : {0, 512}) {
        line.flag = 4 | 128 | closed;
        line.const_width = 42;
        assert(cg_apply_pen_style(&line, 3, &pen));
        assert(line.flag == (32 | 128 | closed));
        assert(line.num_widths == 3 && line.const_width == 0);
        assert(line.widths[0].start == 0.125 && line.widths[0].end == 0.25);
        assert(line.widths[1].start == 0.25 && line.widths[1].end == 1.75);
        assert(line.widths[2].start == 1.75 && line.widths[2].end == (closed ? 0.125 : 1.75));
        assert(!cg_apply_pen_style(&line, 3, &pen));
        free(line.widths);
        line.widths = nullptr;
        line.num_widths = 0;
    }

    std::string longest = "PENWIDTHS";
    for (int i = 1; i <= 256; ++i) longest += " " + std::to_string(i);
    assert(!cg_parse_pen_style("PENWIDTHS 1", 1, &pen));
    assert(!cg_parse_pen_style((longest + " 257").c_str(), 257, &pen));
    assert(cg_parse_pen_style(longest.c_str(), 256, &pen));
    line = {};
    line.num_points = 256;
    assert(cg_apply_pen_style(&line, 256, &pen));
    assert(line.num_widths == 256 && line.widths[254].end == 256 && line.widths[255].start == 256);
    free(line.widths);
}
