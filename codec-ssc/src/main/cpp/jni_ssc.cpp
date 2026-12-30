#include <jni.h>

#include "port_api.h"
#include "ssc_codec_state.h"
#include "ssc_interface.h"

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_ssc_SscNative_nativeSetUhq(JNIEnv*, jclass,
                                                                    jboolean preferred) {
    ssc::set_uhq_preferred(preferred);
    port::info("uhq_preferred", preferred, 0);
}

extern "C" __attribute__((visibility("default"), used)) JNIEXPORT void JNICALL
Java_io_github_wxxsfxyzm_codecinjector_ssc_SscNative_nativeSetQualityMode(JNIEnv*, jclass,
                                                                           jint mode) {
    ssc::set_quality_mode(static_cast<uint32_t>(mode));
    port::info("quality_mode", mode, 0);
}

// 与 SscNative.nativeGetStats 的字段顺序一致，保留 64 位会话计数。
extern "C" __attribute__((visibility("default"), used)) JNIEXPORT jlongArray JNICALL
Java_io_github_wxxsfxyzm_codecinjector_ssc_SscNative_nativeGetStats(JNIEnv* env, jclass) {
    const auto s = ssc::encoder_stats();
    const jlong values[] = {s.active, s.rate, s.bitrate, s.mtu, s.edr, s.three_mbps,
                            ssc::get_quality_mode(), ssc::get_uhq_preferred(),
                            s.frames, s.packets, s.dolby};
    constexpr jsize count = sizeof(values) / sizeof(values[0]);
    jlongArray result = env->NewLongArray(count);
    if (result) env->SetLongArrayRegion(result, 0, count, values);
    return result;
}
