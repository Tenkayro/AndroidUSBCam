package de.tenkayro.usbcam

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.core.graphics.createBitmap
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

internal data class ImageTransform(val rotation: Int = 0, val mirror: Boolean = false, val stabilize: Boolean = false) {
    val sideways get() = rotation % 180 != 0
}

internal class Preview(
    private val ready: (Surface) -> Unit,
    private val frameShown: (Long) -> Unit,
    private val failed: (Throwable) -> Unit,
    private val stabilizationFailed: (Long, Throwable) -> Unit = { _, _ -> },
) {
    private val thread = HandlerThread("USBCam-GL").apply { start() }
    private val handler = Handler(thread.looper)
    private var gl: Renderer? = null
    @Volatile var lastFrameAt = 0L
        private set
    private var generation = 0L
    private var firstFrame = false
    private var closeRequested = false
    private var transform = ImageTransform()

    init {
        handler.post {
            try {
                val renderer = Renderer()
                gl = renderer
                renderer.source.setOnFrameAvailableListener({ texture ->
                    guarded {
                        texture.updateTexImage()
                        texture.getTransformMatrix(renderer.textureMatrix)
                        renderer.hasFrame = generation != 0L
                        if (renderer.hasFrame) {
                            lastFrameAt = android.os.SystemClock.elapsedRealtime()
                            if (transform.stabilize) {
                                try {
                                    renderer.analyzeMotion(System.nanoTime())
                                } catch (error: Exception) {
                                    transform = transform.copy(stabilize = false)
                                    renderer.resetMotion()
                                    stabilizationFailed(generation, error)
                                }
                            }
                        }
                        renderer.drawPreview(transform)
                        renderer.drawVideo(transform)
                        if (!firstFrame && renderer.hasFrame) {
                            firstFrame = true
                            frameShown(generation)
                        }
                    }
                }, handler)
                ready(renderer.input)
            } catch (error: Exception) {
                failed(error)
            }
        }
    }

    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (error: Exception) {
            if (!closeRequested) failed(error)
        }
    }

    fun stream(width: Int, height: Int, token: Long) = handler.post {
        guarded {
            val renderer = gl ?: return@guarded
            generation = token
            firstFrame = false
            lastFrameAt = 0L
            renderer.resetMotion()
            renderer.hasFrame = false
            renderer.width = width
            renderer.height = height
            renderer.source.setDefaultBufferSize(width, height)
            renderer.drawPreview(transform)
        }
    }

    fun attach(texture: SurfaceTexture) = handler.post { guarded { gl?.attach(texture) } }
    fun detach(texture: SurfaceTexture) {
        if (!handler.post {
            try {
                gl?.detach(texture)
            } finally {
                texture.release()
            }
        }) texture.release()
    }

    fun resize() = handler.post { guarded { gl?.drawPreview(transform) } }
    fun transform(value: ImageTransform) = handler.post {
        guarded {
            if (transform.stabilize && !value.stabilize) gl?.resetMotion()
            transform = value
            gl?.drawPreview(transform)
        }
    }

    fun photo(done: (Result<Bitmap>) -> Unit) = handler.post {
        done(runCatching { checkNotNull(gl).photo(transform) })
    }

    fun record(recording: Recording, done: (Result<Unit>) -> Unit) = handler.post {
        done(runCatching { checkNotNull(gl).startVideo(recording) })
    }

    fun stopRecording(done: () -> Unit) = handler.post {
        try {
            gl?.stopVideo()
        } finally {
            done()
        }
    }

    fun close() {
        handler.post {
            closeRequested = true
            try {
                gl?.close()
            } finally {
                gl = null
                thread.quitSafely()
            }
        }
    }

    private class Renderer {
        private val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val config: EGLConfig
        private val context: android.opengl.EGLContext
        private val idle: EGLSurface
        private val textureId: Int
        private val program: Int
        private val position: Int
        private val texCoordinates: Int
        private val textureTransform: Int
        private val vertices = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val coordinates = floats(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f)
        private var output: EGLSurface = EGL14.EGL_NO_SURFACE
        private var outputTexture: SurfaceTexture? = null
        private var outputWindow: Surface? = null
        private var encoder: EGLSurface = EGL14.EGL_NO_SURFACE
        private var recording: Recording? = null
        private val dimension = IntArray(1)
        private var motion: MotionSampler? = null
        private var correction: Stabilization? = null
        private var sampledAt = 0L

        private class MotionSampler(val surface: EGLSurface, val width: Int, val height: Int) {
            val estimator = VideoStabilizer(width, height)
            val pixels = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
        }

        val source: SurfaceTexture
        val input: Surface
        val textureMatrix = FloatArray(16)
        var width = 1
        var height = 1
        var hasFrame = false

        init {
            val version = IntArray(2)
            check(EGL14.eglInitialize(display, version, 0, version, 1)) { throw UiFailure(R.string.gl_failed) }
            val candidates = arrayOfNulls<EGLConfig>(1)
            val attributes = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                0x3142, 1, EGL14.EGL_NONE, // EGL_ANDROID_recordable
            )
            check(EGL14.eglChooseConfig(display, attributes, 0, candidates, 0, 1, dimension, 0))
            config = checkNotNull(candidates[0]) { throw UiFailure(R.string.egl_config_failed) }
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            idle = pbuffer(1, 1)
            current(idle)

            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            textureId = textures[0]
            val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
            GLES20.glBindTexture(target, textureId)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            source = SurfaceTexture(textureId)
            input = Surface(source)
            program = GLES20.glCreateProgram()
            val vertex = shader(GLES20.GL_VERTEX_SHADER, """
                attribute vec4 position;
                attribute vec4 coordinate;
                uniform mat4 textureTransform;
                varying vec2 uv;
                void main() {
                    gl_Position = position;
                    uv = (textureTransform * coordinate).xy;
                }
            """.trimIndent())
            val fragment = shader(GLES20.GL_FRAGMENT_SHADER, """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                uniform samplerExternalOES image;
                varying vec2 uv;
                void main() { gl_FragColor = vec4(texture2D(image, uv).rgb, 1.0); }
            """.trimIndent())
            GLES20.glAttachShader(program, vertex)
            GLES20.glAttachShader(program, fragment)
            GLES20.glLinkProgram(program)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, dimension, 0)
            check(dimension[0] != 0) { GLES20.glGetProgramInfoLog(program) }
            GLES20.glDeleteShader(vertex)
            GLES20.glDeleteShader(fragment)
            position = GLES20.glGetAttribLocation(program, "position")
            texCoordinates = GLES20.glGetAttribLocation(program, "coordinate")
            textureTransform = GLES20.glGetUniformLocation(program, "textureTransform")
        }

        private fun shader(type: Int, text: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, text)
            GLES20.glCompileShader(shader)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, dimension, 0)
            check(dimension[0] != 0) { GLES20.glGetShaderInfoLog(shader) }
            return shader
        }

        private fun current(surface: EGLSurface) {
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) {
                throw UiFailure(R.string.egl_surface_failed)
            }
        }

        private fun window(surface: Surface): EGLSurface {
            return EGL14.eglCreateWindowSurface(display, config, surface,
                intArrayOf(EGL14.EGL_NONE), 0).also {
                check(it != EGL14.EGL_NO_SURFACE) { throw UiFailure(R.string.egl_surface_failed) }
            }
        }

        private fun pbuffer(w: Int, h: Int) = EGL14.eglCreatePbufferSurface(display, config,
            intArrayOf(EGL14.EGL_WIDTH, w, EGL14.EGL_HEIGHT, h, EGL14.EGL_NONE), 0)

        fun attach(texture: SurfaceTexture) {
            detach(outputTexture)
            val surface = Surface(texture)
            try {
                output = window(surface)
                outputTexture = texture
                outputWindow = surface
            } catch (error: Exception) {
                surface.release()
                throw error
            }
        }

        fun detach(texture: SurfaceTexture?) {
            if (output == EGL14.EGL_NO_SURFACE || texture !== outputTexture) return
            current(idle)
            EGL14.eglDestroySurface(display, output)
            output = EGL14.EGL_NO_SURFACE
            outputWindow?.release()
            outputWindow = null
            outputTexture = null
        }

        private fun dimension(surface: EGLSurface, value: Int): Int {
            EGL14.eglQuerySurface(display, surface, value, dimension, 0)
            return dimension[0]
        }

        fun analyzeMotion(timeNanos: Long) {
            // Analyze at about 30 Hz on fast streams. Never read back a full webcam frame.
            if (timeNanos - sampledAt < 25_000_000L) return
            val sampler = motion ?: run {
                val longEdge = maxOf(width, height)
                val w = (144 * width / longEdge).coerceAtLeast(64)
                val h = (144 * height / longEdge).coerceAtLeast(64)
                val surface = pbuffer(w, h)
                check(surface != EGL14.EGL_NO_SURFACE)
                MotionSampler(surface, w, h).also { motion = it }
            }
            sampledAt = timeNanos
            try {
                current(sampler.surface)
                GLES20.glViewport(0, 0, sampler.width, sampler.height)
                drawTexture(untransformed)
                sampler.pixels.clear()
                GLES20.glReadPixels(0, 0, sampler.width, sampler.height,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, sampler.pixels)
                check(GLES20.glGetError() == GLES20.GL_NO_ERROR)
                val luminance = sampler.estimator.input
                for (i in luminance.indices) {
                    val pixel = sampler.pixels.getInt(i * 4)
                    val red = pixel and 255
                    val green = (pixel ushr 8) and 255
                    val blue = (pixel ushr 16) and 255
                    luminance[i] = ((77 * red + 150 * green + 29 * blue) shr 8).toByte()
                }
                correction = sampler.estimator.update(timeNanos)
            } finally {
                current(idle)
            }
        }

        fun resetMotion() {
            motion?.let { EGL14.eglDestroySurface(display, it.surface) }
            motion = null
            correction = null
            sampledAt = 0L
        }

        fun drawPreview(transform: ImageTransform) {
            if (output == EGL14.EGL_NO_SURFACE) return
            val w = dimension(output, EGL14.EGL_WIDTH)
            val h = dimension(output, EGL14.EGL_HEIGHT)
            if (w <= 0 || h <= 0) return
            current(output)
            try {
                draw(w, h, transform, stabilization = correction)
                EGL14.eglSwapBuffers(display, output)
            } finally {
                current(idle)
            }
        }

        fun startVideo(value: Recording) {
            check(recording == null)
            encoder = window(value.surface)
            recording = value
        }

        fun drawVideo(transform: ImageTransform) {
            val video = recording ?: return
            if (!hasFrame || !video.acceptingFrames) return
            current(encoder)
            try {
                draw(video.width, video.height, transform, stabilization = correction)
                val now = System.nanoTime()
                val timestamp = source.timestamp
                val frameTime = if (timestamp in (now - 500_000_000L)..now) timestamp else now
                EGLExt.eglPresentationTimeANDROID(display, encoder, (frameTime - video.originNanos).coerceAtLeast(0))
                check(EGL14.eglSwapBuffers(display, encoder)) { throw UiFailure(R.string.encoder_frames_failed) }
            } finally {
                current(idle)
            }
        }

        fun stopVideo() {
            if (encoder == EGL14.EGL_NO_SURFACE) return
            current(idle)
            EGL14.eglDestroySurface(display, encoder)
            encoder = EGL14.EGL_NO_SURFACE
            recording = null
        }

        fun photo(transform: ImageTransform): Bitmap {
            check(hasFrame) { throw UiFailure(R.string.frame_missing) }
            val w = if (transform.sideways) height else width
            val h = if (transform.sideways) width else height
            val photo = pbuffer(w, h)
            check(photo != EGL14.EGL_NO_SURFACE) { throw UiFailure(R.string.photo_resolution_unsupported) }
            return try {
                current(photo)
                // glReadPixels starts at the lower edge. Render upside down for Bitmap.
                draw(w, h, transform, upsideDown = true)
                val pixels = ByteBuffer.allocateDirect(w * h * 4)
                GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
                check(GLES20.glGetError() == GLES20.GL_NO_ERROR) { throw UiFailure(R.string.photo_read_failed) }
                createBitmap(w, h).apply { copyPixelsFromBuffer(pixels) }
            } finally {
                current(idle)
                EGL14.eglDestroySurface(display, photo)
            }
        }

        private fun draw(w: Int, h: Int, transform: ImageTransform, upsideDown: Boolean = false,
            stabilization: Stabilization? = null) {
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            if (!hasFrame) return
            val imageWidth = if (transform.sideways) height else width
            val imageHeight = if (transform.sideways) width else height
            val scale = min(w.toFloat() / imageWidth, h.toFloat() / imageHeight)
            val vw = (imageWidth * scale).toInt().coerceIn(1, w)
            val vh = (imageHeight * scale).toInt().coerceIn(1, h)
            GLES20.glViewport((w - vw) / 2, (h - vh) / 2, vw, vh)
            drawTexture(transform, upsideDown, stabilization)
        }

        private fun drawTexture(transform: ImageTransform, upsideDown: Boolean = false,
            stabilization: Stabilization? = null) {
            coordinates.clear()
            for (index in 0..3) {
                var x = (index % 2).toFloat()
                var y = (index / 2).toFloat()
                if (upsideDown) y = 1 - y
                if (transform.mirror) x = 1 - x
                val rawX = when (transform.rotation) {
                    90 -> 1 - y
                    180 -> 1 - x
                    270 -> y
                    else -> x
                }
                val rawY = when (transform.rotation) {
                    90 -> x
                    180 -> 1 - y
                    270 -> 1 - x
                    else -> y
                }
                if (stabilization == null) {
                    coordinates.put(rawX)
                    coordinates.put(rawY)
                } else {
                    coordinates.put(stabilization.offsetX + stabilization.scaleX * rawX + stabilization.skewX * rawY)
                    coordinates.put(stabilization.offsetY + stabilization.skewY * rawX + stabilization.scaleY * rawY)
                }
            }
            coordinates.flip()
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
            GLES20.glUniformMatrix4fv(textureTransform, 1, false, textureMatrix, 0)
            GLES20.glEnableVertexAttribArray(position)
            GLES20.glEnableVertexAttribArray(texCoordinates)
            GLES20.glVertexAttribPointer(position, 2, GLES20.GL_FLOAT, false, 0, vertices)
            GLES20.glVertexAttribPointer(texCoordinates, 2, GLES20.GL_FLOAT, false, 0, coordinates)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        }

        fun close() {
            stopVideo()
            detach(outputTexture)
            resetMotion()
            input.release()
            source.release()
            GLES20.glDeleteProgram(program)
            GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, idle)
            EGL14.eglDestroyContext(display, context)
            EGL14.eglTerminate(display)
            EGL14.eglReleaseThread()
        }

        private companion object {
            val untransformed = ImageTransform()

            fun floats(vararg values: Float) = ByteBuffer.allocateDirect(values.size * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(values); flip() }
        }
    }
}
