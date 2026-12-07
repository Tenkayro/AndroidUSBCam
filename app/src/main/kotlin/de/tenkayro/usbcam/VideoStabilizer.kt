package de.tenkayro.usbcam

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

// Maps normalized output coordinates to the current camera image.
internal data class Stabilization(
    val scaleX: Float,
    val scaleY: Float,
    val skewX: Float,
    val skewY: Float,
    val offsetX: Float,
    val offsetY: Float,
)

internal class VideoStabilizer(private val width: Int, private val height: Int) {
    var input = ByteArray(width * height)
        private set
    private var previous = ByteArray(width * height)
    private var previousTime = 0L
    private val matches = Array(20) { Match() }
    private val costs = IntArray(SEARCH_WIDTH * SEARCH_WIDTH)
    private var count = 0
    private var shiftX = 0.0
    private var shiftY = 0.0
    private var angle = 0.0
    private var deltaX = 0.0
    private var deltaY = 0.0
    private var deltaAngle = 0.0

    fun update(timeNanos: Long): Stabilization {
        val elapsed = timeNanos - previousTime
        if (previousTime == 0L || elapsed <= 0L || elapsed > 250_000_000L) {
            shiftX = 0.0
            shiftY = 0.0
            angle = 0.0
        } else if (estimateMotion()) {
            val decay = exp(-elapsed / 230_000_000.0)
            val rotatedX = cos(deltaAngle) * shiftX - sin(deltaAngle) * shiftY
            val rotatedY = sin(deltaAngle) * shiftX + cos(deltaAngle) * shiftY
            shiftX = (rotatedX + deltaX) * decay
            shiftY = (rotatedY + deltaY) * decay
            val angleLimit = min(.042, .09 * min(width.toDouble() / height, height.toDouble() / width))
            angle = ((angle + deltaAngle) * decay).coerceIn(-angleLimit, angleLimit)
        } else {
            // Recenter gradually when the scene changes or has too little trackable detail.
            val decay = exp(-elapsed / 100_000_000.0)
            shiftX *= decay
            shiftY *= decay
            angle *= decay
        }
        val recycled = previous
        previous = input
        input = recycled
        previousTime = timeNanos

        val scale = CROP * cos(angle)
        val skewX = -CROP * sin(angle) * height / width
        val skewY = CROP * sin(angle) * width / height
        val limitX = ((1 - scale - abs(skewX)) * .5).coerceAtLeast(0.0)
        val limitY = ((1 - scale - abs(skewY)) * .5).coerceAtLeast(0.0)
        val x = (shiftX / width).coerceIn(-limitX, limitX)
        val y = (shiftY / height).coerceIn(-limitY, limitY)
        // Keep the filter inside the available crop so long pans cannot accumulate drift.
        shiftX = x * width
        shiftY = y * height
        return Stabilization(scale.toFloat(), scale.toFloat(), skewX.toFloat(), skewY.toFloat(),
            (x + .5 - (scale + skewX) * .5).toFloat(),
            (y + .5 - (scale + skewY) * .5).toFloat())
    }

    private fun estimateMotion(): Boolean {
        count = 0
        for (row in 0..3) {
            for (column in 0..4) {
                val x = MARGIN + (width - 1 - 2 * MARGIN) * column / 4
                val y = MARGIN + (height - 1 - 2 * MARGIN) * row / 3
                track(x, y)
            }
        }
        if (count < MIN_MATCHES) return false

        // Two well-separated matches propose a rigid-motion model. Count the consensus
        // across the grid before fitting it, so a moving subject can be rejected as an outlier.
        var bestCount = 0
        var bestAngle = 0.0
        var bestX = 0.0
        var bestY = 0.0
        for (i in 0 until count - 1) {
            val a = matches[i]
            for (j in i + 1 until count) {
                val b = matches[j]
                val x = b.x - a.x
                val y = b.y - a.y
                val distance = x * x + y * y
                if (distance < 400) continue
                val rotation = (x * (b.dy - a.dy) - y * (b.dx - a.dx)) / distance
                if (abs(rotation) > .12) continue
                val tx = (a.dx + b.dx + rotation * (a.y + b.y)) * .5
                val ty = (a.dy + b.dy - rotation * (a.x + b.x)) * .5
                var consensus = 0
                for (k in 0 until count) if (matches[k].fits(tx, ty, rotation)) consensus++
                if (consensus > bestCount) {
                    bestCount = consensus
                    bestAngle = rotation
                    bestX = tx
                    bestY = ty
                }
            }
        }
        if (bestCount < MIN_MATCHES || bestCount * 5 < count * 3) return false

        var avgX = 0.0
        var avgY = 0.0
        var avgDx = 0.0
        var avgDy = 0.0
        var left = width
        var right = -width
        var bottom = height
        var top = -height
        for (i in 0 until count) {
            val m = matches[i]
            if (!m.fits(bestX, bestY, bestAngle)) continue
            avgX += m.x
            avgY += m.y
            avgDx += m.dx
            avgDy += m.dy
            left = minOf(left, m.x)
            right = maxOf(right, m.x)
            bottom = minOf(bottom, m.y)
            top = maxOf(top, m.y)
        }
        if (right - left < width / 3 || top - bottom < height / 3) return false
        avgX /= bestCount
        avgY /= bestCount
        avgDx /= bestCount
        avgDy /= bestCount
        var numerator = 0.0
        var denominator = 0.0
        for (i in 0 until count) {
            val m = matches[i]
            if (!m.fits(bestX, bestY, bestAngle)) continue
            val x = m.x - avgX
            val y = m.y - avgY
            numerator += x * (m.dy - avgDy) - y * (m.dx - avgDx)
            denominator += x * x + y * y
        }
        deltaAngle = numerator / denominator
        deltaX = avgDx + deltaAngle * avgY
        deltaY = avgDy - deltaAngle * avgX
        return true
    }

