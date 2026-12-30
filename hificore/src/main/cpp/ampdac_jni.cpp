#include <jni.h>

#include <cstdint>
#include <cstdio>
#include <mutex>

#include <sys/ioctl.h>
#include <android/log.h>

#include "ampdac.h"

namespace {

std::once_flag g_log_once;
JavaVM *g_vm = nullptr;
jobject g_sink = nullptr;
jmethodID g_line = nullptr;
std::mutex g_sink_mu;

void ampdac_log_line(const char *line) {
    const char *text = line != nullptr ? line : "";
    __android_log_write(ANDROID_LOG_INFO, "ampdac", text);
    JavaVM *vm = g_vm;
    if (vm == nullptr) return;
    JNIEnv *env = nullptr;
    bool attached = false;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (vm->AttachCurrentThread(&env, nullptr) != 0) return;
        attached = true;
    }
    {
        std::lock_guard<std::mutex> lock(g_sink_mu);
        if (g_sink != nullptr && g_line != nullptr && env != nullptr) {
            jstring message = env->NewStringUTF(text);
            env->CallVoidMethod(g_sink, g_line, message);
            env->DeleteLocalRef(message);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
    }
    if (attached) vm->DetachCurrentThread();
}

void ensure_log() {
    std::call_once(g_log_once, [] { ampdac_set_log(ampdac_log_line); });
}

ampdac_session *session_of(jlong handle) {
    return reinterpret_cast<ampdac_session *>(static_cast<uintptr_t>(handle));
}

void set_java_vm(JavaVM *vm) {
    g_vm = vm;
}

void set_log_sink(JNIEnv *env, jobject sink) {
    ensure_log();
    std::lock_guard<std::mutex> lock(g_sink_mu);
    if (g_sink != nullptr) {
        env->DeleteGlobalRef(g_sink);
        g_sink = nullptr;
        g_line = nullptr;
    }
    if (sink == nullptr) return;
    g_sink = env->NewGlobalRef(sink);
    jclass cls = env->GetObjectClass(sink);
    g_line = env->GetMethodID(cls, "line", "(Ljava/lang/String;)V");
    if (g_line == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        env->DeleteGlobalRef(g_sink);
        g_sink = nullptr;
    }
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    set_java_vm(vm);
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_setLogSink(
        JNIEnv *env, jobject, jobject sink) {
    set_log_sink(env, sink);
}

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
    const auto status = ampdac_configure_pcm_ex(session_of(handle), &config, AMPDAC_PCM_STRICT);
    if (status == AMPDAC_OK) ampdac_log_line("PCM policy: strict, unity gain");
    return static_cast<jint>(status);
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

extern "C" JNIEXPORT jint JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_pollDrain(JNIEnv *, jobject, jlong handle) {
    return ampdac_poll_drain(session_of(handle));
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_pendingFrames(JNIEnv *, jobject, jlong handle) {
    auto *session = session_of(handle);
    ampdac_integrity_stats stats{};
    ampdac_negotiated format{};
    if (ampdac_get_integrity(session, &stats) != AMPDAC_OK ||
        ampdac_negotiated_format(session, &format) != AMPDAC_OK ||
        !format.channels || !format.subslot_bytes) return 0;
    // A 24-bit source can occupy either six or eight wire bytes per frame.
    return static_cast<jlong>(stats.pending_wire_bytes / (format.channels * format.subslot_bytes));
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_diagnostics(JNIEnv *env, jobject, jlong handle) {
    auto *session = session_of(handle);
    ampdac_stream_stats stats{};
    ampdac_integrity_stats usb{};
    if (ampdac_get_stats(session, &stats) != AMPDAC_OK ||
        ampdac_get_integrity(session, &usb) != AMPDAC_OK) return nullptr;
    char line[384];
    std::snprintf(line, sizeof line,
        "ring=%u/%uB pending=%lluB feedback=%.2fHz underruns=%llu missingFrames=%llu "
        "packetErrors=%llu transferErrors=%llu heldFrames=%llu dropped=%lluB",
        stats.ring_bytes, stats.ring_capacity, (unsigned long long)usb.pending_wire_bytes,
        stats.feedback_q16_16 * (8000.0 / 65536.0),
        (unsigned long long)stats.underrun_count, (unsigned long long)usb.underrun_frames,
        (unsigned long long)usb.packet_errors, (unsigned long long)usb.transfer_errors,
        (unsigned long long)usb.held_frames, (unsigned long long)usb.discarded_wire_bytes);
    return env->NewStringUTF(line);
}

extern "C" JNIEXPORT void JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_setVolume(
        JNIEnv *, jobject, jlong handle, jfloat volume) {
    ampdac_set_volume(session_of(handle), volume);
}

extern "C" JNIEXPORT void JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_setFeatureVolume(
        JNIEnv *, jobject, jlong handle, jfloat position) {
    ampdac_set_feature_volume(session_of(handle), position);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_hostOwnsVolume(
        JNIEnv *, jobject, jlong handle) {
    return ampdac_host_owns_volume(session_of(handle)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jfloat JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_featureSafePosition(
        JNIEnv *, jobject, jlong handle) {
    return ampdac_feature_safe_position(session_of(handle));
}

extern "C" JNIEXPORT jboolean JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_featureNeedsAlign(
        JNIEnv *, jobject, jlong handle) {
    return ampdac_feature_needs_align(session_of(handle)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jfloat JNICALL
Java_org_nift4_gramophone_hificore_AmpdacNative_featurePosition(
        JNIEnv *, jobject, jlong handle) {
    return ampdac_feature_position(session_of(handle));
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
