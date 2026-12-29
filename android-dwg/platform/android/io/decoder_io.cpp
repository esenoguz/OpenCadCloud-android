// File capability bridge for Android's isolated UID decoder.
// Renderer calls in the main process keep the ordinary libc implementation.
#include <jni.h>
#include <atomic>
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
#ifdef OCC_TRACK_STORAGE
// One job per isolated process. A stream may flush on a tile worker or only
// during close, well before the caller observes the generic stream failure.
std::atomic<bool> storageFull{false};
void recordWriteError() {
    if (files && (errno == ENOSPC || errno == EDQUOT))
        storageFull.store(true, std::memory_order_relaxed);
}

#endif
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
int pathAllocationFailed(JNIEnv* env) {
    // The libc caller consumes errno and may continue on the same JNI thread.
    if (env->ExceptionCheck()) env->ExceptionClear();
    errno = ENOMEM;
    return -1;
}
int capabilityOpen(const char* path, int flags) {
    Environment scope;
    if (!scope.env) { errno = EIO; return -1; }
    auto name = scope.env->NewStringUTF(path);
    if (!name) return pathAllocationFailed(scope.env);
    auto value = scope.env->CallStaticIntMethod(files, openMethod, name, flags);
    scope.env->DeleteLocalRef(name);
    return result(scope.env, value);
}
int capabilityAlter(const char* source, const char* destination) {
    Environment scope;
    if (!scope.env) { errno = EIO; return -1; }
    auto from = scope.env->NewStringUTF(source);
    if (!from) return pathAllocationFailed(scope.env);
    auto to = destination ? scope.env->NewStringUTF(destination) : nullptr;
    if (destination && !to) {
        scope.env->DeleteLocalRef(from);
        return pathAllocationFailed(scope.env);
    }
    auto value = scope.env->CallStaticIntMethod(files, alterMethod, from, to);
    scope.env->DeleteLocalRef(from);
    if (to) scope.env->DeleteLocalRef(to);
    return result(scope.env, value);
}
}
extern "C" JNIEXPORT void JNICALL Java_com_opencadcloud_bench_NativeEngine_installFileBroker(JNIEnv* env, jobject) {
#ifdef OCC_TRACK_STORAGE
    storageFull.store(false, std::memory_order_relaxed);
#endif
    if (files) return;
    if (env->GetJavaVM(&vm) != JNI_OK) {
        if (env->ExceptionCheck()) return;
        if (auto error = env->FindClass("java/lang/IllegalStateException"))
            env->ThrowNew(error, "Cannot initialize decoder file broker");
        return;
    }
    auto local = env->FindClass("com/opencadcloud/bench/DecodeFiles");
    if (!local) return;
    // Publish the broker only after all lookups succeed. JNI releases the
    // local class reference on return and propagates any lookup exception.
    openMethod = env->GetStaticMethodID(local, "open", "(Ljava/lang/String;I)I");
    if (!openMethod) return;
    temporaryMethod = env->GetStaticMethodID(local, "temporary", "()I");
    if (!temporaryMethod) return;
    alterMethod = env->GetStaticMethodID(local, "alter", "(Ljava/lang/String;Ljava/lang/String;)I");
    if (!alterMethod) return;
    files = static_cast<jclass>(env->NewGlobalRef(local));
    if (!files && !env->ExceptionCheck()) {
        if (auto error = env->FindClass("java/lang/OutOfMemoryError"))
            env->ThrowNew(error, "Cannot retain decoder file broker");
    }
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
#include <sys/syscall.h>

// Android API 26 also supports kernels with memfd_create. Fail closed if
// unavailable rather than creating a disk file in a volatile session.
extern "C" JNIEXPORT jint JNICALL
Java_com_opencadcloud_bench_NativeEngine_memoryFile(JNIEnv*, jobject) {
    return static_cast<jint>(syscall(SYS_memfd_create, "occ-scene", 3U /* MFD_CLOEXEC | MFD_ALLOW_SEALING */));
}

// Limit the untrusted writer before passing it the descriptor. The foreground
// process adds the write seal only after accepting the rendered scene.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_NativeEngine_limitModelPacket(JNIEnv*, jobject, jint fd, jint bytes) {
    return bytes > 32 && bytes <= 4 * 1024 * 1024 + 32 &&
           ftruncate(fd, bytes) == 0 &&
           fcntl(fd, F_ADD_SEALS, F_SEAL_GROW | F_SEAL_SHRINK) == 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_NativeEngine_sealMemory(JNIEnv*, jobject, jint fd) {
    return fcntl(fd, F_ADD_SEALS, F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_WRITE | F_SEAL_SEAL) == 0;
}

#ifdef OCC_TRACK_STORAGE
extern "C" JNIEXPORT jboolean JNICALL
Java_com_opencadcloud_bench_NativeEngine_storageFull(JNIEnv*, jobject) {
    return storageFull.load(std::memory_order_relaxed);
}

extern "C" size_t __real_fwrite(const void*, size_t, size_t, FILE*);
extern "C" int __real_fflush(FILE*);
extern "C" int __real_fclose(FILE*);
extern "C" int __real_ftruncate(int, off_t);
extern "C" int __real_fallocate(int, int, off_t, off_t);
extern "C" int __wrap_fallocate(int fd, int mode, off_t offset, off_t length) {
    const int value = __real_fallocate(fd, mode, offset, length);
    if (value) recordWriteError();
    return value;
}
extern "C" size_t __wrap_fwrite(const void* data, size_t size, size_t count, FILE* stream) {
    const auto done = __real_fwrite(data, size, count, stream);
    if (size && done < count) recordWriteError();
    return done;
}
extern "C" int __wrap_fflush(FILE* stream) {
    const int value = __real_fflush(stream);
    if (value) recordWriteError();
    return value;
}
extern "C" int __wrap_fclose(FILE* stream) {
    const int value = __real_fclose(stream);
    if (value) recordWriteError();
    return value;
}
extern "C" int __wrap_ftruncate(int fd, off_t length) {
    const int value = __real_ftruncate(fd, length);
    if (value) recordWriteError();
    return value;
}
#endif
