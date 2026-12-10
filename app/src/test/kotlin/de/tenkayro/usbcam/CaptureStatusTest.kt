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
}
