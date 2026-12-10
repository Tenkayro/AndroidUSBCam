// USBCam bridge for the libuvc and Android USB implementation inherited from
// UVCCamera (Copyright 2014-2017 saki, Apache-2.0) and AndroidUSBCamera.
#include <jni.h>
#include <android/native_window_jni.h>
#include <unistd.h>
#include <algorithm>
#include <vector>

#include "libuvc/libuvc.h"
extern "C" {
#include "libuvc/libuvc_internal.h"
uvc_error_t usbcam_prepare_probe(uvc_device_handle_t*, uint8_t, uvc_stream_ctrl_t*);
uvc_error_t usbcam_negotiate(uvc_device_handle_t*, uvc_stream_ctrl_t*);
}

namespace {
struct Camera {
    uvc_context_t* context = nullptr;
    uvc_device_t* device = nullptr;
    uvc_device_handle_t* handle = nullptr;
    uvc_stream_handle_t* stream = nullptr;
    ANativeWindow* window = nullptr;
    uvc_frame_t* rgba = nullptr;
    int fd = -1;
    unsigned width = 0, height = 0;

    void stop() {
        if (stream) uvc_stream_close(stream);
        stream = nullptr;
        if (window) ANativeWindow_release(window);
        window = nullptr;
        if (rgba) uvc_free_frame(rgba);
        rgba = nullptr;
    }

    ~Camera() {
        stop();
        if (handle) uvc_close(handle);
        if (device) uvc_unref_device(device);
        if (context) uvc_exit(context);
        if (fd >= 0) close(fd);
    }
};

Camera* camera(jlong address) { return reinterpret_cast<Camera*>(address); }

void frameReady(uvc_frame_t* frame, void* context) {
    auto& cam = *static_cast<Camera*>(context);
    if (!frame->data || !frame->actual_bytes || frame->width != cam.width ||
        frame->height != cam.height) return;
    if (frame->frame_format == UVC_FRAME_FORMAT_YUYV &&
        frame->actual_bytes < cam.width * cam.height * 2u) return;
    const auto result = frame->frame_format == UVC_FRAME_FORMAT_MJPEG
        ? uvc_mjpeg2rgbx(frame, cam.rgba) : uvc_any2rgbx(frame, cam.rgba);
    if (result != UVC_SUCCESS) return;

    ANativeWindow_Buffer dst{};
    if (ANativeWindow_lock(cam.window, &dst, nullptr) != 0) return;
    if (dst.width == static_cast<int>(cam.width) && dst.height == static_cast<int>(cam.height)) {
        auto* output = static_cast<uint8_t*>(dst.bits);
        const auto* input = static_cast<const uint8_t*>(cam.rgba->data);
        for (unsigned y = 0; y < cam.height; ++y) {
            memcpy(output + y * dst.stride * 4u, input + y * cam.rgba->step, cam.width * 4u);
        }
    }
    ANativeWindow_unlockAndPost(cam.window);
}

bool intervalMatches(uint32_t actual, uint32_t requested) {
    const uint32_t diff = actual > requested ? actual - requested : requested - actual;
    return diff <= requested / 20u + 10u;
}

jintArray array(JNIEnv* env, const std::vector<jint>& values) {
    auto result = env->NewIntArray(static_cast<jsize>(values.size()));
    if (result && !values.empty()) {
        env->SetIntArrayRegion(result, 0, static_cast<jsize>(values.size()), values.data());
    }
    return result;
}

bool supportsControl(uvc_device_handle_t* handle, jint id) {
    const auto* terminal = uvc_get_input_terminals(handle);
    const auto* unit = uvc_get_processing_units(handle);
    switch (id) {
        case 0: return terminal && (terminal->bmControls & (1u << 17));
        case 1: return terminal && (terminal->bmControls & (1u << 5));
        case 2: return terminal && (terminal->bmControls & (1u << 1));
        case 3: return terminal && (terminal->bmControls & (1u << 2));
        case 4: return terminal && (terminal->bmControls & (1u << 3));
        case 5: return unit && (unit->bmControls & (1u << 0));
        case 6: return unit && (unit->bmControls & (1u << 1));
        case 7: return unit && (unit->bmControls & (1u << 3));
        case 8: return unit && (unit->bmControls & (1u << 12));
        case 9: return unit && (unit->bmControls & (1u << 6));
        default: return false;
    }
}

template <typename T>
jintArray readControl(JNIEnv* env, uvc_device_handle_t* handle,
    uvc_error_t (*get)(uvc_device_handle_t*, T*, uvc_req_code), int kind = 0) {
    T current{}, min{}, max{}, step{1}, def{};
    if (get(handle, &current, UVC_GET_CUR) != UVC_SUCCESS) return nullptr;
    if (kind == 1) {
        if (get(handle, &def, UVC_GET_DEF) != UVC_SUCCESS || (def != 0 && def != 1)) def = current;
        return array(env, {0, 1, 1, current, def});
    }
    if (kind == 2) {
        T modes{};
        if (get(handle, &modes, UVC_GET_RES) != UVC_SUCCESS) return nullptr;
        if (get(handle, &def, UVC_GET_DEF) != UVC_SUCCESS || (def & modes) == 0) def = current;
        return array(env, {0, modes, 0, current, def});
    }
    if (get(handle, &min, UVC_GET_MIN) != UVC_SUCCESS ||
        get(handle, &max, UVC_GET_MAX) != UVC_SUCCESS || min >= max) return nullptr;
    if (get(handle, &step, UVC_GET_RES) != UVC_SUCCESS || step <= 0) step = 1;
    if (get(handle, &def, UVC_GET_DEF) != UVC_SUCCESS || def < min || def > max) def = current;
    return array(env, {min, max, step, current, def});
}
}

