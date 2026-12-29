#pragma once
#include <stdexcept>

namespace opencadcloud::vulkan {
using Cancel = bool (*)(void*);

class OperationCancelled final : public std::runtime_error {
public:
    OperationCancelled() : std::runtime_error("DWG operation cancelled") {}
};

// The caller owns both arguments and synchronizes any cross-thread flag.
struct Cancellation {
    Cancel requested = nullptr;
    void* context = nullptr;

    void checkpoint() const {
        if (requested && requested(context)) throw OperationCancelled();
    }
};
} // namespace opencadcloud::vulkan
