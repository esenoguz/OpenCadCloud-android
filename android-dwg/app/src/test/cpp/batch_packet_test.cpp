#include <cassert>
#include <cstdint>
#include "../../../../OpenCadCloud-Writer/native/batch_packet.h"

int main() {
    for (int operation : {0, 3}) {
        std::string bytes;
        auto word = [&](uint32_t n) {
            for (int i = 24; i >= 0; i -= 8) bytes.push_back(char(n >> i));
        };
        word(1); word(operation); word(2);
        const std::string note = operation ? "1 0 1 2" : u8"Ölçü 📐";
        for (int i : {1, 30}) {
            word(i);
            for (int k = 0; k < 4; ++k) {
                word(k == 0 ? 0xc0000000u : 0x3ff00000u);
                word(0);
            }
            word(note.size());
            bytes += note;
        }
        BatchPacket packet(bytes);
        assert(packet.parse() && packet.drawing == (operation == 3));
        assert(packet.items.size() == 2 && packet.items[0].x == -2.0);
        assert(packet.items[1].height == 1 && packet.items[1].color == 30);
        assert(packet.items[0].payload == note && packet.items[1].payload == note);
        for (size_t n = 0; n < bytes.size(); ++n)
            assert(!BatchPacket(bytes.substr(0, n)).parse());
        assert(!BatchPacket(bytes + "!").parse());
        for (auto index : {3u, 7u, 10u, 15u, 48u, 52u}) {
            auto broken = bytes;
            broken[index] = index == 52 ? 0 : 42;
            assert(!BatchPacket(broken).parse());
        }
    }
}
