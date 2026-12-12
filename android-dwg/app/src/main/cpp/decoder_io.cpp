// File capability bridge for Android's isolated UID decoder.
// Renderer calls in the main process keep the ordinary libc implementation.
#include <jni.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cerrno>
#include <cstdarg>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace {
JavaVM* vm = nullptr;
jclass files = nullptr;
jmethodID openMethod = nullptr, temporaryMethod = nullptr, alterMethod = nullptr;
struct Environment {
    JNIEnv* env = nullptr;
    bool attached = false;
    Environment() {
        if (!vm) return;
        if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
            attached = vm->AttachCurrentThread(&env, nullptr) == JNI_OK;
        }
    }
    ~Environment() { if (attached) vm->DetachCurrentThread(); }
};
bool ownProc(const char* path) {
    return !strcmp(path, "/proc/self/status") || !strcmp(path, "/proc/self/statm");
}
int result(JNIEnv* env, jint value) {
    if (env->ExceptionCheck()) { env->ExceptionClear(); errno = EACCES; return -1; }
    if (value < 0) { errno = -value; return -1; }
    return value;
}
int capabilityOpen(const char* path, int flags) {
    Environment scope;
    if (!scope.env) { errno = EIO; return -1; }
    auto name = scope.env->NewStringUTF(path);
    auto value = scope.env->CallStaticIntMethod(files, openMethod, name, flags);
    scope.env->DeleteLocalRef(name);
    return result(scope.env, value);
}
int capabilityAlter(const char* source, const char* destination) {
    Environment scope;
    if (!scope.env) { errno = EIO; return -1; }
    auto from = scope.env->NewStringUTF(source);
    auto to = destination ? scope.env->NewStringUTF(destination) : nullptr;
    auto value = scope.env->CallStaticIntMethod(files, alterMethod, from, to);
    scope.env->DeleteLocalRef(from);
    if (to) scope.env->DeleteLocalRef(to);
    return result(scope.env, value);
}
}
extern "C" JNIEXPORT void JNICALL Java_com_opencadcloud_bench_NativeEngine_installFileBroker(JNIEnv* env, jobject) {
    env->GetJavaVM(&vm);
    auto local = env->FindClass("com/opencadcloud/bench/DecodeFiles");
    if (!local) return;
    files = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    openMethod = env->GetStaticMethodID(files, "open", "(Ljava/lang/String;I)I");
    temporaryMethod = env->GetStaticMethodID(files, "temporary", "()I");
    alterMethod = env->GetStaticMethodID(files, "alter", "(Ljava/lang/String;Ljava/lang/String;)I");
}
extern "C" int __real_open(const char*, int, ...);
extern "C" FILE* __real_fopen(const char*, const char*);
extern "C" int __real_mkstemp(char*);
extern "C" int __real_unlink(const char*);
extern "C" int __real_remove(const char*);
extern "C" int __real_rename(const char*, const char*);
extern "C" int __real_stat(const char*, struct stat*);
extern "C" int __wrap_open(const char* path, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list args; va_start(args, flags); mode = va_arg(args, int); va_end(args); }
    if (!files || (ownProc(path) && (flags & O_ACCMODE) == O_RDONLY)) return __real_open(path, flags, mode);
    return capabilityOpen(path, flags);
}
extern "C" int __wrap_open64(const char* path, int flags, ...) {
    mode_t mode = 0;
    if (flags & O_CREAT) { va_list args; va_start(args, flags); mode = va_arg(args, int); va_end(args); }
    return __wrap_open(path, flags, mode);
}
extern "C" int __wrap___open_2(const char* path, int flags) { return __wrap_open(path, flags, 0); }
extern "C" int __wrap___open64_2(const char* path, int flags) { return __wrap_open(path, flags, 0); }
extern "C" FILE* __wrap_fopen(const char* path, const char* mode) {
    if (!files || ownProc(path)) return __real_fopen(path, mode);
    int flags = strchr(mode, '+') ? O_RDWR : (*mode == 'r' ? O_RDONLY : O_WRONLY);
    if (*mode == 'w') flags |= O_CREAT | O_TRUNC;
    if (*mode == 'a') flags |= O_CREAT | O_APPEND;
    int fd = capabilityOpen(path, flags);
    if (fd < 0) return nullptr;
    FILE* stream = fdopen(fd, mode);
    if (!stream) close(fd);
    return stream;
}
extern "C" FILE* __wrap_fopen64(const char* path, const char* mode) { return __wrap_fopen(path, mode); }
extern "C" int __wrap_mkstemp(char* path) {
    if (!files) return __real_mkstemp(path);
    Environment scope;
    if (!scope.env) { errno = EIO; return -1; }
    int fd = result(scope.env, scope.env->CallStaticIntMethod(files, temporaryMethod));
    // The broker already unlinked the temporary file; subsequent unlink is harmless.
    return fd;
}
extern "C" int __wrap_unlink(const char* path) { return files ? capabilityAlter(path, nullptr) : __real_unlink(path); }
extern "C" int __wrap_remove(const char* path) { return files ? capabilityAlter(path, nullptr) : __real_remove(path); }
extern "C" int __wrap_rename(const char* from, const char* to) { return files ? capabilityAlter(from, to) : __real_rename(from, to); }
extern "C" int __wrap_stat(const char* path, struct stat* data) {
    if (!files || ownProc(path)) return __real_stat(path, data);
    int fd = capabilityOpen(path, O_RDONLY);
    if (fd < 0) return -1;
    int value = fstat(fd, data); close(fd); return value;
}
extern "C" int __wrap_stat64(const char* path, struct stat64* data) {
    int fd = __wrap_open(path, O_RDONLY);
    if (fd < 0) return -1;
    int value = fstat64(fd, data); close(fd); return value;
}
