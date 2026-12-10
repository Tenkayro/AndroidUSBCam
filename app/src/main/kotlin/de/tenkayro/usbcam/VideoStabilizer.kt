package de.tenkayro.usbcam

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.tanh

// Maps normalized output coordinates to the current camera image.
internal data class Stabilization(
    val scaleX: Float,
    val scaleY: Float,
    val skewX: Float,
    val skewY: Float,
    val offsetX: Float,
    val offsetY: Float,
)

internal data class MotionEstimate(
    val dx: Double,
    val dy: Double,
    val dAngle: Double,
    val stationary: Boolean = false,
)

internal interface MotionEstimator : AutoCloseable {
    fun estimate(rgba: ByteBuffer): MotionEstimate?
    fun reset()
}

internal class StabilizationFilter(private val width: Int, private val height: Int) {
    private val transDeadzone = 0.22 * (width / 320.0)
    private val stillThreshold = 0.08 * (width / 320.0)
    private val marginX = width * (1.0 - CROP) * 0.5
    private val marginY = height * (1.0 - CROP) * 0.5
    private val maxAngle = min(0.065, 0.095 * min(width.toDouble() / height, height.toDouble() / width))

    private var previousTime = 0L
    private var shiftX = 0.0
    private var shiftY = 0.0
    private var angle = 0.0
    private var velX = 0.0
    private var velY = 0.0
    private var velA = 0.0
    private var stillTime = 0.0

    fun reset() {
        previousTime = 0L
        shiftX = 0.0
        shiftY = 0.0
        angle = 0.0
        velX = 0.0
        velY = 0.0
        velA = 0.0
        stillTime = 0.0
    }

