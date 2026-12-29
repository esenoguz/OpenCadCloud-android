#pragma once
#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

// Matches SnapIndex.MAX_INLINE_POINTS for XYZ6–9.
inline constexpr jint kMaxSnapGridPoints = 6065536;

// Validate the mapped id plane with one bounds check and a vectorizable
// maximum reduction, including when the spatial grid is restored from disk.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_SnapGridValidation_validAttributes(
    JNIEnv* env, jobject, jobject data, jint offset, jint points, jint entries) {
  if (!data || offset < 0 || points <= 0 || points > kMaxSnapGridPoints ||
      entries < 1 || entries > 65536 || entries > points) return JNI_FALSE;
  const auto width = entries <= 256 ? 1 : 2;
  if (env->GetDirectBufferCapacity(data) < jlong(offset) + jlong(points) * width) return JNI_FALSE;
  const auto* base = static_cast<const unsigned char*>(env->GetDirectBufferAddress(data));
  if (!base) return JNI_FALSE;
  const auto* ids = base + offset;
  if (width == 1) {
    unsigned char maximum = 0;
    for (int i=0; i<points; ++i) maximum = std::max(maximum, ids[i]);
    return maximum < entries;
  }
  unsigned short maximum = 0;
  for (int i=0; i<points; ++i) {
    unsigned short id;
    std::memcpy(&id, ids + i*2, 2);
    maximum = std::max(maximum, id);
  }
  return maximum < entries;
}

// Keep the 128 x 128 layout and stable source order of SnapIndex.buildGrid.
// Project into cells using float extents and double arithmetic, including
// for XYZ5 whose separate precision appendix is used only for final hits.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_SnapGridValidation_gridMapped(
    JNIEnv* env, jobject, jobject data, jint count, jint stride,
    jintArray offsets, jintArray ids, jfloatArray bounds) {
  constexpr int side = 128, cells = side * side;
  const bool prefix=stride==-16;
  const int pages=prefix && count>0 && count<=kMaxSnapGridPoints ? (count+31)/32 : 0;
  if (!data || !offsets || !ids || !bounds || count <= 0 || count > kMaxSnapGridPoints ||
      (!prefix && stride != 12 && stride != 16 && stride != 20 && stride != 28) ||
      env->GetDirectBufferCapacity(data) < (prefix ? jlong(pages)*4 : jlong(count)*stride) ||
      env->GetArrayLength(offsets) != cells + 1 || env->GetArrayLength(ids) != count ||
      env->GetArrayLength(bounds) != 4) return JNI_FALSE;
  const auto* bytes = static_cast<const unsigned char*>(env->GetDirectBufferAddress(data));
  if (!bytes) return JNI_FALSE;
  auto page=[&](int g) {
    uint32_t p;
    std::memcpy(&p,bytes+g*4,4);
    return p;
  };
  if(prefix) {
    size_t length=0;
    for(int g=0;g<pages;++g) {
      const auto p=page(g),code=p>>25;
      if(code>80 || (p&0x1ffffff)*4!=length) return JNI_FALSE;
      length+=16+(((std::min(32,count-32*g)-1)*(code/9+code%9)+3)&~3u);
    }
    if(env->GetDirectBufferCapacity(data)<jlong(length)+pages*4) return JNI_FALSE;
  }
  float minX = INFINITY, minY = INFINITY, maxX = -INFINITY, maxY = -INFINITY;
  auto point = [&](int i, float& x, float& y) {
    if(prefix) {
      const auto p=page(i/32), code=p>>25, a=code/9, b=code%9;
      const auto* base=bytes+pages*4+(p&0x1ffffff)*4;
      const auto j=i%32;
      auto value=[&](int axis,unsigned width,unsigned end) {
        uint64_t bits;
        std::memcpy(&bits,base+axis*8,8);
        if(j && width) {
          uint64_t suffix;
          std::memcpy(&suffix,base+8+(j-1)*(a+b)+end,8);
          const auto shift=64-8*width;
          bits=(bits&~(UINT64_MAX>>shift)) | (suffix>>shift);
        }
        double v;
        std::memcpy(&v,&bits,8);
        return float(v);
      };
      x=value(0,a,a);
      y=value(1,b,a+b);
      return;
    }
    if (stride == 28 || stride == 16) {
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
