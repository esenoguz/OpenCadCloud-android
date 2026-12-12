#pragma once
#include <cstddef>
#include <cstdint>
#include <vector>
#include <stdexcept>

namespace opencadcloud::independent {
// Format-neutral read capability. Implementations must not expose source writes.
class ReadSource {
public:
    virtual ~ReadSource() = default;
    virtual std::uint64_t size() const = 0;
    virtual bool read(std::uint64_t offset, std::uint8_t* destination,
                      std::size_t length) const = 0;
};

struct BytePatch {
    std::uint64_t offset;
    std::vector<std::uint8_t> before;
    std::vector<std::uint8_t> after;
};

// A trusted format-specific planner must authorize these ranges separately.
// This primitive does NOT validate DWG ownership, references, CRCs or codecs.
struct PreservationPlan {
    std::uint64_t source_size;
    std::vector<BytePatch> patches; // Sorted, disjoint, nonempty, same-size edits.
    std::vector<std::uint8_t> append;
};

enum class Verification {
    verified, invalid_plan, source_changed, candidate_changed, read_failed,
    cancelled, invalid_budget
};
using Cancel = bool (*)(void*);
class OperationCancelled final:public std::runtime_error {
public:OperationCancelled():std::runtime_error("DWG operation cancelled"){}
};
// Caller owns callback/context for the entire synchronous call. If another
// thread sets cancellation, its shared flag must be synchronized by the caller.
struct Cancellation {
    Cancel requested=nullptr;
    void* context=nullptr;
    void checkpoint()const{if(requested&&requested(context))throw OperationCancelled();}
};

// Compares complete source/candidate streams in bounded windows. No file writes.
// A successful result is only byte-level evidence, never publication authority.
Verification verify_preservation(const ReadSource& source,
                                 const ReadSource& candidate,
                                 const PreservationPlan& plan,
                                 std::size_t window_bytes = 64 * 1024,
                                 Cancel cancelled = nullptr,
                                 void* context = nullptr);
}
