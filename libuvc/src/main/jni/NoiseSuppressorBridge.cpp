#include <jni.h>
#include <cmath>
#include <cstdint>
#include "rnnoise.h"

namespace {
constexpr jint kRnnoiseFrameSize = 480;
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_de_tenkayro_usbcam_uvc_NativeNoiseSuppressor_create(JNIEnv*, jobject) {
    return reinterpret_cast<jlong>(rnnoise_create(nullptr));
}

JNIEXPORT void JNICALL
Java_de_tenkayro_usbcam_uvc_NativeNoiseSuppressor_destroy(JNIEnv*, jobject, jlong handle) {
    if (handle != 0) {
        rnnoise_destroy(reinterpret_cast<DenoiseState*>(handle));
    }
}

JNIEXPORT jfloat JNICALL
Java_de_tenkayro_usbcam_uvc_NativeNoiseSuppressor_processFrame(
    JNIEnv* env,
    jobject,
    jlong handle,
    jfloatArray frame,
    jint offset
) {
    if (handle == 0 || frame == nullptr || offset < 0) return 0.0f;
    const jsize len = env->GetArrayLength(frame);
    if (offset + kRnnoiseFrameSize > len) return 0.0f;

    float buf[kRnnoiseFrameSize];
    env->GetFloatArrayRegion(frame, offset, kRnnoiseFrameSize, buf);
    if (env->ExceptionCheck()) return 0.0f;

    // RNNoise processes samples directly in 16-bit signed PCM float scale (-32768..32767).
    const float vad = rnnoise_process_frame(reinterpret_cast<DenoiseState*>(handle), buf, buf);
    env->SetFloatArrayRegion(frame, offset, kRnnoiseFrameSize, buf);
    return vad;
}

}
