package de.tenkayro.usbcam

import de.tenkayro.usbcam.uvc.NativeNoiseSuppressor
import kotlin.math.roundToInt

internal interface FrameDenoiser : AutoCloseable {
    fun processFrame(frame: FloatArray): Float
}

private class NativeFrameDenoiser : FrameDenoiser {
    private val native = NativeNoiseSuppressor()

    override fun processFrame(frame: FloatArray): Float = native.processFrame(frame)

    override fun close() = native.close()
}

internal class AudioNoiseFilter(
    private val sampleRate: Int,
    private val denoiser: FrameDenoiser = NativeFrameDenoiser(),
) : AutoCloseable {
    private val frameBuffer = FloatArray(FRAME_SIZE)
    private val inQueue = FloatRing(4096)
    private val outQueue = FloatRing(4096)
    private val stepIn = sampleRate.toDouble() / RNNOISE_SAMPLE_RATE.toDouble()
    private val stepOut = RNNOISE_SAMPLE_RATE.toDouble() / sampleRate.toDouble()
    private var direct48k = sampleRate == RNNOISE_SAMPLE_RATE
    private var seeded = false
    private var hasPrevIn = false
    private var prevIn = 0f
    private var inPhase = 0.0
    private var prevOut = 0f
    private var outPhase = 0.0

    fun process(samples: ShortArray, count: Int) {
        if (count <= 0) return
        require(count <= samples.size) { "Sample count $count exceeds buffer size ${samples.size}" }
        if (direct48k) {
            if (count % FRAME_SIZE == 0) {
                var offset = 0
                while (offset < count) {
                    for (i in 0 until FRAME_SIZE) {
                        frameBuffer[i] = samples[offset + i].toFloat()
                    }
                    denoiser.processFrame(frameBuffer)
                    for (i in 0 until FRAME_SIZE) {
                        samples[offset + i] = clampPcm(frameBuffer[i])
                    }
                    offset += FRAME_SIZE
                }
                return
            }
            direct48k = false
        }

        ensureSeeded()

        if (sampleRate == RNNOISE_SAMPLE_RATE) {
            for (i in 0 until count) {
                inQueue.push(samples[i].toFloat())
            }
            drainReadyFrames()
            for (i in 0 until count) {
                val sample = if (outQueue.isEmpty()) 0f else outQueue.pop()
                samples[i] = clampPcm(sample)
            }
            return
        }

        if (!hasPrevIn) {
            prevIn = samples[0].toFloat()
            hasPrevIn = true
        }
        var pos = inPhase
        while (pos < count) {
            val idx = pos.toInt()
            val frac = (pos - idx).toFloat()
            val a = if (idx == 0) prevIn else samples[idx - 1].toFloat()
            val b = samples[idx].toFloat()
            inQueue.push(a + (b - a) * frac)
            pos += stepIn
        }
        inPhase = pos - count
        prevIn = samples[count - 1].toFloat()

        drainReadyFrames()

        for (i in 0 until count) {
            val steps = outPhase.toInt()
            if (steps > 0) {
                val toPop = minOf(steps, outQueue.size)
                repeat(toPop) { prevOut = outQueue.pop() }
                outPhase -= steps
            }
            val a = prevOut
            val b = if (outQueue.isEmpty()) a else outQueue.peek()
            val sample = a + (b - a) * outPhase.toFloat()
            samples[i] = clampPcm(sample)
            outPhase += stepOut
        }
    }

    private fun ensureSeeded() {
        if (seeded) return
        seeded = true
        repeat(FRAME_SIZE) { outQueue.push(0f) }
    }

    private fun drainReadyFrames() {
        while (inQueue.size >= FRAME_SIZE) {
            for (i in 0 until FRAME_SIZE) {
                frameBuffer[i] = inQueue.pop()
            }
            denoiser.processFrame(frameBuffer)
            for (i in 0 until FRAME_SIZE) {
                outQueue.push(frameBuffer[i])
            }
        }
    }

    override fun close() = denoiser.close()

    private class FloatRing(initialCapacity: Int) {
        private var data = FloatArray(initialCapacity)
        private var head = 0
        private var tail = 0
        var size = 0
            private set

        fun isEmpty() = size == 0

        fun peek(): Float {
            check(size > 0) { "Ring buffer empty" }
            return data[head]
        }

        fun push(value: Float) {
            if (size == data.size) grow()
            data[tail] = value
            tail = (tail + 1) % data.size
            size++
        }

        fun pop(): Float {
            check(size > 0) { "Ring buffer empty" }
            val value = data[head]
            head = (head + 1) % data.size
            size--
            return value
        }

        private fun grow() {
            val next = FloatArray(data.size * 2)
            for (i in 0 until size) {
                next[i] = data[(head + i) % data.size]
            }
            data = next
            head = 0
            tail = size
        }
    }

    companion object {
        private const val RNNOISE_SAMPLE_RATE = NativeNoiseSuppressor.SAMPLE_RATE
        private const val FRAME_SIZE = NativeNoiseSuppressor.FRAME_SIZE

        private fun clampPcm(sample: Float): Short =
            sample.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