    private fun track(centerX: Int, centerY: Int) {
        var x = centerX
        var y = centerY
        var texture = 0
        for (dy in -4..4 step 4) {
            for (dx in -4..4 step 4) {
                val candidateX = centerX + dx
                val candidateY = centerY + dy
                var horizontal = 0
                var vertical = 0
                for (v in -2..2 step 2) {
                    horizontal += abs(luma(previous, candidateX + 3, candidateY + v) -
                        luma(previous, candidateX - 3, candidateY + v))
                    vertical += abs(luma(previous, candidateX + v, candidateY + 3) -
                        luma(previous, candidateX + v, candidateY - 3))
                }
                val detail = minOf(horizontal, vertical)
                if (detail > texture) {
                    texture = detail
                    x = candidateX
                    y = candidateY
                }
            }
        }
        if (texture < 27) return

        var best = Int.MAX_VALUE
        var winner = -1
        for (index in costs.indices) {
            val dx = index % SEARCH_WIDTH - SEARCH
            val dy = index / SEARCH_WIDTH - SEARCH
            var sum = 0
            var squared = 0
            for (v in -PATCH..PATCH step 2) {
                var oldIndex = (y + v) * width + x - PATCH
                var newIndex = oldIndex + dy * width + dx
                repeat(5) {
                    val difference = (previous[oldIndex].toInt() and 255) - (input[newIndex].toInt() and 255)
                    sum += difference
                    squared += difference * difference
                    oldIndex += 2
                    newIndex += 2
                }
            }
            // Subtract the patch mean difference to tolerate changes in exposure.
            val cost = 25 * squared - sum * sum
            costs[index] = cost
            if (cost < best) {
                best = cost
                winner = index
            }
        }
        if (best > 440 * 25 * 25) return
        val wx = winner % SEARCH_WIDTH
        val wy = winner / SEARCH_WIDTH
        if (wx !in 1 until SEARCH_WIDTH - 1 || wy !in 1 until SEARCH_WIDTH - 1) return
        var second = Int.MAX_VALUE
        for (i in costs.indices) {
            if (abs(i % SEARCH_WIDTH - wx) > 1 || abs(i / SEARCH_WIDTH - wy) > 1) {
                second = minOf(second, costs[i])
            }
        }
        if (best * 5 + 300 >= second * 4) return

        val match = matches[count++]
        match.x = x - width / 2
        match.y = y - height / 2
        match.dx = wx - SEARCH + interpolate(costs[winner - 1], best, costs[winner + 1])
        match.dy = wy - SEARCH + interpolate(costs[winner - SEARCH_WIDTH], best, costs[winner + SEARCH_WIDTH])
    }

    private fun interpolate(before: Int, center: Int, after: Int): Double {
        val curvature = before + after - 2 * center
        return if (curvature > 0) ((before - after) / (2.0 * curvature)).coerceIn(-.5, .5) else 0.0
    }

    private fun luma(frame: ByteArray, x: Int, y: Int) = frame[y * width + x].toInt() and 255

    private class Match {
        var x = 0
        var y = 0
        var dx = 0.0
        var dy = 0.0

        fun fits(tx: Double, ty: Double, rotation: Double): Boolean {
            val errorX = dx - (tx - rotation * y)
            val errorY = dy - (ty + rotation * x)
            return errorX * errorX + errorY * errorY <= 1.44
        }
    }

    private companion object {
        const val PATCH = 4
        const val SEARCH = 7
        const val SEARCH_WIDTH = 2 * SEARCH + 1
        const val MARGIN = PATCH + SEARCH + 4
        const val MIN_MATCHES = 6
        const val CROP = .88
    }
}
