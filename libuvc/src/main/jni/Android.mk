PROJ_PATH := $(call my-dir)

include $(PROJ_PATH)/libjpeg-turbo-3.1.3/Android.mk
include $(PROJ_PATH)/libusb/android/jni/Android.mk
include $(PROJ_PATH)/libuvc/android/jni/Android.mk

LOCAL_PATH := $(PROJ_PATH)
include $(CLEAR_VARS)
LOCAL_MODULE := usbcam
LOCAL_SRC_FILES := CameraBridge.cpp
LOCAL_CPPFLAGS := -std=c++17
LOCAL_SHARED_LIBRARIES := uvc usb100
LOCAL_LDLIBS := -landroid -llog
include $(BUILD_SHARED_LIBRARY)
