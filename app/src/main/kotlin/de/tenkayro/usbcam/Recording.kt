package de.tenkayro.usbcam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.roundToInt

internal interface AudioSink {
    fun offer(pcm: ShortArray, length: Int, firstSampleNanos: Long)
}

internal interface VideoSurfaceSink {
    val surface: Surface
    val width: Int
    val height: Int
    val originNanos: Long
    val acceptingFrames: Boolean
    val targetFps: Int get() = 0
}

internal class Recording(
    override val width: Int,
    override val height: Int,
    fps: Double,
    bitrate: Int,
    val sampleRate: Int?,
    output: FileDescriptor,
    private val failed: (Throwable) -> Unit,
) : VideoSurfaceSink, AudioSink {
    private val thread = HandlerThread("USBCam-Encoder")
    private val handler: Handler
    private val video: MediaCodec
    private var audio: MediaCodec? = null
    private val muxer: MediaMuxer
    override val surface: Surface
    override val originNanos = System.nanoTime()

    @Volatile override var acceptingFrames = true
        private set
    private val packets = ArrayBlockingQueue<Pcm>(24)
    private var lastPcmEnd = 0L
    private val videoOutput = Track()
    private val audioOutput = Track()
    private val pending = ArrayDeque<Sample>()
    private var pendingBytes = 0
    private var started = false
    private var eosQueued = false
    private var failure: Throwable? = null

    init {
        var videoCodec: MediaCodec? = null
        var input: Surface? = null
        try {
            val prepared = prepareVideo(width, height, fps.roundToInt().coerceAtLeast(1), bitrate)
            videoCodec = prepared.first
            input = prepared.second
            video = videoCodec
            surface = input
            if (sampleRate != null) {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1)
                format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                format.setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4096)
                audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    // Assign before configure so a failing codec is released.
                    audio = this
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }
            muxer = MediaMuxer(output, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (error: Exception) {
            runCatching { audio?.release() }
            runCatching { input?.release() }
            runCatching { videoCodec?.release() }
            throw error
        }

        thread.start()
        handler = Handler(thread.looper)
        handler.post(::pump)
    }

    private data class Pcm(val bytes: ShortArray, val timeUs: Long)
    private data class Sample(val track: Track, val bytes: ByteBuffer, val info: MediaCodec.BufferInfo)
    private class Track {
        var index = -1
        var done = false
        var samples = 0
        var lastTime = -1L
        val info = MediaCodec.BufferInfo()
    }

    override fun offer(pcm: ShortArray, length: Int, firstSampleNanos: Long) {
        if (!acceptingFrames || sampleRate == null) return
        val skip = (((originNanos - firstSampleNanos).coerceAtLeast(0) * sampleRate) / 1_000_000_000)
            .coerceAtMost(length.toLong()).toInt()
        if (skip == length) return
        val timestamp = (firstSampleNanos - originNanos) / 1000 + skip * 1_000_000L / sampleRate
        if (!packets.offer(Pcm(pcm.copyOfRange(skip, length), timestamp.coerceAtLeast(0)))) {
            handler.post { fail(UiFailure(R.string.audio_encoder_slow)) }
        }
    }

    private fun pump() {
        if (failure != null || !acceptingFrames) return
        try {
            drain(video, videoOutput)
            audio?.let {
                feedAudio(it)
                drain(it, audioOutput)
            }
            handler.postDelayed(::pump, 8)
        } catch (error: Exception) {
            fail(error)
        }
    }

    private fun fail(error: Throwable) {
        if (failure != null) return
        failure = error
        acceptingFrames = false
        failed(error)
    }

    private fun feedAudio(codec: MediaCodec, ending: Boolean = false) {
        val rate = checkNotNull(sampleRate)
        while (packets.isNotEmpty() || (ending && !eosQueued)) {
            val index = codec.dequeueInputBuffer(0)
            if (index < 0) return
            val packet = packets.poll()
            if (packet == null) {
                codec.queueInputBuffer(index, 0, 0, lastPcmEnd, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                eosQueued = true
                return
            }
            val buffer = checkNotNull(codec.getInputBuffer(index))
            buffer.clear()
            buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(packet.bytes)
            val audioTimestamp = maxOf(packet.timeUs, lastPcmEnd)
            lastPcmEnd = audioTimestamp + packet.bytes.size * 1_000_000L / rate
            codec.queueInputBuffer(index, 0, packet.bytes.size * 2, audioTimestamp, 0)
        }
    }

    private fun drain(codec: MediaCodec, track: Track) {
        repeat(24) {
            val info = track.info
            when (val index = codec.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(track.index < 0)
                    track.index = muxer.addTrack(codec.outputFormat)
                    if (!started && videoOutput.index >= 0 && (audio == null || audioOutput.index >= 0)) {
                        muxer.start()
                        started = true
                        while (pending.isNotEmpty()) {
                            val sample = pending.removeFirst()
                            write(sample.track, sample.bytes, sample.info)
                        }
                        pendingBytes = 0
                    }
                }
                in 0..Int.MAX_VALUE -> {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val buffer = checkNotNull(codec.getOutputBuffer(index))
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            if (started) write(track, buffer, info)
                            else {
                                pendingBytes += info.size
                                check(pendingBytes <= 12 * 1024 * 1024) { throw UiFailure(R.string.track_start_failed) }
                                val copy = ByteBuffer.allocateDirect(info.size).apply { put(buffer); flip() }
                                val metadata = MediaCodec.BufferInfo().apply {
                                    set(0, copy.remaining(), info.presentationTimeUs, info.flags)
                                }
                                pending.add(Sample(track, copy, metadata))
                            }
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) track.done = true
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                }
            }
        }
    }

    private fun write(track: Track, bytes: ByteBuffer, info: MediaCodec.BufferInfo) {
        info.presentationTimeUs = maxOf(track.lastTime + 1, info.presentationTimeUs)
        muxer.writeSampleData(track.index, bytes, info)
        track.lastTime = info.presentationTimeUs
        track.samples++
    }

    // Detach the EGL surface and disconnect the PCM producer before calling this.
    fun finish(done: (Result<Unit>) -> Unit) {
        acceptingFrames = false
        handler.post {
            val outcome = runCatching {
                failure?.let { throw it }
                video.signalEndOfInputStream()
                val deadline = System.nanoTime() + 2_500_000_000L
                while (!videoOutput.done || (audio != null && !audioOutput.done)) {
                    drain(video, videoOutput)
                    audio?.let {
                        feedAudio(it, ending = true)
                        drain(it, audioOutput)
                    }
                    check(System.nanoTime() < deadline) { throw UiFailure(R.string.encoder_finish_failed) }
                    if (!videoOutput.done || (audio != null && !audioOutput.done)) Thread.sleep(5)
                }
                check(started && videoOutput.samples > 0 && (audio == null || audioOutput.samples > 0)) {
                    throw UiFailure(R.string.track_incomplete)
                }
                muxer.stop()
            }
            runCatching { surface.release() }
            runCatching { video.release() }
            runCatching { audio?.release() }
            runCatching { muxer.release() }
            done(outcome)
            thread.quitSafely()
        }
    }

    companion object {
        internal fun prepareVideo(
            w: Int,
            h: Int,
            fps: Int,
            bitrate: Int,
            iFrameInterval: Int = 1,
            preferCbr: Boolean = false,
        ): Pair<MediaCodec, Surface> {
            val mime = MediaFormat.MIMETYPE_VIDEO_AVC
            val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, true) } }
                .sortedByDescending { it.isHardwareAccelerated }
            for (info in encoders) {
                val caps = info.getCapabilitiesForType(mime)
                val limits = caps.videoCapabilities ?: continue
                if (!limits.areSizeAndRateSupported(w, h, fps.toDouble()) ||
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface !in caps.colorFormats) continue
                val format = MediaFormat.createVideoFormat(mime, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate.coerceIn(limits.bitrateRange.lower, limits.bitrateRange.upper))
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval.coerceAtLeast(1))
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                    if (preferCbr && caps.encoderCapabilities?.isBitrateModeSupported(
                            MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true) {
                        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
                    }
                }
                val codec = runCatching { MediaCodec.createByCodecName(info.name) }.getOrNull() ?: continue
                var surface: Surface? = null
                try {
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    surface = codec.createInputSurface()
                    codec.start()
                    return codec to surface
                } catch (_: Exception) {
                    surface?.release()
                    runCatching { codec.release() }
                }
            }
            throw UiFailure(R.string.encoder_unsupported)
        }
    }
}
