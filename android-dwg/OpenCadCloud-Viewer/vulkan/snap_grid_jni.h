#pragma once
#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

// Matches SnapIndex.MAX_INLINE_POINTS for XYZ6 and XYZ7.
inline constexpr jint kMaxSnapGridPoints = 6065536;

// Keep the 128 x 128 layout and stable source order of SnapIndex.buildGrid.
// Project into cells using float extents and double arithmetic, including
// for XYZ5 whose separate precision appendix is used only for final hits.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_SnapGridValidation_gridMapped(
    JNIEnv* env, jobject, jobject data, jint count, jint stride,
    jintArray offsets, jintArray ids, jfloatArray bounds) {
  constexpr int side = 128, cells = side * side;
  if (!data || !offsets || !ids || !bounds || count <= 0 || count > kMaxSnapGridPoints ||
      (stride != 12 && stride != 20 && stride != 28) ||
      env->GetDirectBufferCapacity(data) < jlong(count) * stride ||
      env->GetArrayLength(offsets) != cells + 1 || env->GetArrayLength(ids) != count ||
      env->GetArrayLength(bounds) != 4) return JNI_FALSE;
  const auto* bytes = static_cast<const unsigned char*>(env->GetDirectBufferAddress(data));
  if (!bytes) return JNI_FALSE;
  float minX = INFINITY, minY = INFINITY, maxX = -INFINITY, maxY = -INFINITY;
  auto point = [&](int i, float& x, float& y) {
    if (stride == 28) {
      double pair[2];
      std::memcpy(pair, bytes + i * stride, sizeof(pair));
      x = float(pair[0]);
      y = float(pair[1]);
      return;
    }
    std::memcpy(&x, bytes + i * stride, 4);
    std::memcpy(&y, bytes + i * stride + 4, 4);
  };
  for (int i = 0; i < count; ++i) {
    float x, y;
    point(i, x, y);
    if (!std::isfinite(x) || !std::isfinite(y)) return JNI_FALSE;
    minX = std::min(minX, x);
    minY = std::min(minY, y);
    maxX = std::max(maxX, x);
    maxY = std::max(maxY, y);
  }
  float width = std::max(maxX - minX, 1e-9f);
  float height = std::max(maxY - minY, 1e-9f);
  if (!std::isfinite(width) || !std::isfinite(height)) return JNI_FALSE;
  auto cell = [&](int i) {
    float x, y;
    point(i, x, y);
    if (!std::isfinite(x) || !std::isfinite(y)) return 0;
    const int col = int(std::clamp((double(x) - minX) / width * side, 0., double(side - 1)));
    const int row = int(std::clamp((double(y) - minY) / height * side, 0., double(side - 1)));
    return row * side + col;
  };
  try {
    // A few distant entities can collapse millions of picks into one cell.
    // Estimate the central 99.6% per axis, leaving a margin around that range.
    // Both insertion and lookup clamp outliers to the edge cells. Exact XY
    // and elevation stay in the original records, including the outliers.
    if (count >= 65536) {
      const int step = count / 16384;
      std::vector<float> xs, ys;
      xs.reserve(1 + count / step);
      ys.reserve(1 + count / step);
      for (int i = 0; i < count; i += step) {
        float x, y;
        point(i, x, y);
        xs.push_back(x);
        ys.push_back(y);
      }
      auto tighten = [](std::vector<float>& values, float& low, float& extent) {
        std::sort(values.begin(), values.end());
        const auto tail = values.size() / 500;
        const float start = values[tail];
        const float span = values[values.size() - 1 - tail] - start;
        const float origin = start - span * .03f;
        if (span >= 1e-9f && span * 4 < extent && std::isfinite(origin)) {
          low = origin;
          extent = span * 1.06f;
        }
      };
      tighten(xs, minX, width);
      tighten(ys, minY, height);
    }
    std::vector<jint> cursor(cells + 1);
    for (int i = 0; i < count; ++i) ++cursor[cell(i) + 1];
    for (int i = 1; i <= cells; ++i) cursor[i] += cursor[i - 1];
    const jfloat box[] = {minX, minY, width, height};
    env->SetFloatArrayRegion(bounds, 0, 4, box);
    env->SetIntArrayRegion(offsets, 0, cells + 1, cursor.data());
    auto* result = env->GetIntArrayElements(ids, nullptr);
    if (!result) return JNI_FALSE;
    for (int i = 0; i < count; ++i) {
      const auto at = cursor[cell(i)]++;
      if (at >= count) {
        env->ReleaseIntArrayElements(ids, result, JNI_ABORT);
        return JNI_FALSE;
      }
      result[at] = i;
    }
    env->ReleaseIntArrayElements(ids, result, 0);
    return JNI_TRUE;
  } catch (const std::bad_alloc&) {
    return JNI_FALSE;
  }
}