#define USBCAM_JNI(name) Java_de_tenkayro_usbcam_uvc_NativeCamera_##name

extern "C" JNIEXPORT jlong JNICALL USBCAM_JNI(connect)(
    JNIEnv*, jobject, jint fd, jint vid, jint pid, jint bus, jint address) {
    auto* cam = new Camera();
    cam->fd = dup(fd);
    if (cam->fd < 0 || uvc_init2(&cam->context, nullptr, "/dev/bus/usb") != UVC_SUCCESS ||
        uvc_get_device_with_fd(cam->context, &cam->device, vid, pid, nullptr,
            cam->fd, bus, address) != UVC_SUCCESS ||
        uvc_open(cam->device, &cam->handle) != UVC_SUCCESS) {
        delete cam;
        return 0;
    }
    return reinterpret_cast<jlong>(cam);
}

extern "C" JNIEXPORT void JNICALL USBCAM_JNI(disconnect)(JNIEnv*, jobject, jlong address) {
    delete camera(address);
}

extern "C" JNIEXPORT jintArray JNICALL USBCAM_JNI(descriptors)(JNIEnv* env, jobject, jlong address) {
    auto* handle = camera(address)->handle;
    std::vector<jint> raw;
    std::vector<jint> probed;
    for (auto* stream = handle->info->stream_ifs; stream; stream = stream->next) {
        const bool claimed = uvc_claim_if(handle, stream->bInterfaceNumber) == UVC_SUCCESS;
        uvc_stream_ctrl_t base{};
        const bool prepared = claimed &&
            usbcam_prepare_probe(handle, stream->bInterfaceNumber, &base) == UVC_SUCCESS;

        for (auto* format = stream->format_descs; format; format = format->next) {
            const bool mjpeg = format->bDescriptorSubtype == UVC_VS_FORMAT_MJPEG;
            if (!mjpeg && (format->bDescriptorSubtype != UVC_VS_FORMAT_UNCOMPRESSED ||
                memcmp(format->guidFormat, "YUY2", 4) != 0)) continue;
            for (auto* frame = format->frame_descs; frame; frame = frame->next) {
                if (!frame->wWidth || !frame->wHeight || frame->wWidth > 4096 ||
                    frame->wHeight > 4096 || (!mjpeg && (frame->wWidth % 2))) continue;
                if (!mjpeg && static_cast<size_t>(frame->wWidth) * frame->wHeight * 2u > LIBUVC_XFER_BUF_SIZE) {
                    continue;
                }

                std::vector<uint32_t> frameIntervals;
                auto addInterval = [&](uint32_t interval) {
                    if (interval >= 40000 && interval <= 10000000 &&
                        std::find(frameIntervals.begin(), frameIntervals.end(), interval) == frameIntervals.end()) {
                        frameIntervals.push_back(interval);
                    }
                };
                if (frame->intervals) {
                    for (auto* it = frame->intervals; *it; ++it) addInterval(*it);
                } else {
                    const auto min = frame->dwMinFrameInterval;
                    const auto max = frame->dwMaxFrameInterval;
                    const auto step = frame->dwFrameIntervalStep;
                    if (!min || max < min) continue;
                    auto nearest = [&](uint32_t requested) {
                        const auto value = std::clamp(requested, min, max);
                        return step ? min + (value - min) / step * step : value;
                    };
                    addInterval(min);
                    addInterval(nearest(max));
                    addInterval(nearest(frame->dwDefaultFrameInterval));
                    for (auto fps : {5u, 10u, 15u, 20u, 24u, 25u, 30u, 50u, 60u, 120u}) {
                        const auto interval = 10000000u / fps;
                        if (interval >= min && interval <= max) addInterval(nearest(interval));
                    }
                }
                if (frameIntervals.empty()) continue;

                auto appendTo = [&](std::vector<jint>& dst, uint32_t interval) {
                    dst.insert(dst.end(), {stream->bInterfaceNumber, format->bFormatIndex,
                        frame->bFrameIndex, mjpeg ? 1 : 0, frame->wWidth, frame->wHeight,
                        static_cast<jint>(interval)});
                };
                for (auto interval : frameIntervals) appendTo(raw, interval);

                if (!prepared) continue;
                auto probeFrame = [&](uint32_t requestedInterval, uvc_stream_ctrl_t& out) -> bool {
                    out = base;
                    out.bmHint = 1;
                    out.bInterfaceNumber = stream->bInterfaceNumber;
                    out.bFormatIndex = format->bFormatIndex;
                    out.bFrameIndex = frame->bFrameIndex;
                    out.dwFrameInterval = requestedInterval;
                    if (uvc_probe_stream_ctrl(handle, &out) != UVC_SUCCESS) return false;
                    return out.bInterfaceNumber == stream->bInterfaceNumber &&
                        out.bFormatIndex == format->bFormatIndex &&
                        out.bFrameIndex == frame->bFrameIndex &&
                        out.dwMaxVideoFrameSize > 0 &&
                        out.dwMaxVideoFrameSize <= LIBUVC_XFER_BUF_SIZE &&
                        out.dwMaxPayloadTransferSize > 0;
                };

                const auto [minIt, maxIt] = std::minmax_element(frameIntervals.begin(), frameIntervals.end());
                const uint32_t minInterval = *minIt;
                const uint32_t maxInterval = *maxIt;
                uvc_stream_ctrl_t ctrl{};
                bool probedMin = true;
                bool accepted = probeFrame(minInterval, ctrl);
                if (!accepted && maxInterval != minInterval) {
                    probedMin = false;
                    accepted = probeFrame(maxInterval, ctrl);
                }
                if (!accepted) continue;

                uint32_t minAcceptedInterval = minInterval;
                if (probedMin && ctrl.dwFrameInterval > minInterval &&
                    !intervalMatches(ctrl.dwFrameInterval, minInterval)) {
                    minAcceptedInterval = ctrl.dwFrameInterval;
                }
                size_t added = 0;
                for (auto interval : frameIntervals) {
                    if (interval + interval / 20u + 10u >= minAcceptedInterval) {
                        appendTo(probed, interval);
                        ++added;
                    }
                }
                if (added == 0 && ctrl.dwFrameInterval >= 40000 && ctrl.dwFrameInterval <= 10000000) {
                    appendTo(probed, ctrl.dwFrameInterval);
                }
            }
        }
        if (claimed) uvc_release_if(handle, stream->bInterfaceNumber);
    }
    return array(env, !probed.empty() ? probed : raw);
}

