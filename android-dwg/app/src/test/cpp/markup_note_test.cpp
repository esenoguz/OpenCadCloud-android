#include "../../../../OpenCadCloud-Writer/native/libredwg/include/dwg.h"
#include <cassert>
#include <cmath>
#include <cstring>
#include <string>
#include "../../../../OpenCadCloud-Writer/native/box_note.h"

int main() {
    const std::string prefix = "{\\fArial|b0|i0;\\W1;\\Q0;\\pxqc;";
    char note[8192];
    unsigned columns = 0, rows = 0;
    const auto first = std::string(22, 'A') + u8"İ🙂";
    const auto source = first + "B\n" + first + "\n\\P{}";
    assert(cg_box_note(source.c_str(), note, &columns, &rows));
    assert(columns == 24 && rows == 4);
    assert(note == prefix + first + "\\P{}B\\P" + first + "\\P\\\\P\\{\\}}");
    char legacy[8192];
    assert(cg_encode_box_text(u8"ıİşŞğĞöüç🙂", legacy, sizeof legacy, 1));
    assert(std::string(legacy) == "\\U+0131\\U+0130\\U+015F\\U+015E\\U+011F\\U+011E\\U+00F6\\U+00FC\\U+00E7\\U+D83D\\U+DE42");
    assert(!cg_encode_box_text(u8"ı", legacy, 7, 1));
    assert(!cg_encode_box_text("\xc4", legacy, sizeof legacy, 0));
    assert(cg_encode_box_text(u8"İمرحبا🙂", legacy, sizeof legacy, 0));
    assert(std::string(legacy) == u8"İمرحبا\\U+D83D\\U+DE42");
    assert(!cg_encode_box_text(u8"🙂", legacy, 14, 0));
    std::string maximum;
    for (int i = 0; i < 1024; ++i) maximum += u8"ş";
    assert(cg_box_note(maximum.c_str(), note, &columns, &rows));
    assert(cg_encode_box_text(note, legacy, sizeof legacy, 1));
    assert(columns == 24 && rows == 43);
    assert(std::strlen(legacy) == prefix.size() + 1024 * 7 + 42 * 4 + 1);
    // Keep the maximum input intact even when every byte needs escaping.
    assert(cg_box_note(std::string(2048, '{').c_str(), note, &columns, &rows));
    assert(columns == 24 && rows == 86);
    assert(std::strlen(note) == prefix.size() + 4096 + 85 * 4 + 1);
    assert(!cg_box_note(std::string(2049, 'x').c_str(), note, &columns, &rows));
}
