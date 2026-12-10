package de.tenkayro.usbcam

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class StreamConfigTest {
    @Test fun buildStreamUrlValidatesAndJoinsProperly() {
        assertEquals(
            "rtmps://ingest.global-contribute.live-video.net/app/live_12345_abc",
            buildStreamUrl("  rtmps://ingest.global-contribute.live-video.net/app/  ", "  /live_12345_abc  "),
        )
        assertEquals(
            "rtmp://example.com:1935/live/stream1",
            buildStreamUrl("rtmp://example.com:1935/live/stream1/", ""),
        )
        assertNull(buildStreamUrl("https://twitch.tv/app", "key"))
        assertNull(buildStreamUrl("rtmps://example.com", ""))
        assertNull(buildStreamUrl("", "key"))
        assertNull(buildStreamUrl("rtmp:///app", "key"))
    }

    @Test fun resolveStreamDimensionsRespectsCameraOrientationAndEvenAlignment() {
        assertEquals(1280 to 720, resolveStreamDimensions(StreamResolution.MATCH_CAMERA, 1280, 720, sideways = false))
        assertEquals(720 to 1280, resolveStreamDimensions(StreamResolution.MATCH_CAMERA, 1280, 720, sideways = true))
        assertEquals(1280 to 720, resolveStreamDimensions(StreamResolution.P720, 1920, 1080, sideways = false))
        assertEquals(720 to 1280, resolveStreamDimensions(StreamResolution.P720, 1920, 1080, sideways = true))
        assertEquals(854 to 480, resolveStreamDimensions(StreamResolution.P480, 1920, 1080, sideways = false))
        assertEquals(640 to 480, resolveStreamDimensions(StreamResolution.MATCH_CAMERA, 641, 481, sideways = false))
    }

    @Test fun resolveStreamFpsCapsToCameraRate() {
        assertEquals(30, resolveStreamFps(0, 29.97))
        assertEquals(30, resolveStreamFps(60, 30.0))
        assertEquals(30, resolveStreamFps(30, 60.0))
        assertEquals(24, resolveStreamFps(24, 30.0))
    }

    @Test fun extractAnnexBSpsPpsSplitsCombinedCsdBuffer() {
        val combined = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x1E,
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte(),
        )
        val parsed = extractAnnexBSpsPps(combined)
        assertNotNull(parsed)
        val (sps, pps) = parsed!!
        assertArrayEquals(byteArrayOf(0x67, 0x42, 0x00, 0x1E), ByteArray(sps.remaining()).also { sps.get(it) })
        assertArrayEquals(byteArrayOf(0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()), ByteArray(pps.remaining()).also { pps.get(it) })

        assertNull(extractAnnexBSpsPps(byteArrayOf(0x00, 0x00, 0x01, 0x67, 0x42)))
    }
}
