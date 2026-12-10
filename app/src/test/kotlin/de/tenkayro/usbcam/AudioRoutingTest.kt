package de.tenkayro.usbcam

import android.media.AudioDeviceInfo
import android.media.MediaRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioRoutingTest {
    @Test fun pickBuiltInMicIndexPrefersBottomThenBlankThenLowestId() {
        val withBottom = listOf(
            AudioEndpoint(10, AudioDeviceInfo.TYPE_BUILTIN_MIC, "back"),
            AudioEndpoint(12, AudioDeviceInfo.TYPE_USB_DEVICE, "usb0"),
            AudioEndpoint(15, AudioDeviceInfo.TYPE_BUILTIN_MIC, "bottom"),
            AudioEndpoint(11, AudioDeviceInfo.TYPE_BUILTIN_MIC, ""),
        )
        assertEquals(2, pickBuiltInMicIndex(withBottom))

        val withBlankOnly = listOf(
            AudioEndpoint(10, AudioDeviceInfo.TYPE_BUILTIN_MIC, "top"),
            AudioEndpoint(14, AudioDeviceInfo.TYPE_BUILTIN_MIC, ""),
            AudioEndpoint(11, AudioDeviceInfo.TYPE_BUILTIN_MIC, ""),
        )
        assertEquals(2, pickBuiltInMicIndex(withBlankOnly))

        val none = listOf(AudioEndpoint(5, AudioDeviceInfo.TYPE_USB_DEVICE, "usb"))
        assertEquals(-1, pickBuiltInMicIndex(none))
    }

    @Test fun matchesExpectedRouteAllowsAlternateBuiltInMicButStrictUsbDevice() {
        assertFalse(matchesExpectedRoute(AudioDeviceInfo.TYPE_BUILTIN_MIC, 10, emptyList()))
        assertTrue(
            matchesExpectedRoute(
                AudioDeviceInfo.TYPE_BUILTIN_MIC,
                10,
                listOf(AudioEndpoint(22, AudioDeviceInfo.TYPE_BUILTIN_MIC, "back")),
            )
        )
        assertTrue(
            matchesExpectedRoute(
                AudioDeviceInfo.TYPE_BUILTIN_MIC,
                10,
                listOf(
                    AudioEndpoint(22, AudioDeviceInfo.TYPE_BUILTIN_MIC, "back"),
                    AudioEndpoint(10, AudioDeviceInfo.TYPE_BUILTIN_MIC, "bottom"),
                ),
            )
        )
        assertFalse(
            matchesExpectedRoute(
                AudioDeviceInfo.TYPE_BUILTIN_MIC,
                10,
                listOf(AudioEndpoint(30, AudioDeviceInfo.TYPE_USB_DEVICE, "usb")),
            )
        )

        assertTrue(
            matchesExpectedRoute(
                AudioDeviceInfo.TYPE_USB_DEVICE,
                30,
                listOf(AudioEndpoint(30, AudioDeviceInfo.TYPE_USB_DEVICE, "usb")),
            )
        )
        assertFalse(
            matchesExpectedRoute(
                AudioDeviceInfo.TYPE_USB_DEVICE,
                30,
                listOf(AudioEndpoint(31, AudioDeviceInfo.TYPE_USB_DEVICE, "usb2")),
            )
        )
        assertFalse(
            matchesExpectedRoute(
                AudioDeviceInfo.TYPE_USB_DEVICE,
                30,
                listOf(AudioEndpoint(10, AudioDeviceInfo.TYPE_BUILTIN_MIC, "bottom")),
            )
        )
    }

    @Test fun audioSourcesPrioritizeMicForPhoneAndVoiceRecognitionForUsb() {
        assertEquals(
            listOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.CAMCORDER,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
            ),
            audioSourcesForDeviceType(AudioDeviceInfo.TYPE_BUILTIN_MIC),
        )
        assertEquals(
            listOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            ),
            audioSourcesForDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE),
        )
    }
}
