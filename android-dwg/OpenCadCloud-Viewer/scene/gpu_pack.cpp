#include <jni.h>
#include <cstdint>
#include <cstring>
#include <algorithm>
#include "gpu_pack.h"
static bool range(JNIEnv* e,jobject b,jlong at,jlong n){return b&&at>=0&&n>=0&&at<=e->GetDirectBufferCapacity(b)&&n<=e->GetDirectBufferCapacity(b)-at;}
static void invalid(JNIEnv* e){auto c=e->FindClass("java/lang/IllegalArgumentException");e->ThrowNew(c,"GPU pack buffer range");e->DeleteLocalRef(c);}
extern "C" JNIEXPORT void JNICALL Java_com_opencadcloud_bench_NativeFill_pack(JNIEnv* e,jobject,jobject source,jint offset,jint count,jobject positions,jobject colors,jint destination){
 if(!range(e,source,offset,int64_t(count)*12)||!range(e,positions,int64_t(destination)*8,int64_t(count)*8)||!range(e,colors,int64_t(destination)*4,int64_t(count)*4)){invalid(e);return;}
 auto s=static_cast<unsigned char*>(e->GetDirectBufferAddress(source))+offset;auto p=static_cast<unsigned char*>(e->GetDirectBufferAddress(positions))+int64_t(destination)*8;auto c=static_cast<unsigned char*>(e->GetDirectBufferAddress(colors))+int64_t(destination)*4;
 cg_pack_vertices(s,p,c,count);
}
extern "C" JNIEXPORT void JNICALL Java_com_opencadcloud_bench_NativeFill_repeat(JNIEnv* e,jobject,jobject buffer,jint at,jint count,jint value){
 if(!range(e,buffer,int64_t(at)*4,int64_t(count)*4)){invalid(e);return;}
 auto p=static_cast<uint32_t*>(e->GetDirectBufferAddress(buffer));cg_pack_repeat(p+at,count,uint32_t(value));
}
