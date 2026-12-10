package de.tenkayro.usbcam

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class OpenCvMotionEstimatorTest {
    private val width = 320
    private val height = 180

    @Test fun estimatesTranslationBetweenShiftedRgbaFrames() {
        val estimator = OpenCvMotionEstimator(width, height)
        try {
            val base = texturedRgba(1)
            val shifted = warpRgba(base, dx = 5.0, dy = -3.0, rotation = 0.0)
            assertNull(estimator.estimate(toDirectBuffer(base)))
            val motion = estimator.estimate(toDirectBuffer(shifted))
            assertNotNull(motion)
            motion!!
            assertFalse(motion.stationary)
            assertEquals(5.0, motion.dx, 0.7)
            assertEquals(-3.0, motion.dy, 0.7)
            assertEquals(0.0, motion.dAngle, 0.01)
        } finally {
            estimator.close()
        }
    }

    @Test fun estimatesRotationBetweenRotatedRgbaFrames() {
        val estimator = OpenCvMotionEstimator(width, height)
        try {
            val base = texturedRgba(7)
            val rotated = warpRgba(base, dx = 0.0, dy = 0.0, rotation = 0.04)
            assertNull(estimator.estimate(toDirectBuffer(base)))
            val motion = estimator.estimate(toDirectBuffer(rotated))
            assertNotNull(motion)
            motion!!
            assertFalse(motion.stationary)
            assertEquals(0.04, motion.dAngle, 0.008)
            assertEquals(0.0, motion.dx, 0.8)
            assertEquals(0.0, motion.dy, 0.8)
        } finally {
            estimator.close()
        }
    }

    @Test fun detectsStationaryBackgroundDespiteMovingForegroundObject() {
        val estimator = OpenCvMotionEstimator(width, height)
        try {
            val base = texturedRgba(15)
            val box = texturedRgba(99)
            val frame1 = base.copyOf()
            val frame2 = base.copyOf()
            blitPatch(frame1, box, dstX = 110, dstY = 50, patchW = 70, patchH = 60)
            blitPatch(frame2, box, dstX = 122, dstY = 54, patchW = 70, patchH = 60)

            assertNull(estimator.estimate(toDirectBuffer(frame1)))
            val motion = estimator.estimate(toDirectBuffer(frame2))
            assertNotNull(motion)
            motion!!
            assertTrue(motion.stationary)
            assertEquals(0.0, motion.dx, 1e-6)
            assertEquals(0.0, motion.dy, 1e-6)
            assertEquals(0.0, motion.dAngle, 1e-6)

            estimator.reset()
            assertNull(estimator.estimate(toDirectBuffer(base)))
        } finally {
            estimator.close()
        }
    }

    private fun toDirectBuffer(rgba: ByteArray): ByteBuffer =
        ByteBuffer.allocateDirect(rgba.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(rgba)
            flip()
        }

    private fun texturedRgba(seed: Int): ByteArray {
        val rng = Random(seed)
        val luma = IntArray(width * height) {
            val x = it % width
            val y = it / width
            val wave = 128.0 + 48.0 * sin(x * 0.14) * cos(y * 0.17) +
                36.0 * sin((x + y) * 0.27) + 24.0 * cos((x - 2 * y) * 0.21)
            (wave + rng.nextInt(-18, 19)).toInt().coerceIn(0, 255)
        }
        val out = ByteArray(width * height * 4)
        for (i in luma.indices) {
            val v = luma[i].toByte()
            val o = i * 4
            out[o] = v
            out[o + 1] = v
            out[o + 2] = v
            out[o + 3] = 0xFF.toByte()
        }
        return out
    }

    private fun warpRgba(rgba: ByteArray, dx: Double, dy: Double, rotation: Double): ByteArray {
        val cosine = cos(rotation)
        val sine = sin(rotation)
        fun sample(x: Int, y: Int) = rgba[(y * width + x) * 4].toInt() and 255
        val out = ByteArray(rgba.size)
        for (i in 0 until width * height) {
            val x = i % width - width / 2.0 - dx
            val y = i / width - height / 2.0 - dy
            val srcX = (cosine * x + sine * y + width / 2.0).coerceIn(0.0, width - 1.0001)
            val srcY = (cosine * y - sine * x + height / 2.0).coerceIn(0.0, height - 1.0001)
            val left = floor(srcX).toInt()
            val top = floor(srcY).toInt()
            val fx = srcX - left
            val fy = srcY - top
            val row0 = sample(left, top) * (1.0 - fx) + sample(left + 1, top) * fx
            val row1 = sample(left, top + 1) * (1.0 - fx) + sample(left + 1, top + 1) * fx
            val v = (row0 * (1.0 - fy) + row1 * fy).toInt().coerceIn(0, 255).toByte()
            val o = i * 4
            out[o] = v
            out[o + 1] = v
            out[o + 2] = v
            out[o + 3] = 0xFF.toByte()
        }
        return out
    }

    private fun blitPatch(dst: ByteArray, src: ByteArray, dstX: Int, dstY: Int, patchW: Int, patchH: Int) {
        for (py in 0 until patchH) {
            for (px in 0 until patchW) {
                val x = dstX + px
                val y = dstY + py
                val so = (py * width + px) * 4
                val doff = (y * width + x) * 4
                dst[doff] = src[so]
                dst[doff + 1] = src[so + 1]
                dst[doff + 2] = src[so + 2]
                dst[doff + 3] = 0xFF.toByte()
            }
        }
    }
}
