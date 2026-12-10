LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := rnnoise
LOCAL_SRC_FILES := \
	src/denoise.c \
	src/rnn.c \
	src/rnn_data.c \
	src/rnn_reader.c \
	src/pitch.c \
	src/kiss_fft.c \
	src/celt_lpc.c
LOCAL_C_INCLUDES := $(LOCAL_PATH)/include $(LOCAL_PATH)/src
LOCAL_CFLAGS := -O3 -fvisibility=hidden -Wno-unused-parameter -Wno-sign-compare -Wno-missing-field-initializers
include $(BUILD_STATIC_LIBRARY)