extern "C" JNIEXPORT jint JNICALL USBCAM_JNI(begin)(
    JNIEnv* env, jobject, jlong address, jobject surface, jint interfaceId,
    jint format, jint frame, jint width, jint height, jint interval) {
    auto& cam = *camera(address);
    cam.stop();
    uvc_stream_ctrl_t ctrl{};
    ctrl.bInterfaceNumber = interfaceId;
    ctrl.bFormatIndex = format;
    ctrl.bFrameIndex = frame;
    ctrl.dwFrameInterval = interval;
    auto result = usbcam_negotiate(cam.handle, &ctrl);
    if (result != UVC_SUCCESS) return result;
    if (ctrl.bInterfaceNumber != interfaceId || ctrl.bFormatIndex != format || ctrl.bFrameIndex != frame ||
        !intervalMatches(ctrl.dwFrameInterval, static_cast<uint32_t>(interval))) {
        uvc_release_if(cam.handle, interfaceId);
        return UVC_ERROR_INVALID_MODE;
    }
    cam.window = ANativeWindow_fromSurface(env, surface);
    cam.rgba = uvc_allocate_frame(static_cast<size_t>(width) * height * 4);
    cam.width = width;
    cam.height = height;
    if (!cam.window || !cam.rgba ||
        ANativeWindow_setBuffersGeometry(cam.window, width, height, WINDOW_FORMAT_RGBA_8888) != 0) {
        cam.stop();
        uvc_release_if(cam.handle, interfaceId);
        return UVC_ERROR_OTHER;
    }
    result = uvc_stream_open_ctrl(cam.handle, &cam.stream, &ctrl);
    if (result == UVC_SUCCESS) result = uvc_stream_start(cam.stream, frameReady, &cam, 0);
    if (result != UVC_SUCCESS) {
        if (!cam.stream) uvc_release_if(cam.handle, interfaceId);
        cam.stop();
    }
    return result;
}

