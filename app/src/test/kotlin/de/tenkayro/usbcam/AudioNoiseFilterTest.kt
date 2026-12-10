package de.tenkayro.usbcam

import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioNoiseFilterTest {
    private class PassThroughDenoiser(private val scale: Float = 1f) : FrameDenoiser {
        var framesProcessed = 0
        var lastMaxAbs = 0f

        override fun processFrame(frame: FloatArray): Float {
            framesProcessed++
            for (i in frame.indices) {
                lastMaxAbs = maxOf(lastMaxAbs, abs(frame[i]))
                frame[i] *= scale
            }
            return 1f
        }

        override fun close() = Unit
    }

    @Test fun direct48kPathPreserves16BitPcmRangeAndClampsOverflow() {
        val denoiser = PassThroughDenoiser(scale = 2f)
        val filter = AudioNoiseFilter(48_000, denoiser)
        val samples = ShortArray(960) { i ->
            when (i) {
                0 -> 20_000
                1 -> (-20_000).toShort()
                else -> ((i % 100) - 50).toShort()
            }
        }

        filter.process(samples, samples.size)
        filter.close()

        assertEquals(2, denoiser.framesProcessed)
        assertTrue(denoiser.lastMaxAbs >= 20_000f)
        assertEquals(Short.MAX_VALUE, samples[0])
        assertEquals(Short.MIN_VALUE, samples[1])
        assertEquals((((55 % 100) - 50) * 2).toShort(), samples[55])
    }

    @Test fun direct48kIdentityLeavesExactSamplesUnchanged() {
        val denoiser = PassThroughDenoiser()
        val filter = AudioNoiseFilter(48_000, denoiser)
        val expected = ShortArray(960) { i -> (sin(i * 0.05) * 12_000.0).toInt().toShort() }
        val actual = expected.copyOf()

        filter.process(actual, actual.size)
        filter.close()

        assertEquals(2, denoiser.framesProcessed)
        assertArrayEquals(expected, actual)
    }

    @Test fun resampledRatesPreserveWaveformContinuityAndSampleCounts() {
        for (rate in listOf(44_100, 32_000, 16_000)) {
            val denoiser = PassThroughDenoiser()
            val filter = AudioNoiseFilter(rate, denoiser)
            val chunkSize = rate / 50
            val phaseStep = 2.0 * Math.PI * 440.0 / rate
            var totalSampleIndex = 0
            val lastChunk = ShortArray(chunkSize)

            repeat(5) { chunk ->
                for (i in 0 until chunkSize) {
                    lastChunk[i] = (sin(totalSampleIndex * phaseStep) * 10_000.0).toInt().toShort()
                    totalSampleIndex++
                }
                filter.process(lastChunk, chunkSize)
                if (chunk == 4) {
                    val peak = lastChunk.maxOf { abs(it.toInt()) }
                    assertTrue("Expected audible signal at $rate Hz, got peak=$peak", peak > 7_000)
                }
            }
            filter.close()
            assertTrue("Expected processed frames at $rate Hz", denoiser.framesProcessed >= 8)
        }
    }

    @Test fun cameraOptionsDefaultsNoiseSuppressionToOff() {
        assertFalse(CameraOptions().noiseSuppression)
    }
}
