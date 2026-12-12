#pragma once
#include <cstdint>
#include <functional>
void prepareRenderTiles(const char* scenePath, int64_t budgetBytes,const std::function<void()>& previewReady);
