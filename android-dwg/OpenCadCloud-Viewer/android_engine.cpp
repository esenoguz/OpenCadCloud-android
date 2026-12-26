#include <jni.h>
#include <sys/mman.h>
#include <unistd.h>
#include <algorithm>
#include <stdexcept>
#include "engine_host.h"
#include "reader/dwg_arena.h"

#include "text/android_font_host.h"
// One isolated job per process. Only the layer worker can consume cached
// outlines. A foreground open always computes complete font diagnostics.
static thread_local int outlineMode = 0;
extern "C" JNIEXPORT void JNICALL Java_com_opencadcloud_bench_NativeEngine_prepareOutlines(
    JNIEnv*, jobject, jboolean reuse) {
  outlineMode = reuse ? 2 : 1;
}
extern "C" JNIEXPORT void JNICALL Java_com_opencadcloud_bench_NativeEngine_coolMapping(JNIEnv* env,jobject,jobject buffer){
 auto address=reinterpret_cast<uintptr_t>(env->GetDirectBufferAddress(buffer));auto size=env->GetDirectBufferCapacity(buffer);if(!address||size<=0)return;
 auto page=size_t(sysconf(_SC_PAGESIZE));auto begin=address&~uintptr_t(page-1);auto end=(address+size)&~uintptr_t(page-1);if(end>begin)madvise(reinterpret_cast<void*>(begin),end-begin,MADV_DONTNEED);
}
extern "C" JNIEXPORT void JNICALL Java_com_opencadcloud_bench_NativeEngine_readerBudget(JNIEnv*,jobject,jlong bytes){cg_arena_limit(std::max<jlong>(0,bytes));}
extern "C" JNIEXPORT jstring JNICALL Java_com_opencadcloud_bench_NativeEngine_decode(
    JNIEnv* env, jobject, jstring input, jstring output, jlong sceneBytes, jlong readerBytes,
    jboolean parallel, jstring layerOverrides) {
  const char* in = env->GetStringUTFChars(input, nullptr);
  if (!in) return nullptr;
  const char* out = env->GetStringUTFChars(output, nullptr);
  const char* layers = out && layerOverrides ? env->GetStringUTFChars(layerOverrides, nullptr) : "";
  jstring value = nullptr;
  if (out && layers) {
    try {
      AndroidHost host(env);
      if (outlineMode) host.openOutlines(in, out, outlineMode == 2);
      auto result = cadDecode(host, in, out, sceneBytes, readerBytes, parallel, layers);
      if (outlineMode) {
        host.finishOutlines();
        if (!result.empty() && result.back() == '}') {
          result.pop_back();
          result += ",\"outlineCacheHits\":" + std::to_string(host.outlineHits) + "}";
        }
      }
      value = env->NewStringUTF(result.c_str());
    } catch (const std::exception& ex) {
      auto cls = env->FindClass("java/lang/RuntimeException");
      if (cls) {
        env->ThrowNew(cls, ex.what());
        env->DeleteLocalRef(cls);
      }
    }
  }
  if (out && layerOverrides && layers) env->ReleaseStringUTFChars(layerOverrides, layers);
  if (out) env->ReleaseStringUTFChars(output, out);
  env->ReleaseStringUTFChars(input, in);
  return value;
}
