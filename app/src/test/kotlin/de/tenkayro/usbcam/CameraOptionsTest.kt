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

    @Test fun usableModesFiltersStillCaptureLowFpsModesAndOversizedYuy2() {
        val c920Still = StreamMode(1, 1, 9, false, 2560, 1472, 5_000_000) // 2 fps
        val oversizedYuy2 = StreamMode(1, 2, 10, false, 4096, 2160, 333_333) // > 16 MiB raw
        val fhd30 = StreamMode(1, 1, 4, true, 1920, 1080, 333_333)
        val fhd5Yuy2 = StreamMode(1, 2, 5, false, 1920, 1080, 2_000_000) // 5 fps

        val filtered = usableModes(listOf(c920Still, oversizedYuy2, fhd30, fhd5Yuy2))
        assertEquals(listOf(fhd30, fhd5Yuy2), filtered)

        val onlySlow = listOf(c920Still)
        assertEquals(onlySlow, usableModes(onlySlow))
    }

    @Test fun resolutionGroupsSortsByResolutionThenMaxFps() {
        val fhdYuy25 = StreamMode(1, 2, 1, false, 1920, 1080, 2_000_000)
        val fhdMjpeg15 = StreamMode(1, 1, 2, true, 1920, 1080, 666_666)
        val fhdMjpeg30 = StreamMode(1, 1, 2, true, 1920, 1080, 333_333)
        val hdMjpeg60 = StreamMode(1, 1, 3, true, 1280, 720, 166_666)

        val groups = resolutionGroups(listOf(fhdYuy25, hdMjpeg60, fhdMjpeg15, fhdMjpeg30))
        assertEquals(3, groups.size)
        assertEquals(listOf(fhdMjpeg30, fhdMjpeg15), groups[0])
        assertEquals(listOf(fhdYuy25), groups[1])
        assertEquals(listOf(hdMjpeg60), groups[2])
    }

    @Test fun resolutionCandidatesPrioritizesClosestFpsWithFallbacks() {
        val fps30 = StreamMode(1, 1, 1, true, 1920, 1080, 333_333)
        val fps24 = StreamMode(1, 1, 1, true, 1920, 1080, 416_666)
        val fps15 = StreamMode(1, 1, 1, true, 1920, 1080, 666_666)
        val fps5 = StreamMode(1, 1, 1, true, 1920, 1080, 2_000_000)

        assertEquals(
            listOf(fps24, fps15, fps30, fps5),
            resolutionCandidates(listOf(fps5, fps30, fps15, fps24), 20.0),
        )
        assertEquals(
            listOf(fps15, fps5),
            resolutionCandidates(listOf(fps5, fps15), 10.0),
        )
    }
}
