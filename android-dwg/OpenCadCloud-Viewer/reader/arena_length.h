#pragma once
#include <cstddef>
#include <cstdint>

namespace occ {
constexpr size_t arenaLength(size_t bytes, size_t page) {
    if (!page || (page & (page - 1)) || bytes > SIZE_MAX - (page - 1)) return 0;
    return (bytes + page - 1) & ~(page - 1);
}
}
