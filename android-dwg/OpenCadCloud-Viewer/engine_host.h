#pragma once
#include <cstdint>
#include <string>
#include <vector>

// Platform services are deliberately separate from the common DWG decoder.
// Implementations must report failures, never replace missing outlines/clips
// with an apparently successful empty result.
struct CadEngineHost {
 virtual ~CadEngineHost() = default;
 // Stable device-tier cache capacity; separate from transient reader pressure.
 // The process memory monitor still enforces its adaptive safety budget.
 virtual size_t templateCacheBytes(size_t fallback) { return fallback; }
 // Unknown hosts may resolve different strings for identical text by handle.
 virtual bool hasTextOverrides() const { return true; }
 virtual void registerTextStyle(const std::string&,const std::string&) {}
 virtual std::vector<double> clip(const std::string& handle) = 0;
 virtual std::vector<float> outline(const std::string& text, const std::string& style,
   const char* encoding, bool unicode, const char* handle, double wrap, double height) = 0;
};
std::string cadDecode(CadEngineHost& host, const char* input, const char* output,
 int64_t sceneBytes, int64_t readerBytes, bool parallel, const char* layerOverrides = "", std::vector<uint8_t> planBytes = {},
 const uint8_t* largeData = nullptr, size_t largeSize = 0);
