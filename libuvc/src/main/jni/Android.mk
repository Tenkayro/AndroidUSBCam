PROJ_PATH := $(call my-dir)

include $(PROJ_PATH)/libjpeg-turbo-3.1.3/Android.mk
include $(PROJ_PATH)/libusb/android/jni/Android.mk
include $(PROJ_PATH)/libuvc/android/jni/Android.mk
include $(PROJ_PATH)/rnnoise/Android.mk

LOCAL_PATH := $(PROJ_PATH)
include $(CLEAR_VARS)
LOCAL_MODULE := usbcam
LOCAL_SRC_FILES := CameraBridge.cpp NoiseSuppressorBridge.cpp
LOCAL_C_INCLUDES := $(PROJ_PATH)/rnnoise/include
LOCAL_CPPFLAGS := -std=c++17
LOCAL_STATIC_LIBRARIES := rnnoise
LOCAL_SHARED_LIBRARIES := uvc usb100
LOCAL_LDLIBS := -landroid -llog -lm
include $(BUILD_SHARED_LIBRARY)
