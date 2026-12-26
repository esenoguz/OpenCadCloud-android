#include <jni.h>
#include <dlfcn.h>
#include <string>
#include <vector>
#include <cstdio>
#include <cstdint>
#include <fcntl.h>
#include <unistd.h>
#include <malloc.h>
#include "batch_packet.h"
extern "C" int __wrap_open(const char*,int,...);
extern "C" int cg_edit_list(const char*,const char*,int);
extern "C" int cg_edit_donor(int,char**);
extern "C" int cg_annotation_donor(int,char**);
extern "C" int cg_annotation_list(const char*,const char*);
// Byte arrays are real UTF-8 (JNI's modified UTF-8 corrupts supplementary text).
static std::string utf8(JNIEnv* e,jbyteArray a) {
 std::string s(e->GetArrayLength(a),'\0'); e->GetByteArrayRegion(a,0,s.size(),reinterpret_cast<jbyte*>(s.data())); return s;
}
extern "C" JNIEXPORT jboolean JNICALL Java_com_opencadcloud_bench_MarkupNative_list(
 JNIEnv* e,jobject,jbyteArray input,jbyteArray output,jint mode) {
 if(mode==3 || mode==7 || mode==8)return cg_edit_list(utf8(e,input).c_str(),utf8(e,output).c_str(),mode)==0;
 return cg_annotation_list(utf8(e,input).c_str(),utf8(e,output).c_str())==0;
}
extern "C" JNIEXPORT jstring JNICALL Java_com_opencadcloud_bench_MarkupNative_batch(
    JNIEnv *env, jobject, jbyteArray input, jbyteArray donor, jbyteArray output, jbyteArray packet) {
    const auto bytes=utf8(env,packet);
    BatchPacket batch(bytes);
    if (!batch.parse()) return env->NewStringUTF("Invalid batch");
    const auto source=utf8(env,input), sparse=utf8(env,donor), destination=utf8(env,output);
    uint64_t seed=0;
    int status=cg_batch_donor(source.c_str(),sparse.c_str(),batch.items.data(),
                              batch.items.size(),batch.drawing,&seed);
    // Fall back only before packaging, when the source needs another append layout.
    if (status==3 || status==6 || status==7 || status==8 || status==9)
        return env->NewStringUTF("serial-required");
    if (status) return env->NewStringUTF(("Batch donor failed "+std::to_string(status)).c_str());
    mallopt(M_PURGE,0);
    void *library=dlopen("libcgmarkupcontainer.so",RTLD_NOW|RTLD_LOCAL);
    if (!library) return env->NewStringUTF("Container writer unavailable");
    using SaveBatch=char *(*)(const char *,const char *,const char *,uint64_t,int,int);
    auto save=reinterpret_cast<SaveBatch>(dlsym(library,"cg_markup_repack_batch"));
    auto release=reinterpret_cast<void(*)(char *)>(dlsym(library,"cg_markup_free"));
    if (!save || !release) return env->NewStringUTF("Batch exports unavailable");
    char *error=save(source.c_str(),sparse.c_str(),destination.c_str(),seed,
                     batch.items.size(),batch.drawing ? 1 : 6);
    jstring result=env->NewStringUTF(error ? error : "");
    if (error) release(error);
    return result;
}
extern "C" JNIEXPORT jstring JNICALL Java_com_opencadcloud_bench_MarkupNative_write(
 JNIEnv* e,jobject,jbyteArray input,jbyteArray donor,jbyteArray output,jdouble x,jdouble y,jdouble w,jdouble h,jbyteArray note,jint operation,jlong handle,jint color) {
 char handleText[32];snprintf(handleText,sizeof handleText,"%llx",(unsigned long long)handle);
 std::vector<std::string> args={"markup",utf8(e,input),utf8(e,donor),std::to_string(x),std::to_string(y),std::to_string(w),std::to_string(h),utf8(e,note),std::to_string(operation),handleText,std::to_string(color)};
 // Preserve small-coordinate precision; std::to_string alone truncates at six decimals.
 double values[]={x,y,w,h}; for(int i=0;i<4;i++){char b[64];snprintf(b,sizeof b,"%.17g",values[i]);args[i+3]=b;}
 std::vector<char*> argv; for(auto& s:args)argv.push_back(s.data());
 int code=operation>=3?cg_edit_donor(argv.size(),argv.data()):cg_annotation_donor(argv.size(),argv.data());
 if(code)return e->NewStringUTF(("DWG annotation donor failed ("+std::to_string(code)+")").c_str());
 // Return freed decode arenas before the independent container validation pass.
 mallopt(M_PURGE,0);
 FILE* f=fopen((args[2]+".annotation.json").c_str(),"r");
 unsigned original=0,count=0; unsigned long long seed=0;
 if(!f)return e->NewStringUTF("Missing donor metadata");
 int fields=fscanf(f,"{\"originalObjects\":%u,\"objects\":%u,\"nextHandle\":%llu",&original,&count,&seed);fclose(f);
 if(fields!=3||(count<original || count-original>((operation==3 || operation==4) && args[7].rfind("7 ",0)==0 ? 1291 : operation>=3?32:7)))return e->NewStringUTF("Invalid donor object count");
 void* library=dlopen("libcgmarkupcontainer.so",RTLD_NOW|RTLD_LOCAL);
 if(!library)return e->NewStringUTF("Container writer could not be loaded");
 auto save=reinterpret_cast<char*(*)(const char*,const char*,const char*,uint64_t,int,uint64_t)>(dlsym(library,"cg_markup_repack"));
 auto release=reinterpret_cast<void(*)(char*)>(dlsym(library,"cg_markup_free"));
 if(!save||!release)return e->NewStringUTF("Container writer exports unavailable");
 auto target=utf8(e,output); char* error=save(args[1].c_str(),args[2].c_str(),target.c_str(),seed,operation,(uint64_t)handle);
 // Error diagnostics are internal English ASCII. The process owns the AOT runtime until exit.
 jstring result=e->NewStringUTF(error?error:""); if(error)release(error); return result;
}
