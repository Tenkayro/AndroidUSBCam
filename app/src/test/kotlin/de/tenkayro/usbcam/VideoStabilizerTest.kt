package de.tenkayro.usbcam

import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoStabilizerTest {
    private val width = 320
    private val height = 180
    private val frameTime = 33_333_333L

    @Test fun stationaryCameraWithSensorNoiseDoesNotMove() {
        val filter = StabilizationFilter(width, height)
        val rng = Random(42)
        filter.update(null, frameTime)
        for (frame in 2..120) {
            val estimate = MotionEstimate(
                dx = rng.nextDouble(-0.15, 0.15),
                dy = rng.nextDouble(-0.15, 0.15),
                dAngle = rng.nextDouble(-0.0008, 0.0008),
            )
            val correction = filter.update(estimate, frame * frameTime)
            assertEquals(0.0, correction.centerX, 1e-6)
            assertEquals(0.0, correction.centerY, 1e-6)
            assertEquals(0f, correction.skewX, 1e-6f)
            assertEquals(0f, correction.skewY, 1e-6f)
            assertInsideImage(correction)
        }
    }

    @Test fun stationaryFlagLocksCameraEvenAfterPriorMotion() {
        val filter = StabilizationFilter(width, height)
        filter.update(null, frameTime)
        var shifted = filter.update(MotionEstimate(0.0, 0.0, 0.0), 2 * frameTime)
        for (frame in 2..6) {
            shifted = filter.update(MotionEstimate(3.0, -2.0, 0.01), frame * frameTime)
        }
        assertTrue(shifted.centerX > 0.015)
        assertTrue(shifted.centerY < -0.015)
        assertTrue(shifted.skewY > 0.01f)

        // During the brief still hold (< 250 ms), position does not jump abruptly.
        val held = filter.update(MotionEstimate(0.0, 0.0, 0.0, stationary = true), 7 * frameTime)
        assertEquals(shifted.centerX, held.centerX, 1e-6)
        assertEquals(shifted.centerY, held.centerY, 1e-6)
        assertEquals(shifted.skewY, held.skewY, 1e-6f)

        // After sustained stillness, the filter smoothly settles back to exact zero and locks.
        var settled = held
        for (frame in 8..90) {
            settled = filter.update(MotionEstimate(0.0, 0.0, 0.0, stationary = true), frame * frameTime)
            assertInsideImage(settled)
        }
        assertEquals(0.0, settled.centerX, 1e-6)
        assertEquals(0.0, settled.centerY, 1e-6)
        assertEquals(0f, settled.skewX, 1e-6f)
        assertEquals(0f, settled.skewY, 1e-6f)
    }

    @Test fun cancelsHighFrequencyHandheldShake() {
        val filter = StabilizationFilter(width, height)
        var prevX = 0.0
        var prevY = 0.0
        var prevA = 0.0
        var rawSq = 0.0
        var residualSq = 0.0
        var samples = 0

        for (frame in 1..120) {
            val t = frame / 30.0
            val posX = 6.0 * sin(2.0 * PI * 3.0 * t)
            val posY = 4.5 * cos(2.0 * PI * 2.5 * t)
            val posA = 0.025 * sin(2.0 * PI * 3.0 * t)
            val correction = if (frame == 1) {
                filter.update(null, frame * frameTime)
            } else {
                filter.update(MotionEstimate(posX - prevX, posY - prevY, posA - prevA), frame * frameTime)
            }
            assertInsideImage(correction)
            if (frame > 30) {
                val compX = correction.centerX * width
                val compY = correction.centerY * height
                val dxErr = posX - compX
                val dyErr = posY - compY
                rawSq += posX * posX + posY * posY
                residualSq += dxErr * dxErr + dyErr * dyErr
                samples++
            }
            prevX = posX
            prevY = posY
            prevA = posA
        }

        val rawRms = sqrt(rawSq / samples)
        val residualRms = sqrt(residualSq / samples)
        assertTrue("Expected shake attenuation (< 35% residual), raw=$rawRms residual=$residualRms",
            residualRms < rawRms * 0.35)
    }

    @Test fun smoothlyFollowsSustainedPanWithoutLeavingImage() {
        val filter = StabilizationFilter(width, height)
        var prevCenterX = filter.update(null, frameTime).centerX
        for (frame in 2..65) {
            val correction = filter.update(MotionEstimate(4.0, 1.5, 0.0), frame * frameTime)
            assertInsideImage(correction)
            val step = abs(correction.centerX - prevCenterX)
            assertTrue("Step too abrupt: $step", step < 0.025)
            prevCenterX = correction.centerX
        }
        assertTrue(prevCenterX > 0.02)
        assertTrue(prevCenterX <= (1.0 - 0.86) * 0.5 + 1e-6)
    }

    @Test fun estimatesAndBoundsRollCompensation() {
        for ((w, h) in listOf(320 to 180, 320 to 240, 180 to 320)) {
            val filter = StabilizationFilter(w, h)
            filter.update(null, frameTime)
            var correction = filter.update(MotionEstimate(0.0, 0.0, 0.035), 2 * frameTime)
            assertTrue(correction.skewX < -0.01f)
            assertTrue(correction.skewY > 0.01f)
            assertInsideImage(correction)
            for (frame in 3..15) {
                correction = filter.update(MotionEstimate(0.0, 0.0, 0.035), frame * frameTime)
                assertInsideImage(correction)
            }
        }
    }

    @Test fun recentersSmoothlyOnTrackingLossAndResetsAfterGap() {
        val filter = StabilizationFilter(width, height)
        filter.update(null, frameTime)
        val shifted = filter.update(MotionEstimate(8.0, 2.0, 0.0), 2 * frameTime)
        val recentered = filter.update(null, 3 * frameTime)
        assertTrue(shifted.centerX > 0.015)
        assertTrue(recentered.centerX in 0.005..shifted.centerX * 0.96)
        assertInsideImage(recentered)

        val afterGap = filter.update(MotionEstimate(5.0, 0.0, 0.0), 3 * frameTime + 300_000_000L)
        assertEquals(0.0, afterGap.centerX, 1e-6)
        assertEquals(0.0, afterGap.centerY, 1e-6)
        assertEquals(0f, afterGap.skewX, 1e-6f)
        assertEquals(0f, afterGap.skewY, 1e-6f)
    }

    @Test fun resetsAndClosesEstimatorCleanly() {
        var estimates = 0
        var resets = 0
        var closes = 0
        val fake = object : MotionEstimator {
            override fun estimate(rgba: ByteBuffer): MotionEstimate? {
                estimates++
                return if (estimates == 1) null else MotionEstimate(6.0, 0.0, 0.0)
            }

            override fun reset() {
                resets++
            }

            override fun close() {
                closes++
            }
        }
        val stabilizer = VideoStabilizer(width, height, fake)
        val dummy = ByteBuffer.allocateDirect(width * height * 4)
        stabilizer.update(dummy, frameTime)
        val moved = stabilizer.update(dummy, 2 * frameTime)
        assertTrue(moved.centerX > 0.01)

        stabilizer.reset()
        assertEquals(1, resets)
        val afterReset = stabilizer.update(dummy, 3 * frameTime)
        assertEquals(0.0, afterReset.centerX, 1e-6)
        assertEquals(3, estimates)

        stabilizer.close()
        assertEquals(1, closes)
        assertFalse(hypot(afterReset.centerX, afterReset.centerY) > 1e-6)
    }

    private val Stabilization.centerX get() = offsetX + (scaleX + skewX) * 0.5 - 0.5
    private val Stabilization.centerY get() = offsetY + (scaleY + skewY) * 0.5 - 0.5

    private fun assertInsideImage(value: Stabilization) {
        for (x in listOf(0f, 1f)) {
            for (y in listOf(0f, 1f)) {
                assertTrue(value.offsetX + value.scaleX * x + value.skewX * y in -1e-6f..1.000001f)
                assertTrue(value.offsetY + value.skewY * x + value.scaleY * y in -1e-6f..1.000001f)
            }
        }
    }
}
