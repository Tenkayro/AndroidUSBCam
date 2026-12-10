package de.tenkayro.usbcam

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.opencv.android.OpenCVLoader
import org.opencv.calib3d.Calib3d
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfFloat
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video

internal object OpenCvRuntime {
    @Volatile private var loaded = false

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            loaded = try {
                OpenCVLoader.initLocal()
            } catch (_: Throwable) {
                false
            }
            return loaded
        }
    }
}

internal class OpenCvMotionEstimator(
    private val width: Int,
    private val height: Int,
) : MotionEstimator {
    private val rgbaBytes = ByteArray(width * height * 4)
    private val rgbaMat = Mat(height, width, CvType.CV_8UC4)
    private val currGray = Mat(height, width, CvType.CV_8UC1)
    private var currBlur = Mat(height, width, CvType.CV_8UC1)
    private var prevBlur = Mat(height, width, CvType.CV_8UC1)
    private val emptyMask = Mat()
    private val cellCorners = MatOfPoint()
    private val prevPts = MatOfPoint2f()
    private val currPts = MatOfPoint2f()
    private val backPts = MatOfPoint2f()
    private val statusFwd = MatOfByte()
    private val statusBwd = MatOfByte()
    private val errFwd = MatOfFloat()
    private val errBwd = MatOfFloat()
    private val validPrevMat = MatOfPoint2f()
    private val validCurrMat = MatOfPoint2f()
    private val inliers = Mat()

    private val detected = ArrayList<Point>(GRID_COLS * GRID_ROWS * MAX_CORNERS_PER_CELL)
    private val validPrev = ArrayList<Point>(GRID_COLS * GRID_ROWS * MAX_CORNERS_PER_CELL)
    private val validCurr = ArrayList<Point>(GRID_COLS * GRID_ROWS * MAX_CORNERS_PER_CELL)
    private val scaleFactor = width / 320.0
    private val centerX = width * 0.5
    private val centerY = height * 0.5

    private var hasPrevious = false
    private var closed = false

    init {
        check(OpenCvRuntime.ensureLoaded()) { "OpenCV initialization failed" }
    }

    override fun estimate(rgba: ByteBuffer): MotionEstimate? {
        check(!closed) { "OpenCvMotionEstimator is closed" }
        rgba.clear()
        rgba.get(rgbaBytes)
        rgbaMat.put(0, 0, rgbaBytes)
        Imgproc.cvtColor(rgbaMat, currGray, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.GaussianBlur(currGray, currBlur, BLUR_SIZE, 0.0)

        if (!hasPrevious) {
            swapFrames()
            hasPrevious = true
            return null
        }

        detectGridFeatures()
        if (detected.size < MIN_FEATURES) {
            swapFrames()
            return null
        }

        prevPts.fromList(detected)
        Video.calcOpticalFlowPyrLK(
            prevBlur,
            currBlur,
            prevPts,
            currPts,
            statusFwd,
            errFwd,
            LK_WIN_SIZE,
            LK_MAX_LEVEL,
            LK_CRITERIA,
        )
        Video.calcOpticalFlowPyrLK(
            currBlur,
            prevBlur,
            currPts,
            backPts,
            statusBwd,
            errBwd,
            LK_WIN_SIZE,
            LK_MAX_LEVEL,
            LK_CRITERIA,
        )

        val prevArray = detected
        val currArray = currPts.toArray()
        val backArray = backPts.toArray()
        val fwdStatus = statusFwd.toArray()
        val bwdStatus = statusBwd.toArray()
        val count = minOf(prevArray.size, currArray.size, backArray.size, fwdStatus.size, bwdStatus.size)

        validPrev.clear()
        validCurr.clear()
        val maxDisplacement = maxOf(width, height) * MAX_DISPLACEMENT_RATIO
        val staticThreshold = maxOf(0.25, 0.35 * scaleFactor)
        var staticCount = 0
        var staticMinX = Double.POSITIVE_INFINITY
        var staticMaxX = Double.NEGATIVE_INFINITY
        var staticMinY = Double.POSITIVE_INFINITY
        var staticMaxY = Double.NEGATIVE_INFINITY

        for (i in 0 until count) {
            if (fwdStatus[i].toInt() != 1 || bwdStatus[i].toInt() != 1) continue
            val p = prevArray[i]
            val c = currArray[i]
            val b = backArray[i]
            if (c.x < 2.0 || c.x > width - 2.0 || c.y < 2.0 || c.y > height - 2.0) continue
            if (hypot(p.x - b.x, p.y - b.y) > FB_ERROR_MAX) continue
            val disp = hypot(c.x - p.x, c.y - p.y)
            if (disp > maxDisplacement) continue

            validPrev.add(p)
            validCurr.add(c)
            if (disp <= staticThreshold) {
                staticCount++
                staticMinX = minOf(staticMinX, p.x)
                staticMaxX = maxOf(staticMaxX, p.x)
                staticMinY = minOf(staticMinY, p.y)
                staticMaxY = maxOf(staticMaxY, p.y)
            }
        }

        val validCount = validPrev.size
        if (validCount < MIN_VALID_POINTS) {
            swapFrames()
            return null
        }

        // Lock camera when well-distributed background features across the frame remain static,
        // even if a moving foreground subject occupies part of the view.
        if (staticCount >= maxOf(8, (validCount * 0.42).toInt()) &&
            (staticMaxX - staticMinX) >= width * 0.30 &&
            (staticMaxY - staticMinY) >= height * 0.25
        ) {
            swapFrames()
            return MotionEstimate(0.0, 0.0, 0.0, stationary = true)
        }

        validPrevMat.fromList(validPrev)
        validCurrMat.fromList(validCurr)
        val ransacThreshold = maxOf(1.2, 1.5 * scaleFactor)
        val affine = Calib3d.estimateAffinePartial2D(
            validPrevMat,
            validCurrMat,
            inliers,
            Calib3d.RANSAC,
            ransacThreshold,
            2000L,
            0.99,
            10L,
        )
        try {
            if (affine.empty()) {
                swapFrames()
                return null
            }
            val a = affine.get(0, 0)?.getOrNull(0) ?: run {
                swapFrames()
                return null
            }
            val b = affine.get(1, 0)?.getOrNull(0) ?: run {
                swapFrames()
                return null
            }
            val estimatedScale = hypot(a, b)
            if (estimatedScale !in 0.94..1.06) {
                swapFrames()
                return null
            }

            val inlierMask = ByteArray(inliers.rows() * inliers.cols())
            if (inlierMask.size < validCount) {
                swapFrames()
                return null
            }
            inliers.get(0, 0, inlierMask)

            var inlierCount = 0
            var minX = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            var meanPx = 0.0
            var meanPy = 0.0
            var meanQx = 0.0
            var meanQy = 0.0

            for (i in 0 until validCount) {
                if (inlierMask[i].toInt() == 0) continue
                val p = validPrev[i]
                val q = validCurr[i]
                val px = p.x - centerX
                val py = p.y - centerY
                val qx = q.x - centerX
                val qy = q.y - centerY
                meanPx += px
                meanPy += py
                meanQx += qx
                meanQy += qy
                minX = minOf(minX, p.x)
                maxX = maxOf(maxX, p.x)
                minY = minOf(minY, p.y)
                maxY = maxOf(maxY, p.y)
                inlierCount++
            }

            if (inlierCount < MIN_INLIERS ||
                inlierCount.toDouble() / validCount < MIN_INLIER_RATIO ||
                (maxX - minX) < width * 0.25 ||
                (maxY - minY) < height * 0.25
            ) {
                swapFrames()
                return null
            }

            meanPx /= inlierCount
            meanPy /= inlierCount
            meanQx /= inlierCount
            meanQy /= inlierCount

            var sumCos = 0.0
            var sumSin = 0.0
            for (i in 0 until validCount) {
                if (inlierMask[i].toInt() == 0) continue
                val p = validPrev[i]
                val q = validCurr[i]
                val dpx = (p.x - centerX) - meanPx
                val dpy = (p.y - centerY) - meanPy
                val dqx = (q.x - centerX) - meanQx
                val dqy = (q.y - centerY) - meanQy
                sumCos += dpx * dqx + dpy * dqy
                sumSin += dpx * dqy - dpy * dqx
            }
            if (sumCos == 0.0 && sumSin == 0.0) {
                swapFrames()
                return null
            }

            val dAngle = atan2(sumSin, sumCos)
            if (abs(dAngle) > MAX_DELTA_ANGLE) {
                swapFrames()
                return null
            }

            val cosA = cos(dAngle)
            val sinA = sin(dAngle)
            val dx = meanQx - (cosA * meanPx - sinA * meanPy)
            val dy = meanQy - (sinA * meanPx + cosA * meanPy)

            swapFrames()
            return MotionEstimate(dx, dy, dAngle, stationary = false)
        } finally {
            affine.release()
        }
    }

    override fun reset() {
        hasPrevious = false
    }

    override fun close() {
        if (closed) return
        closed = true
        rgbaMat.release()
        currGray.release()
        currBlur.release()
        prevBlur.release()
        emptyMask.release()
        cellCorners.release()
        prevPts.release()
        currPts.release()
        backPts.release()
        statusFwd.release()
        statusBwd.release()
        errFwd.release()
        errBwd.release()
        validPrevMat.release()
        validCurrMat.release()
        inliers.release()
    }

    private fun detectGridFeatures() {
        detected.clear()
        val margin = minOf(8, width / 8, height / 8)
        val innerW = width - 2 * margin
        val innerH = height - 2 * margin
        if (innerW < GRID_COLS * 8 || innerH < GRID_ROWS * 8) return

        for (row in 0 until GRID_ROWS) {
            val y0 = margin + innerH * row / GRID_ROWS
            val y1 = margin + innerH * (row + 1) / GRID_ROWS
            val cellH = y1 - y0
            for (col in 0 until GRID_COLS) {
                val x0 = margin + innerW * col / GRID_COLS
                val x1 = margin + innerW * (col + 1) / GRID_COLS
                val cellW = x1 - x0
                val roi = prevBlur.submat(Rect(x0, y0, cellW, cellH))
                try {
                    Imgproc.goodFeaturesToTrack(
                        roi,
                        cellCorners,
                        MAX_CORNERS_PER_CELL,
                        0.02,
                        7.0,
                        emptyMask,
                        5,
                        false,
                        0.04,
                    )
                    val pts = cellCorners.toArray()
                    for (pt in pts) {
                        detected.add(Point(pt.x + x0, pt.y + y0))
                    }
                } finally {
                    roi.release()
                }
            }
        }
    }

    private fun swapFrames() {
        val tmp = prevBlur
        prevBlur = currBlur
        currBlur = tmp
    }

    private companion object {
        const val GRID_COLS = 4
        const val GRID_ROWS = 3
        const val MAX_CORNERS_PER_CELL = 14
        const val MIN_FEATURES = 12
        const val MIN_VALID_POINTS = 10
        const val MIN_INLIERS = 10
        const val MIN_INLIER_RATIO = 0.45
        const val FB_ERROR_MAX = 0.55
        const val MAX_DISPLACEMENT_RATIO = 0.22
        const val MAX_DELTA_ANGLE = 0.14
        const val LK_MAX_LEVEL = 3
        val BLUR_SIZE = Size(3.0, 3.0)
        val LK_WIN_SIZE = Size(15.0, 15.0)
        val LK_CRITERIA = TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 20, 0.01)
    }
}
