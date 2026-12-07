package de.tenkayro.usbcam

import de.tenkayro.usbcam.uvc.StreamMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class CameraOptionsTest {
    private val hd = StreamMode(1, 1, 1, true, 1280, 720, 333_333)
    private val sd = StreamMode(1, 1, 2, true, 640, 480, 333_333)
    private val large = StreamMode(1, 1, 3, true, 3840, 2160, 333_333)
    private val raw = hd.copy(mjpeg = false, formatId = 2)

    @Test fun defaultsToHdMjpegAtThirtyFps() {
        assertEquals(hd, preferredModes(listOf(raw, large, sd, hd), null).first())
    }

    @Test fun restoresStoredModeRegardlessOfUsbDescriptorIndices() {
        assertEquals(large, preferredModes(listOf(hd, large), large.copy(formatId = 5).preferenceKey).first())
    }

    @Test fun preservesCloseButDistinctFrameIntervals() {
        assertNotEquals(hd.preferenceKey, hd.copy(interval = 333_667).preferenceKey)
        assertEquals("29,97", fpsLabel(hd.copy(interval = 333_667), java.util.Locale.GERMAN))
    }
}
