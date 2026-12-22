#include <jni.h>
#include <sys/mman.h>
#include <unistd.h>
#include <algorithm>
#include <stdexcept>
#include "engine_host.h"
#include "reader/dwg_arena.h"

#include "text/android_font_host.h"
extern "C" JNIEXPORT void JNICALL Java_com_opencadcloud_bench_NativeEngine_coolMapping(JNIEnv* env,jobject,jobject buffer){
 auto address=reinterpret_cast<uintptr_t>(env->GetDirectBufferAddress(buffer));auto size=env->GetDirectBufferCapacity(buffer);if(!address||size<=0)return;
 auto page=size_t(sysconf(_SC_PAGESIZE));auto begin=address&~uintptr_t(page-1);auto end=(address+size)&~uintptr_t(page-1);if(end>begin)madvise(reinterpret_cast<void*>(begin),end-begin,MADV_DONTNEED);
}
extern "C" JNIEXPORT void JNICALL Java_com_opencadcloud_bench_NativeEngine_readerBudget(JNIEnv*,jobject,jlong bytes){cg_arena_limit(std::max<jlong>(0,bytes));}
extern "C" JNIEXPORT jstring JNICALL Java_com_opencadcloud_bench_NativeEngine_decode(JNIEnv* env,jobject,jstring input,jstring output,jlong sceneBytes,jlong readerBytes,jboolean parallel){
 const char* in=env->GetStringUTFChars(input,nullptr);const char* out=env->GetStringUTFChars(output,nullptr);
 jstring value=nullptr;
 try {AndroidHost host(env);auto result=cadDecode(host,in,out,sceneBytes,readerBytes,parallel);value=env->NewStringUTF(result.c_str());}
 catch(const std::exception& ex){auto cls=env->FindClass("java/lang/RuntimeException");if(cls){env->ThrowNew(cls,ex.what());env->DeleteLocalRef(cls);}}
 env->ReleaseStringUTFChars(input,in);env->ReleaseStringUTFChars(output,out);return value;
}
