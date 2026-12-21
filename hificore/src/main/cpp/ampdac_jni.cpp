#include <jni.h>

#include <cstdint>
#include <mutex>

#include <sys/ioctl.h>
#include <android/log.h>

#include "ampdac.h"

namespace {

std::once_flag g_log_once;

void ampdac_log_line(const char *line) {
    __android_log_write(ANDROID_LOG_INFO, "ampdac", line != nullptr ? line : "");
}

void ensure_log() {
    std::call_once(g_log_once, [] { ampdac_set_log(ampdac_log_line); });
}

ampdac_session *session_of(jlong handle) {
    return reinterpret_cast<ampdac_session *>(static_cast<uintptr_t>(handle));
}

}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_open(JNIEnv *, jobject, jint fd) {
    ensure_log();
    ampdac_session *session = ampdac_open_fd(fd);
    return static_cast<jlong>(reinterpret_cast<uintptr_t>(session));
}

extern "C" JNIEXPORT jint JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_configurePcm(
        JNIEnv *, jobject, jlong handle, jint rate, jint channels, jint format, jfloat volume) {
    ampdac_pcm_config config{};
    config.sample_rate_hz = static_cast<uint32_t>(rate);
    config.channels = static_cast<uint8_t>(channels);
    config.format = static_cast<ampdac_pcm_format>(format);
    config.volume = volume;
    return static_cast<jint>(ampdac_configure_pcm(session_of(handle), &config));
}

extern "C" JNIEXPORT jint JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_start(JNIEnv *, jobject, jlong handle) {
    ampdac_session *session = session_of(handle);
    const ampdac_status status = ampdac_start(session);
    if (status == AMPDAC_OK) ampdac_set_write_wait_ms(session, 0);
    return static_cast<jint>(status);
}

extern "C" JNIEXPORT void JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_hold(JNIEnv *, jobject, jboolean hold) {
    ampdac_output_hold(hold == JNI_TRUE ? 1 : 0);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_write(
        JNIEnv *env, jobject, jlong handle, jobject buffer, jint position, jint length) {
    if (buffer == nullptr || length < 0 || position < 0) return AMPDAC_ERR_INVALID;
    void *base = env->GetDirectBufferAddress(buffer);
    if (base == nullptr) return AMPDAC_ERR_INVALID;
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    if (static_cast<jlong>(position) + length > capacity) return AMPDAC_ERR_INVALID;
    auto *bytes = static_cast<uint8_t *>(base) + position;
    return static_cast<jint>(ampdac_write(session_of(handle), bytes, static_cast<size_t>(length)));
}

extern "C" JNIEXPORT jint JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_drop(JNIEnv *, jobject, jlong handle) {
    return static_cast<jint>(ampdac_drop(session_of(handle)));
}

extern "C" JNIEXPORT void JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_setVolume(
        JNIEnv *, jobject, jlong handle, jfloat volume) {
    ampdac_set_volume(session_of(handle), volume);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_resetFd(JNIEnv *, jobject, jint fd) {
    // USBDEVFS_RESET is _IO('U', 20). Re-enumerates the device the fd owns.
    if (fd < 0) return -1;
    return ioctl(fd, 0x5514);
}

extern "C" JNIEXPORT void JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_close(JNIEnv *, jobject, jlong handle) {
    ampdac_session *session = session_of(handle);
    if (session != nullptr) ampdac_close(session);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_lastError(JNIEnv *env, jobject) {
    const char *error = ampdac_last_error();
    return env->NewStringUTF(error != nullptr ? error : "");
}
