#include <jni.h>
#include <dlfcn.h>
#include <cstdint>
#include <string>

static thread_local JNIEnv* fingerprintEnv=nullptr;
static thread_local jclass fingerprintClass=nullptr;
extern "C" JNIEXPORT jboolean JNICALL Java_com_opencadcloud_bench_MarkupNative_legacyWriterLoaded(JNIEnv*,jobject) {
 void* library=dlopen("libcgmarkup.so",RTLD_NOW|RTLD_NOLOAD);
 if(!library)return JNI_FALSE;
 dlclose(library);
 return JNI_TRUE;
}
extern "C" int cg_markup_fingerprint(const char* path,unsigned char* output) {
 auto e=fingerprintEnv;
 if(!e||!fingerprintClass||!path||!output)return -1;
 if(e->PushLocalFrame(4)<0){e->ExceptionClear();return -1;}
 auto method=e->GetStaticMethodID(fingerprintClass,"fingerprint","(Ljava/lang/String;)[B");
 auto name=e->NewStringUTF(path);
 auto result=method&&!e->ExceptionCheck()?static_cast<jbyteArray>(e->CallStaticObjectMethod(fingerprintClass,method,name)):nullptr;
 int status=-1;
 if(!e->ExceptionCheck()&&result&&e->GetArrayLength(result)==40) {
   e->GetByteArrayRegion(result,0,40,reinterpret_cast<jbyte*>(output));
   if(!e->ExceptionCheck())status=0;
 }
 if(e->ExceptionCheck())e->ExceptionClear();
 e->PopLocalFrame(nullptr);
 return status;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_opencadcloud_bench_MarkupNative_updateAcadSharp(
 JNIEnv* e,jobject receiver,jbyteArray input,jbyteArray output,jdouble x,jdouble y,jdouble w,jdouble h,
 jbyteArray note,jlong handle,jint color) {
 if(!input||!output||!note||handle<=0)return e->NewStringUTF("Invalid ACadSharp request");
 auto bytes=[&](jbyteArray value) {
   std::string result(e->GetArrayLength(value),'\0');
   e->GetByteArrayRegion(value,0,result.size(),reinterpret_cast<jbyte*>(result.data()));
   return result;
 };
 if(e->GetArrayLength(note)>2048)return e->NewStringUTF("Annotation text limit exceeded");
 auto source=bytes(input),target=bytes(output),text=bytes(note);
 if(e->ExceptionCheck())return nullptr;
 if(source.find('\0')!=std::string::npos||target.find('\0')!=std::string::npos)
   return e->NewStringUTF("Invalid capability path");
 void* library=dlopen("libcgmarkupcontainer.so",RTLD_NOW|RTLD_LOCAL);
 if(!library)return e->NewStringUTF("ACadSharp writer could not be loaded");
 using Update=char*(*)(const char*,const char*,uint64_t,double,double,double,double,const char*,int,int);
 auto update=reinterpret_cast<Update>(dlsym(library,"cg_acadsharp_annotation_update"));
 auto release=reinterpret_cast<void(*)(char*)>(dlsym(library,"cg_markup_free"));
 if(!update||!release)return e->NewStringUTF("ACadSharp writer exports unavailable");
 auto caller=e->GetObjectClass(receiver);
 if(!caller)return nullptr;
 fingerprintEnv=e;fingerprintClass=caller;
 char* error=update(source.c_str(),target.c_str(),static_cast<uint64_t>(handle),x,y,w,h,
   text.data(),static_cast<int>(text.size()),color);
 fingerprintEnv=nullptr;fingerprintClass=nullptr;e->DeleteLocalRef(caller);
 jstring result=e->NewStringUTF(error?error:"");
 if(error)release(error);
 return result;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_opencadcloud_bench_MarkupNative_deleteAcadSharp(
 JNIEnv* e,jobject receiver,jbyteArray input,jbyteArray output,jlong handle,jboolean drawing) {
 if(!input||!output||handle<=0)return e->NewStringUTF("Invalid ACadSharp delete request");
 auto bytes=[&](jbyteArray value) {
   std::string result(e->GetArrayLength(value),'\0');
   e->GetByteArrayRegion(value,0,result.size(),reinterpret_cast<jbyte*>(result.data()));
   return result;
 };
 auto source=bytes(input),target=bytes(output);
 if(e->ExceptionCheck())return nullptr;
 if(source.empty()||target.empty()||source.find('\0')!=std::string::npos||target.find('\0')!=std::string::npos)
   return e->NewStringUTF("Invalid capability path");
 void* library=dlopen("libcgmarkupcontainer.so",RTLD_NOW|RTLD_LOCAL);
 if(!library)return e->NewStringUTF("ACadSharp writer could not be loaded");
 using Delete=char*(*)(const char*,const char*,uint64_t);
 auto remove=reinterpret_cast<Delete>(dlsym(library,drawing?"cg_acadsharp_draft_delete":"cg_acadsharp_annotation_delete"));
 auto release=reinterpret_cast<void(*)(char*)>(dlsym(library,"cg_markup_free"));
 if(!remove||!release)return e->NewStringUTF("ACadSharp writer exports unavailable");
 auto caller=e->GetObjectClass(receiver);
 if(!caller)return nullptr;
 fingerprintEnv=e;fingerprintClass=caller;
 char* error=remove(source.c_str(),target.c_str(),static_cast<uint64_t>(handle));
 fingerprintEnv=nullptr;fingerprintClass=nullptr;e->DeleteLocalRef(caller);
 jstring result=e->NewStringUTF(error?error:"");
 if(error)release(error);
 return result;
}

extern "C" JNIEXPORT jstring JNICALL Java_com_opencadcloud_bench_MarkupNative_addAcadSharp(
 JNIEnv* e,jobject receiver,jbyteArray input,jbyteArray output,jdouble x,jdouble y,jdouble w,jdouble h,
 jbyteArray note,jlong handle,jint color) {
 if(!input||!output||!note||handle<=0)return e->NewStringUTF("Invalid ACadSharp request");
 auto bytes=[&](jbyteArray value) {
   std::string result(e->GetArrayLength(value),'\0');
   e->GetByteArrayRegion(value,0,result.size(),reinterpret_cast<jbyte*>(result.data()));
   return result;
 };
 if(e->GetArrayLength(note)>2048)return e->NewStringUTF("Annotation text limit exceeded");
 auto source=bytes(input),target=bytes(output),text=bytes(note);
 if(e->ExceptionCheck())return nullptr;
 if(source.find('\0')!=std::string::npos||target.find('\0')!=std::string::npos)
   return e->NewStringUTF("Invalid capability path");
 void* library=dlopen("libcgmarkupcontainer.so",RTLD_NOW|RTLD_LOCAL);
 if(!library)return e->NewStringUTF("ACadSharp writer could not be loaded");
 using Update=char*(*)(const char*,const char*,int64_t,double,double,double,double,const char*,int,int);
 auto update=reinterpret_cast<Update>(dlsym(library,"cg_acadsharp_annotation_add"));
 auto release=reinterpret_cast<void(*)(char*)>(dlsym(library,"cg_markup_free"));
 if(!update||!release)return e->NewStringUTF("ACadSharp writer exports unavailable");
 auto caller=e->GetObjectClass(receiver);
 if(!caller)return nullptr;
 fingerprintEnv=e;fingerprintClass=caller;
 char* error=update(source.c_str(),target.c_str(),static_cast<int64_t>(handle),x,y,w,h,
   text.data(),static_cast<int>(text.size()),color);
 fingerprintEnv=nullptr;fingerprintClass=nullptr;e->DeleteLocalRef(caller);
 jstring result=e->NewStringUTF(error?error:"");
 if(error)release(error);
 return result;
}


extern "C" JNIEXPORT jstring JNICALL Java_com_opencadcloud_bench_MarkupNative_listAcadSharp(
 JNIEnv* e,jobject receiver,jbyteArray input,jbyteArray output,jboolean drawings) {
 if(!input||!output)return e->NewStringUTF("Invalid ACadSharp list request");
 auto bytes=[&](jbyteArray value) {
   std::string result(e->GetArrayLength(value),'\0');
   e->GetByteArrayRegion(value,0,result.size(),reinterpret_cast<jbyte*>(result.data()));
   return result;
 };
 auto source=bytes(input),target=bytes(output);
 if(e->ExceptionCheck())return nullptr;
 if(source.empty()||target.empty()||source.find('\0')!=std::string::npos||target.find('\0')!=std::string::npos)
   return e->NewStringUTF("Invalid capability path");
 void* library=dlopen("libcgmarkupcontainer.so",RTLD_NOW|RTLD_LOCAL);
 if(!library)return e->NewStringUTF("ACadSharp writer could not be loaded");
 using Delete=char*(*)(const char*,const char*);
 auto remove=reinterpret_cast<Delete>(dlsym(library,drawings?"cg_acadsharp_draft_list":"cg_acadsharp_annotation_list"));
 auto release=reinterpret_cast<void(*)(char*)>(dlsym(library,"cg_markup_free"));
 if(!remove||!release)return e->NewStringUTF("ACadSharp writer exports unavailable");
 auto caller=e->GetObjectClass(receiver);
 if(!caller)return nullptr;
 fingerprintEnv=e;fingerprintClass=caller;
 char* error=remove(source.c_str(),target.c_str());
 fingerprintEnv=nullptr;fingerprintClass=nullptr;e->DeleteLocalRef(caller);
 jstring result=e->NewStringUTF(error?error:"");
 if(error)release(error);
 return result;
}


extern "C" JNIEXPORT jstring JNICALL Java_com_opencadcloud_bench_MarkupNative_addDraftAcadSharp(
 JNIEnv* e,jobject receiver,jbyteArray input,jbyteArray output,jbyteArray payload,jint color,jlong handle) {
 if(!input||!output||!payload||e->GetArrayLength(payload)<1||e->GetArrayLength(payload)>32768)return e->NewStringUTF("Invalid ACadSharp draft request");
 auto bytes=[&](jbyteArray value) {
   std::string result(e->GetArrayLength(value),'\0');
   e->GetByteArrayRegion(value,0,result.size(),reinterpret_cast<jbyte*>(result.data()));
   return result;
 };
 auto source=bytes(input),target=bytes(output),data=bytes(payload);
 if(e->ExceptionCheck())return nullptr;
 if(source.empty()||target.empty()||source.find('\0')!=std::string::npos||target.find('\0')!=std::string::npos)
   return e->NewStringUTF("Invalid capability path");
 void* library=dlopen("libcgmarkupcontainer.so",RTLD_NOW|RTLD_LOCAL);
 if(!library)return e->NewStringUTF("ACadSharp writer could not be loaded");
 using Write=char*(*)(const char*,const char*,const char*,int,int,uint64_t);
 auto write=reinterpret_cast<Write>(dlsym(library,"cg_acadsharp_draft_write"));
 auto release=reinterpret_cast<void(*)(char*)>(dlsym(library,"cg_markup_free"));
 if(!write||!release)return e->NewStringUTF("ACadSharp writer exports unavailable");
 auto caller=e->GetObjectClass(receiver);
 if(!caller)return nullptr;
 fingerprintEnv=e;fingerprintClass=caller;
 char* error=write(source.c_str(),target.c_str(),data.data(),static_cast<int>(data.size()),color,static_cast<uint64_t>(handle));
 fingerprintEnv=nullptr;fingerprintClass=nullptr;e->DeleteLocalRef(caller);
 jstring result=e->NewStringUTF(error?error:"");
 if(error)release(error);
 return result;
}

