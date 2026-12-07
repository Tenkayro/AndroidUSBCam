package de.tenkayro.usbcam

import android.graphics.Color
import android.graphics.Paint
import android.media.MediaExtractor
import android.media.MediaFormat
import android.view.Surface
import androidx.test.platform.app.InstrumentationRegistry
import de.tenkayro.usbcam.uvc.NativeCamera
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.sin

class CapturePipelineTest {
    @Test fun rendersTransformedPhotoAndProducesPlayableTracks() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Class.forName(NativeCamera::class.java.name, true, NativeCamera::class.java.classLoader)
        val ready = LinkedBlockingQueue<Surface>()
        val frames = LinkedBlockingQueue<Long>()
        val errors = LinkedBlockingQueue<Throwable>()
        val preview = Preview({ ready.add(it) }, { frames.add(it) }, { errors.add(it) }, { _, error -> errors.add(error) })
        val input = ready.poll(6, TimeUnit.SECONDS) ?: throw AssertionError("EGL initialization failed", errors.poll())
        val gallery = Gallery(context)
        val outputs = mutableListOf<Capture>()
        try {
            preview.stream(320, 240, 1)
            preview.transform(ImageTransform(rotation = 90, mirror = true, stabilize = true))
            repeat(3) { paint(input); Thread.sleep(30) }
            assertEquals(1L, frames.poll(4, TimeUnit.SECONDS))
            val photos = LinkedBlockingQueue<Result<android.graphics.Bitmap>>()
            preview.photo { photos.add(it) }
            val bitmap = checkNotNull(photos.poll(4, TimeUnit.SECONDS)).getOrThrow()
            try {
                assertEquals(240, bitmap.width)
                assertEquals(320, bitmap.height)
                val top = bitmap.getPixel(120, 35)
                val bottom = bitmap.getPixel(120, 285)
                assertTrue("Unexpected rotated/mirrored top pixel", Color.red(top) > 220)
                assertTrue("Unexpected rotated/mirrored bottom pixel", Color.blue(bottom) > 220)
                val photo = gallery.photo(bitmap, 90)
                outputs.add(photo)
                assertEquals(photo, gallery.recent())
            } finally {
                bitmap.recycle()
            }

            val (movie, recording) = gallery.startVideo { output ->
                Recording(240, 320, 30.0, 1_000_000, 48_000, output) { errors.add(it) }
            }
            outputs.add(movie)
            val started = LinkedBlockingQueue<Result<Unit>>()
            preview.record(recording) { started.add(it) }
            checkNotNull(started.poll(4, TimeUnit.SECONDS)).getOrThrow()
            val samples = ShortArray(960) { (sin(it * 0.06) * 5000).toInt().toShort() }
            repeat(32) {
                val now = System.nanoTime()
                recording.offer(samples, samples.size, now)
                if (it % 2 == 0) paint(input)
                Thread.sleep(20)
            }
            val finished = LinkedBlockingQueue<Result<Unit>>()
            preview.stopRecording { recording.finish { finished.add(it) } }
            gallery.completeVideo(movie, checkNotNull(finished.poll(8, TimeUnit.SECONDS))).getOrThrow()
            assertEquals(movie, gallery.recent())
            assertTrue(errors.toString(), errors.isEmpty())
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, movie.uri, null)
                assertEquals(2, extractor.trackCount)
                val formats = (0 until extractor.trackCount).map(extractor::getTrackFormat)
                assertEquals(setOf("video/avc", "audio/mp4a-latm"), formats.map { it.getString(MediaFormat.KEY_MIME) }.toSet())
                val video = formats.single { it.getString(MediaFormat.KEY_MIME) == "video/avc" }
                assertEquals(240, video.getInteger(MediaFormat.KEY_WIDTH))
                assertEquals(320, video.getInteger(MediaFormat.KEY_HEIGHT))
                assertEquals(48_000, formats.single { it.getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm" }
                    .getInteger(MediaFormat.KEY_SAMPLE_RATE))
            } finally {
                extractor.release()
            }
        } finally {
            preview.close()
            outputs.forEach { context.contentResolver.delete(it.uri, null, null) }
        }
    }

    private fun paint(surface: Surface) {
        val canvas = surface.lockCanvas(null)
        try {
            canvas.drawColor(Color.BLUE)
            val brush = Paint().apply { color = Color.RED }
            canvas.drawRect(0f, 0f, canvas.width / 2f, canvas.height.toFloat(), brush)
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
    }
}
