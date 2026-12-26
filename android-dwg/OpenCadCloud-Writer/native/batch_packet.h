#pragma once
#include "batch.h"
#include "palette.h"
#include <cmath>
#include <cstring>
#include <string>
#include <vector>

// Private Binder packet from MarkupBatchPacket. Read big-endian values without
// assuming alignment or relying on modified UTF-8 for supplementary characters.
class BatchPacket {
    const std::string &bytes;
    size_t cursor=0;
    std::vector<std::string> payloads;

    uint32_t word() {
        uint32_t value=0;
        for (int i=0;i<4;i++) value=(value<<8)|static_cast<unsigned char>(bytes[cursor++]);
        return value;
    }

    double coordinate() {
        uint64_t bits=static_cast<uint64_t>(word())<<32;
        bits|=word();
        double value;
        std::memcpy(&value,&bits,sizeof value);
        return value;
    }

public:
    explicit BatchPacket(const std::string &input):bytes(input) {}
    std::vector<CgBatchItem> items;
    bool drawing=false;

    bool parse() {
        if (cursor || bytes.size()<12 || bytes.size()>384*1024 || word()!=1) return false;
        auto operation=word(), count=word();
        if ((operation!=0 && operation!=3) || count<2 || count>256) return false;
        drawing=operation==3;
        payloads.reserve(count);
        items.reserve(count);
        for (unsigned i=0;i<count;i++) {
            if (bytes.size()-cursor<40) return false;
            CgBatchItem item{};
            item.color=static_cast<int>(word());
            item.x=coordinate();
            item.y=coordinate();
            item.width=coordinate();
            item.height=coordinate();
            auto length=word();
            if (!valid_palette_color(item.color) || !std::isfinite(item.x) || !std::isfinite(item.y) ||
                !std::isfinite(item.width) || !std::isfinite(item.height) || item.width<=0 || item.height<=0 ||
                !length || length>(drawing?32768u:2048u) || length>bytes.size()-cursor) return false;
            payloads.emplace_back(bytes,cursor,length);
            if (payloads.back().find('\0')!=std::string::npos) return false;
            item.payload=payloads.back().c_str();
            cursor+=length;
            items.push_back(item);
        }
        return cursor==bytes.size();
    }
};