    fun update(estimate: MotionEstimate?, timeNanos: Long): Stabilization {
        val elapsed = timeNanos - previousTime
        if (previousTime == 0L || elapsed <= 0L || elapsed > MAX_GAP_NANOS) {
            reset()
            previousTime = timeNanos
            return outputStabilization()
        }

        val dt = (elapsed / 1_000_000_000.0).coerceIn(MIN_DT, MAX_DT)
        previousTime = timeNanos

        if (estimate == null) {
            val velDecay = exp(-dt / 0.15)
            val lostDecay = exp(-dt / TAU_LOST)
            velX *= velDecay
            velY *= velDecay
            velA *= velDecay
            shiftX *= lostDecay
            shiftY *= lostDecay
            angle *= lostDecay
            stillTime = 0.0
        } else {
            val mag = hypot(estimate.dx, estimate.dy)
            val cleanDx: Double
            val cleanDy: Double
            if (mag <= transDeadzone) {
                cleanDx = 0.0
                cleanDy = 0.0
            } else {
                val scale = (mag - transDeadzone) / mag
                cleanDx = estimate.dx * scale
                cleanDy = estimate.dy * scale
            }
            val cleanDa = if (abs(estimate.dAngle) <= ANGLE_DEADZONE) {
                0.0
            } else {
                estimate.dAngle - sign(estimate.dAngle) * ANGLE_DEADZONE
            }

            val isStill = estimate.stationary || (cleanDx == 0.0 && cleanDy == 0.0 && cleanDa == 0.0)
            if (isStill) {
                stillTime += dt
                val velDecay = exp(-dt / 0.08)
                velX *= velDecay
                velY *= velDecay
                velA *= velDecay
                if (stillTime > STILL_HOLD_SECS) {
                    val settle = exp(-dt / TAU_STILL_SETTLE)
                    shiftX *= settle
                    shiftY *= settle
                    angle *= settle
                    if (hypot(shiftX, shiftY) < stillThreshold && abs(angle) < 0.0003) {
                        shiftX = 0.0
                        shiftY = 0.0
                        angle = 0.0
                    }
                }
            } else {
                stillTime = 0.0
                val velAlpha = 1.0 - exp(-dt / 0.20)
                velX += velAlpha * ((cleanDx / dt) - velX)
                velY += velAlpha * ((cleanDy / dt) - velY)
                velA += velAlpha * ((cleanDa / dt) - velA)

                val cosDa = cos(cleanDa)
                val sinDa = sin(cleanDa)
                val nextX = cosDa * shiftX - sinDa * shiftY + cleanDx
                val nextY = sinDa * shiftX + cosDa * shiftY + cleanDy
                val nextA = angle + cleanDa

                val usageX = (abs(nextX) / marginX.coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
                val usageY = (abs(nextY) / marginY.coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
                val usageA = (abs(nextA) / maxAngle.coerceAtLeast(1e-6)).coerceIn(0.0, 1.0)

                val panX = if (velX * nextX > 0.0) (abs(velX) / (width * 0.12)).coerceIn(0.0, 1.0) else 0.0
                val panY = if (velY * nextY > 0.0) (abs(velY) / (height * 0.12)).coerceIn(0.0, 1.0) else 0.0
                val panA = if (velA * nextA > 0.0) (abs(velA) / 0.15).coerceIn(0.0, 1.0) else 0.0

                val tauX = TAU_SHAKE + (TAU_PAN - TAU_SHAKE) * maxOf(usageX * usageX, panX * 0.85).coerceIn(0.0, 1.0)
                val tauY = TAU_SHAKE + (TAU_PAN - TAU_SHAKE) * maxOf(usageY * usageY, panY * 0.85).coerceIn(0.0, 1.0)
                val tauA = TAU_ANGLE + (TAU_PAN - TAU_ANGLE) * maxOf(usageA * usageA, panA * 0.85).coerceIn(0.0, 1.0)

                shiftX = nextX * exp(-dt / tauX)
                shiftY = nextY * exp(-dt / tauY)
                angle = nextA * exp(-dt / tauA)
            }
        }

        return outputStabilization()
    }

    private fun outputStabilization(): Stabilization {
        angle = softLimit(angle, maxAngle).coerceIn(-maxAngle, maxAngle)
        val scale = CROP * cos(angle)
        val skewX = -CROP * sin(angle) * height / width
        val skewY = CROP * sin(angle) * width / height
        val limitX = ((1.0 - scale - abs(skewX)) * 0.5).coerceAtLeast(0.0)
        val limitY = ((1.0 - scale - abs(skewY)) * 0.5).coerceAtLeast(0.0)
        val x = softLimit(shiftX / width, limitX).coerceIn(-limitX, limitX)
        val y = softLimit(shiftY / height, limitY).coerceIn(-limitY, limitY)
        shiftX = x * width
        shiftY = y * height
        return Stabilization(
            scaleX = scale.toFloat(),
            scaleY = scale.toFloat(),
            skewX = skewX.toFloat(),
            skewY = skewY.toFloat(),
            offsetX = (x + 0.5 - (scale + skewX) * 0.5).toFloat(),
            offsetY = (y + 0.5 - (scale + skewY) * 0.5).toFloat(),
        )
    }

    private fun softLimit(value: Double, limit: Double): Double {
        if (limit <= 0.0) return 0.0
        val knee = 0.78 * limit
        val mag = abs(value)
        if (mag <= knee) return value
        val headroom = limit - knee
        val limited = knee + headroom * tanh((mag - knee) / headroom)
        return if (value >= 0.0) limited else -limited
    }

    private companion object {
        const val CROP = 0.86
        const val MAX_GAP_NANOS = 250_000_000L
        const val MIN_DT = 1.0 / 240.0
        const val MAX_DT = 0.1
        const val ANGLE_DEADZONE = 0.0014
        const val TAU_SHAKE = 0.85
        const val TAU_ANGLE = 0.65
        const val TAU_PAN = 0.16
        const val TAU_LOST = 0.35
        const val TAU_STILL_SETTLE = 0.45
        const val STILL_HOLD_SECS = 0.25
    }
}

internal class VideoStabilizer(
    width: Int,
    height: Int,
    private val estimator: MotionEstimator = OpenCvMotionEstimator(width, height),
) : AutoCloseable {
    private val filter = StabilizationFilter(width, height)

    fun update(rgba: ByteBuffer, timeNanos: Long): Stabilization {
        return filter.update(estimator.estimate(rgba), timeNanos)
    }

    fun reset() {
        estimator.reset()
        filter.reset()
    }

    override fun close() {
        estimator.close()
    }
}
