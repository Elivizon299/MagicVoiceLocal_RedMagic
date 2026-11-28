#include <jni.h>
#include <cstdint>
#include "rc1/magicvoice_c.h"

namespace {
mv_handle* handle(jlong value) {
    return reinterpret_cast<mv_handle*>(static_cast<std::uintptr_t>(value));
}

std::int16_t* samples(JNIEnv* env, jobject buffer, jint offset, jint frames) {
    if (!buffer || offset < 0 || frames < 0) return nullptr;
    auto* address = static_cast<std::int16_t*>(env->GetDirectBufferAddress(buffer));
    const auto capacity = env->GetDirectBufferCapacity(buffer);
    if (!address || capacity < 0 || reinterpret_cast<std::uintptr_t>(address) % 2 ||
        2 * (static_cast<jlong>(offset) + frames) > capacity)
        return nullptr;
    return address + offset;
}

jlong transfer(mv_status status, std::uint32_t frames) {
    return (static_cast<jlong>(status) << 32) | frames;
}
}

extern "C" {
JNIEXPORT jlong JNICALL Java_dev_magicvoice_local_NativeEngine_create(
        JNIEnv*, jclass, jint rate, jint millidb) {
    if ((rate != 16000 && rate != 48000) || millidb < 0 || millidb > 24000) return 0;
    const mv_config_v1 config{sizeof(mv_config_v1), MV_API_VERSION,
        static_cast<std::uint32_t>(rate), 1, 8192, 4096, 16384, 512,
        static_cast<std::uint32_t>(millidb), {0}};
    mv_handle* result = nullptr;
    if (mv_create(&config, &result) != MV_OK) return 0;
    return static_cast<jlong>(reinterpret_cast<std::uintptr_t>(result));
}
JNIEXPORT jint JNICALL Java_dev_magicvoice_local_NativeEngine_warmUp(JNIEnv*, jclass, jlong h) {
    return mv_warm_up(handle(h));
}
JNIEXPORT jint JNICALL Java_dev_magicvoice_local_NativeEngine_start(
        JNIEnv*, jclass, jlong h, jint effect, jint reserve) {
    return mv_start(handle(h), static_cast<std::uint32_t>(effect),
                    static_cast<std::uint32_t>(reserve));
}
JNIEXPORT jint JNICALL Java_dev_magicvoice_local_NativeEngine_setEffect(
        JNIEnv*, jclass, jlong h, jint effect) {
    return mv_set_effect(handle(h), static_cast<std::uint32_t>(effect));
}
JNIEXPORT jlong JNICALL Java_dev_magicvoice_local_NativeEngine_push(
        JNIEnv* env, jclass, jlong h, jobject b, jint offset, jint frames) {
    auto* pcm = samples(env, b, offset, frames);
    if (!pcm) return transfer(MV_INVALID_ARGUMENT, 0);
    std::uint32_t accepted = 0;
    const auto status = mv_push(handle(h), pcm, frames, &accepted);
    return transfer(status, accepted);
}
JNIEXPORT jint JNICALL Java_dev_magicvoice_local_NativeEngine_process(JNIEnv*, jclass, jlong h) {
    return mv_process(handle(h));
}
JNIEXPORT jlong JNICALL Java_dev_magicvoice_local_NativeEngine_processTap(
        JNIEnv* env, jclass, jlong h, jobject b, jint capacity) {
    auto* pcm = samples(env, b, 0, capacity);
    if (!pcm) return transfer(MV_INVALID_ARGUMENT, 0);
    std::uint32_t produced = 0;
    const auto status = mv_process_tap(handle(h), pcm, capacity, &produced);
    return transfer(status, produced);
}
JNIEXPORT jint JNICALL Java_dev_magicvoice_local_NativeEngine_disableMonitor(JNIEnv*, jclass, jlong h) {
    return mv_disable_monitor(handle(h));
}
JNIEXPORT jint JNICALL Java_dev_magicvoice_local_NativeEngine_finish(JNIEnv*, jclass, jlong h) {
    return mv_finish(handle(h));
}

JNIEXPORT jlong JNICALL Java_dev_magicvoice_local_NativeEngine_render(
        JNIEnv* env, jclass, jlong h, jobject b, jint frames) {
    auto* pcm = samples(env, b, 0, frames);
    if (!pcm) return transfer(MV_INVALID_ARGUMENT, 0);
    std::uint32_t delivered = 0;
    const auto status = mv_render(handle(h), pcm, frames, &delivered);
    return transfer(status, delivered);
}
JNIEXPORT jint JNICALL Java_dev_magicvoice_local_NativeEngine_stats(
        JNIEnv* env, jclass, jlong h, jlongArray output) {
    if (!output || env->GetArrayLength(output) < 4) return MV_INVALID_ARGUMENT;
    mv_stats_v1 s{};
    const auto status = mv_playout_stats(handle(h), &s);
    if (status == MV_OK) {
        const jlong values[]{static_cast<jlong>(s.underrun_frames),
            static_cast<jlong>(s.overflow_frames), static_cast<jlong>(s.stale_frames),
            static_cast<jlong>(s.preroll_frames)};
        env->SetLongArrayRegion(output, 0, 4, values);
    }
    return status;
}
JNIEXPORT void JNICALL Java_dev_magicvoice_local_NativeEngine_destroy(JNIEnv*, jclass, jlong h) {
    auto* value = handle(h);
    mv_stop(value);
    mv_destroy(value);
}
}
