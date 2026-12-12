#pragma once
#include <jni.h>
#include <unistd.h>
#include <algorithm>
#include <stdexcept>
#include "engine_host.h"
namespace {
class AndroidHost final : public CadEngineHost {
 JNIEnv* env;
 jclass textClass=nullptr;
 jmethodID decodeMethod=nullptr,registerMethod=nullptr,clipMethod=nullptr,outlineMethod=nullptr;
 jstring decode(const std::string& raw,const char* encoding,bool unicode,const char* handle) {
  auto bytes=env->NewByteArray(raw.size());env->SetByteArrayRegion(bytes,0,raw.size(),(const jbyte*)raw.data());
  auto codepage=env->NewStringUTF(encoding);auto id=env->NewStringUTF(handle);
  auto result=(jstring)env->CallStaticObjectMethod(textClass,decodeMethod,bytes,codepage,(jboolean)unicode,id);
  env->DeleteLocalRef(bytes);env->DeleteLocalRef(codepage);env->DeleteLocalRef(id);return result;
 }
 public:
 explicit AndroidHost(JNIEnv* e):env(e){
  auto local=env->FindClass("com/opencadcloud/bench/NativeText");
  if(local){textClass=(jclass)env->NewGlobalRef(local);env->DeleteLocalRef(local);}
  if(textClass){
   decodeMethod=env->GetStaticMethodID(textClass,"decode","([BLjava/lang/String;ZLjava/lang/String;)Ljava/lang/String;");
   registerMethod=env->GetStaticMethodID(textClass,"registerStyle","(Ljava/lang/String;Ljava/lang/String;)V");
   clipMethod=env->GetStaticMethodID(textClass,"clip","(Ljava/lang/String;)[D");
   outlineMethod=env->GetStaticMethodID(textClass,"outline","(Ljava/lang/String;DLjava/lang/String;D)[F");
  }
  if(!decodeMethod||!registerMethod||!clipMethod||!outlineMethod){
   if(env->ExceptionCheck())env->ExceptionClear();
   if(textClass)env->DeleteGlobalRef(textClass);
   throw std::runtime_error("Android CAD font bridge unavailable");
  }
 }
 ~AndroidHost() override {env->DeleteGlobalRef(textClass);}
 size_t templateCacheBytes(size_t fallback) override {
  const long pages=sysconf(_SC_PHYS_PAGES),page=sysconf(_SC_PAGESIZE);
  if(pages<=0||page<=0)return fallback;
  return std::clamp<size_t>((uint64_t(pages)*uint64_t(page)/32/1048576)*1048576,8*1048576,128*1048576);
 }
 void registerTextStyle(const std::string& name,const std::string& filename) override {
  auto n=decode(name,"UTF-8",true,""),f=decode(filename,"UTF-8",true,"");
  env->CallStaticVoidMethod(textClass,registerMethod,n,f);env->DeleteLocalRef(n);env->DeleteLocalRef(f);
  if(env->ExceptionCheck()){env->ExceptionClear();throw std::runtime_error("Android CAD font registration failed");}
 }
 std::vector<double> clip(const std::string& handle) override {
  auto str=env->NewStringUTF(handle.c_str());
  auto data=(jdoubleArray)env->CallStaticObjectMethod(textClass,clipMethod,str);std::vector<double> result;
  if(env->ExceptionCheck())env->ExceptionClear();else if(data){result.resize(env->GetArrayLength(data));env->GetDoubleArrayRegion(data,0,result.size(),result.data());}
  if(data)env->DeleteLocalRef(data);env->DeleteLocalRef(str);return result;
 }
 std::vector<float> outline(const std::string& text,const std::string& style,const char* encoding,
   bool unicode,const char* handle,double wrap,double height) override {
  auto str=decode(text,encoding,unicode,handle),font=decode(style,encoding,unicode,"");
  auto data=(jfloatArray)env->CallStaticObjectMethod(textClass,outlineMethod,str,wrap,font,height);
  env->DeleteLocalRef(font);env->DeleteLocalRef(str);
  if(env->ExceptionCheck()){env->ExceptionClear();if(data)env->DeleteLocalRef(data);throw std::runtime_error("Android text outline failed");}
  std::vector<float> result;if(data){result.resize(env->GetArrayLength(data));env->GetFloatArrayRegion(data,0,result.size(),result.data());env->DeleteLocalRef(data);}return result;
 }
};
}
