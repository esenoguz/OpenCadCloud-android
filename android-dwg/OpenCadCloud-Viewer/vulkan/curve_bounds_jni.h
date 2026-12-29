#pragma once

#include <algorithm>
#include <cmath>
#include <cstring>
#include <jni.h>

extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_CurveSnaps_buildMappedBounds(
    JNIEnv *env, jobject, jobject data, jint count, jdoubleArray bounds) {
  constexpr int group = 16;
  constexpr int stride = 11 * sizeof(double);
  if (!data || !bounds || count <= 0 || count > 500000 ||
      env->GetDirectBufferCapacity(data) < count * stride ||
      env->GetArrayLength(bounds) != ((count + group - 1) / group) * 4)
    return JNI_FALSE;
  const auto *bytes = static_cast<const unsigned char *>(env->GetDirectBufferAddress(data));
  if (!bytes) return JNI_FALSE;
  auto *out = env->GetDoubleArrayElements(bounds, nullptr);
  if (!out) return JNI_FALSE;

  for (int first = 0; first < count; first += group) {
    auto *box = out + first / group * 4;
    const int end = std::min(first + group, count);
    for (int i = first; i < end; ++i) {
      // Native-order XYZ records can start on a four-byte boundary.
      double record[11];
      std::memcpy(record, bytes + i * stride, sizeof(record));
      for (double value : record) {
        if (!std::isfinite(value)) {
          env->ReleaseDoubleArrayElements(bounds, out, JNI_ABORT);
          return JNI_FALSE;
        }
      }
      const double x = record[0], y = record[1];
      const double dx = std::hypot(record[3], record[6]);
      const double dy = std::hypot(record[4], record[7]);
      if (i == first || x - dx < box[0]) box[0] = x - dx;
      if (i == first || y - dy < box[1]) box[1] = y - dy;
      if (i == first || x + dx > box[2]) box[2] = x + dx;
      if (i == first || y + dy > box[3]) box[3] = y + dy;
    }
  }
  env->ReleaseDoubleArrayElements(bounds, out, 0);
  return JNI_TRUE;
}
