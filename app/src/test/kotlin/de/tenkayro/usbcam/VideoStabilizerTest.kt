package de.tenkayro.usbcam

import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoStabilizerTest {
    private val width = 144
    private val height = 81
    private val frameTime = 33_333_333L

    @Test fun followsSmallTranslationWithoutReadingBeyondTheImage() {
        val stabilizer = VideoStabilizer(width, height)
        val image = texture(1)
        stabilizer.feed(image, 1)
        val correction = stabilizer.feed(warp(image, 4.0, -3.0), 2)
        assertEquals(4.0 * .87, correction.centerX * width, .45)
        assertEquals(-3.0 * .87, correction.centerY * height, .45)
        assertInsideImage(correction)
    }

    @Test fun estimatesRollFromSeveralRegions() {
        val stabilizer = VideoStabilizer(width, height)
        val image = texture(12)
        stabilizer.feed(image, 1)
        val correction = stabilizer.feed(warp(image, 0.0, 0.0, rotation = .035), 2)
        assertTrue(correction.skewX < -.010)
        assertTrue(correction.skewY > .030)
        assertInsideImage(correction)
    }

    @Test fun recentersWhenTrackingFailsOrTheStreamRestarts() {
        val stabilizer = VideoStabilizer(width, height)
        val image = texture(6)
        stabilizer.feed(image, 1)
        val shifted = stabilizer.feed(warp(image, 5.0, 1.0), 2)
        val blank = ByteArray(width * height)
        val recentered = stabilizer.feed(blank, 3)
        assertTrue(shifted.centerX > .02)
        assertTrue(recentered.centerX in .01..shifted.centerX * .9)
        assertEquals(0.0, stabilizer.feed(blank, 30).centerX, 1e-6)
    }

    @Test fun boundsCorrectionDuringContinuedMotion() {
        val stabilizer = VideoStabilizer(width, height)
        val image = texture(8)
        for (frame in 1..13) {
            assertInsideImage(stabilizer.feed(warp(image, 3.0 * (frame - 1), 0.0), frame))
        }
    }

    private val Stabilization.centerX get() = offsetX + (scaleX + skewX) * .5 - .5
    private val Stabilization.centerY get() = offsetY + (scaleY + skewY) * .5 - .5

    private fun assertInsideImage(value: Stabilization) {
        for (x in listOf(0f, 1f)) {
            for (y in listOf(0f, 1f)) {
                assertTrue(value.offsetX + value.scaleX * x + value.skewX * y in -1e-6f..1.000001f)
                assertTrue(value.offsetY + value.skewY * x + value.scaleY * y in -1e-6f..1.000001f)
            }
        }
    }

    private fun VideoStabilizer.feed(image: ByteArray, frame: Int): Stabilization {
        image.copyInto(input)
        return update(frame * frameTime)
    }

    private fun texture(seed: Int): ByteArray {
        val random = Random(seed)
        val noise = IntArray(width * height) { random.nextInt(256) }
        return ByteArray(noise.size) { i ->
            val x = i % width
            val y = i / width
            val horizontal = noise[y * width + (x + 1).coerceAtMost(width - 1)]
            val vertical = noise[(y + 1).coerceAtMost(height - 1) * width + x]
            ((2 * noise[i] + horizontal + vertical) / 4).toByte()
        }
    }

    private fun warp(image: ByteArray, dx: Double, dy: Double, rotation: Double = 0.0): ByteArray {
        val cosine = cos(rotation)
        val sine = sin(rotation)
        fun sample(x: Int, y: Int) = image[y * width + x].toInt() and 255
        return ByteArray(image.size) { i ->
            val x = i % width - width / 2 - dx
            val y = i / width - height / 2 - dy
            val srcX = (cosine * x + sine * y + width / 2).coerceIn(0.0, width - 1.0001)
            val srcY = (cosine * y - sine * x + height / 2).coerceIn(0.0, height - 1.0001)
            val left = floor(srcX).toInt()
            val bottom = floor(srcY).toInt()
            val fx = srcX - left
            val fy = srcY - bottom
            val row0 = sample(left, bottom) * (1 - fx) + sample(left + 1, bottom) * fx
            val row1 = sample(left, bottom + 1) * (1 - fx) + sample(left + 1, bottom + 1) * fx
            (row0 * (1 - fy) + row1 * fy).toInt().toByte()
        }
    }
}
