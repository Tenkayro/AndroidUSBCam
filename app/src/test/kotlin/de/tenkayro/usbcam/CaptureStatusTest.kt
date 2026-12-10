package de.tenkayro.usbcam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureStatusTest {
    @Test fun isCaptureActiveReflectsRecordingSavingAndStreaming() {
        assertFalse(SessionState().isCaptureActive())
        assertTrue(SessionState(recordingSince = 100L).isCaptureActive())
        assertTrue(SessionState(savingVideo = true).isCaptureActive())
        assertTrue(SessionState(streamStatus = StreamStatus.CONNECTING).isCaptureActive())
        assertTrue(SessionState(streamStatus = StreamStatus.RECONNECTING).isCaptureActive())
        assertTrue(SessionState(streamStatus = StreamStatus.LIVE).isCaptureActive())
    }

    @Test fun captureBadgePrioritizesActiveStatesCorrectly() {
        assertEquals(CaptureBadge.PREVIEW, SessionState().captureBadge())
        assertEquals(CaptureBadge.REC, SessionState(recordingSince = 1L, savingVideo = true).captureBadge())
        assertEquals(CaptureBadge.SAVING, SessionState(savingVideo = true).captureBadge())
        assertEquals(CaptureBadge.STREAM_CONNECTING, SessionState(streamStatus = StreamStatus.CONNECTING).captureBadge())
        assertEquals(CaptureBadge.STREAM_RECONNECTING, SessionState(streamStatus = StreamStatus.RECONNECTING).captureBadge())
        assertEquals(CaptureBadge.STREAM_LIVE, SessionState(streamStatus = StreamStatus.LIVE).captureBadge())
    }

    @Test fun usesActiveMicrophoneMatchesRecordingAndStreamingAudio() {
        assertFalse(SessionState().usesActiveMicrophone())
        assertFalse(SessionState(recordingSince = 1L, recordingHasAudio = false).usesActiveMicrophone())
        assertTrue(SessionState(recordingSince = 1L, recordingHasAudio = true).usesActiveMicrophone())
        assertFalse(SessionState(streamStatus = StreamStatus.LIVE, streamHasAudio = false).usesActiveMicrophone())
        assertTrue(SessionState(streamStatus = StreamStatus.CONNECTING, streamHasAudio = true).usesActiveMicrophone())
    }

    @Test fun nextToggleOrientationTogglesFromExplicitOrCurrentOrientation() {
        assertEquals(AppOrientation.LANDSCAPE, nextToggleOrientation(AppOrientation.PORTRAIT, isCurrentlyLandscape = false))
        assertEquals(AppOrientation.PORTRAIT, nextToggleOrientation(AppOrientation.LANDSCAPE, isCurrentlyLandscape = true))
        assertEquals(AppOrientation.LANDSCAPE, nextToggleOrientation(AppOrientation.AUTOMATIC, isCurrentlyLandscape = false))
        assertEquals(AppOrientation.PORTRAIT, nextToggleOrientation(AppOrientation.AUTOMATIC, isCurrentlyLandscape = true))
    }

    @Test fun previewAspectRatioHandlesNormalAndSideways() {
        assertEquals(16f / 9f, previewAspectRatio(1920, 1080, sideways = false), 0.001f)
        assertEquals(9f / 16f, previewAspectRatio(1920, 1080, sideways = true), 0.001f)
        assertEquals(4f / 3f, previewAspectRatio(640, 480, sideways = false), 0.001f)
    }

    @Test fun fitPreviewSizeRemovesLetterboxInsideViewport() {
        val (wPortrait16x9, hPortrait16x9) = fitPreviewSize(380f, 460f, 16f / 9f)
        assertEquals(380f, wPortrait16x9, 0.05f)
        assertEquals(213.75f, hPortrait16x9, 0.05f)

        val (wPortrait9x16, hPortrait9x16) = fitPreviewSize(380f, 460f, 9f / 16f)
        assertEquals(258.75f, wPortrait9x16, 0.05f)
        assertEquals(460f, hPortrait9x16, 0.05f)

        val (wLandscape16x9, hLandscape16x9) = fitPreviewSize(700f, 300f, 16f / 9f)
        assertEquals(533.33f, wLandscape16x9, 0.1f)
        assertEquals(300f, hLandscape16x9, 0.05f)
    }
}