extern "C" JNIEXPORT void JNICALL USBCAM_JNI(end)(JNIEnv*, jobject, jlong address) {
    camera(address)->stop();
}

extern "C" JNIEXPORT jintArray JNICALL USBCAM_JNI(control)(
    JNIEnv* env, jobject, jlong address, jint id) {
    auto* handle = camera(address)->handle;
    if (!supportsControl(handle, id)) return nullptr;
    switch (id) {
        case 0: return readControl(env, handle, uvc_get_focus_auto, 1);
        case 1: return readControl(env, handle, uvc_get_focus_abs);
        case 2: return readControl(env, handle, uvc_get_ae_mode, 2);
        case 3: return readControl(env, handle, uvc_get_ae_priority, 1);
        case 4: return readControl(env, handle, uvc_get_exposure_abs);
        case 5: return readControl(env, handle, uvc_get_brightness);
        case 6: return readControl(env, handle, uvc_get_contrast);
        case 7: return readControl(env, handle, uvc_get_saturation);
        case 8: return readControl(env, handle, uvc_get_white_balance_temperature_auto, 1);
        case 9: return readControl(env, handle, uvc_get_white_balance_temperature);
        default: return nullptr;
    }
}

extern "C" JNIEXPORT jint JNICALL USBCAM_JNI(writeControl)(
    JNIEnv*, jobject, jlong address, jint id, jint value) {
    auto* handle = camera(address)->handle;
    if (!supportsControl(handle, id)) return UVC_ERROR_NOT_SUPPORTED;
    switch (id) {
        case 0: return uvc_set_focus_auto(handle, value);
        case 1: return uvc_set_focus_abs(handle, value);
        case 2: return uvc_set_ae_mode(handle, value);
        case 3: return uvc_set_ae_priority(handle, value);
        case 4: return uvc_set_exposure_abs(handle, value);
        case 5: return uvc_set_brightness(handle, value);
        case 6: return uvc_set_contrast(handle, value);
        case 7: return uvc_set_saturation(handle, value);
        case 8: return uvc_set_white_balance_temperature_auto(handle, value);
        case 9: return uvc_set_white_balance_temperature(handle, value);
        default: return UVC_ERROR_INVALID_PARAM;
    }
}
