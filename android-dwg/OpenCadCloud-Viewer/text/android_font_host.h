#pragma once
#include <jni.h>
#include <unistd.h>
#include <algorithm>
#include <stdexcept>
#include "engine_host.h"
#include "text/outline_cache.h"
#include <unordered_map>
namespace {
class AndroidHost final : public CadEngineHost {
 OutlineCache outlines;
 bool overrides = true;
 bool cacheEnabled = false;
 bool readOutlines = false;
 std::unordered_map<std::string, std::string> fontFiles;

 // The outer cache is bound to verified DWG and glyph bytes. Distinguish
 // handle-based overrides, the registered style and exact placement inputs.
 std::string outlineKey(const std::string& text, const std::string& style, const char* encoding,
                        bool unicode, const char* handle, double wrap, double height) const {
  std::string key;
  auto field = [&](const std::string& value) {
   const uint64_t size = value.size();
   key.append(reinterpret_cast<const char*>(&size), sizeof(size));
   key.append(value);
  };
  field(text);
  field(style);
  field(encoding);
  field(handle);
  const auto registered = fontFiles.find(style);
  key.push_back(registered != fontFiles.end());
  if (registered != fontFiles.end()) field(registered->second);
  key.push_back(unicode);
  key.append(reinterpret_cast<const char*>(&wrap), sizeof(wrap));
  key.append(reinterpret_cast<const char*>(&height), sizeof(height));
  return key;
 }
 JNIEnv* env;
 jclass textClass=nullptr;
 jmethodID decodeMethod=nullptr,registerMethod=nullptr,clipMethod=nullptr,outlineMethod=nullptr;
 jstring decode(const std::string& raw,const char* encoding,bool unicode,const char* handle) {
  // Nonzero ASCII is identical in UTF-8 and JNI modified UTF-8. Preserve the
  // Kotlin decoder for overrides, embedded NULs, legacy pages and multibyte text.
  if (unicode && (!overrides || !*handle) &&
      std::all_of(raw.begin(), raw.end(), [](unsigned char c) { return c > 0 && c < 128; }))
   return env->NewStringUTF(raw.c_str());
  auto bytes=env->NewByteArray(raw.size());env->SetByteArrayRegion(bytes,0,raw.size(),(const jbyte*)raw.data());
  auto codepage=env->NewStringUTF(encoding);auto id=env->NewStringUTF(handle);
  auto result=(jstring)env->CallStaticObjectMethod(textClass,decodeMethod,bytes,codepage,(jboolean)unicode,id);
  env->DeleteLocalRef(bytes);env->DeleteLocalRef(codepage);env->DeleteLocalRef(id);return result;
 }
 public:
 bool hasTextOverrides() const override { return overrides; }
 unsigned outlineHits = 0;
 void openOutlines(const char* input, const char* output, bool read) {
  cacheEnabled = true;
  readOutlines = read;
  outlines.open(input, output);
 }
 void finishOutlines() { outlines.finish(); }
 explicit AndroidHost(JNIEnv* e):env(e){
  auto local=env->FindClass("com/opencadcloud/bench/NativeText");
  if(local){textClass=(jclass)env->NewGlobalRef(local);env->DeleteLocalRef(local);}
  if(textClass){
   decodeMethod=env->GetStaticMethodID(textClass,"decode","([BLjava/lang/String;ZLjava/lang/String;)Ljava/lang/String;");
   registerMethod=env->GetStaticMethodID(textClass,"registerStyle","(Ljava/lang/String;Ljava/lang/String;)V");
   clipMethod=env->GetStaticMethodID(textClass,"clip","(Ljava/lang/String;)[D");
   outlineMethod=env->GetStaticMethodID(textClass,"outline","(Ljava/lang/String;DLjava/lang/String;D)[F");
  }
  auto checkOverrides = textClass ? env->GetStaticMethodID(textClass,"hasTextOverrides","()Z") : nullptr;
  if (checkOverrides) overrides = env->CallStaticBooleanMethod(textClass,checkOverrides);
  if(!decodeMethod||!registerMethod||!clipMethod||!outlineMethod||!checkOverrides||env->ExceptionCheck()){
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
  if (cacheEnabled) fontFiles[name] = filename;
 }
 std::vector<double> clip(const std::string& handle) override {
  auto str=env->NewStringUTF(handle.c_str());
  auto data=(jdoubleArray)env->CallStaticObjectMethod(textClass,clipMethod,str);std::vector<double> result;
  if(env->ExceptionCheck())env->ExceptionClear();else if(data){result.resize(env->GetArrayLength(data));env->GetDoubleArrayRegion(data,0,result.size(),result.data());}
  if(data)env->DeleteLocalRef(data);env->DeleteLocalRef(str);return result;
 }
 std::vector<float> outline(const std::string& text,const std::string& style,const char* encoding,
   bool unicode,const char* handle,double wrap,double height) override {
  std::string key;
  if (cacheEnabled) {
   key = outlineKey(text, style, encoding, unicode, handle, wrap, height);
   std::vector<float> cached;
   if (readOutlines && outlines.lookup(key, cached)) {
    ++outlineHits;
    return cached;
   }
  }
  auto str=decode(text,encoding,unicode,handle),font=decode(style,encoding,unicode,"");
  auto data=(jfloatArray)env->CallStaticObjectMethod(textClass,outlineMethod,str,wrap,font,height);
  env->DeleteLocalRef(font);env->DeleteLocalRef(str);
  if(env->ExceptionCheck()){env->ExceptionClear();if(data)env->DeleteLocalRef(data);throw std::runtime_error("Android text outline failed");}
  std::vector<float> result;
  if (data) {
   result.resize(env->GetArrayLength(data));
   env->GetFloatArrayRegion(data, 0, result.size(), result.data());
   env->DeleteLocalRef(data);
   if (cacheEnabled && !env->ExceptionCheck()) outlines.remember(key, result);
  }
  return result;
 }
};
}
