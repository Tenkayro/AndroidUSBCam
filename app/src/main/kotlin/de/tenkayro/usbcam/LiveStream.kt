package de.tenkayro.usbcam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.pedro.common.AudioCodec
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.rtmp.rtmp.RtmpClient
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue

internal class LiveStream(
    override val width: Int,
    override val height: Int,
    fps: Int,
    videoBitrateBps: Int,
    audioBitrateBps: Int,
    keyframeIntervalSec: Int,
    val sampleRate: Int?,
    url: String,
    private val onStatus: (StreamStatus) -> Unit,
    private val onBitrate: (Long) -> Unit,
    private val failed: (Throwable) -> Unit,
) : VideoSurfaceSink, AudioSink {
    private val thread = HandlerThread("USBCam-Stream")
    private val handler: Handler
    private val video: MediaCodec
    private var audio: MediaCodec? = null
    override val surface: Surface
    override val originNanos = System.nanoTime()
    override val targetFps = fps

    @Volatile override var acceptingFrames = true
        private set
    private val packets = ArrayBlockingQueue<Pcm>(32)
    private var lastPcmEnd = 0L
    private val videoInfo = MediaCodec.BufferInfo()
    private val audioInfo = MediaCodec.BufferInfo()
    private var videoInfoSent = false
    private var lastVideoTimeUs = -1L
    private var lastAudioTimeUs = -1L
    private var connected = false
    private var stopped = false
    private var failure: Throwable? = null
    private val rtmp: RtmpClient

    private data class Pcm(val samples: ShortArray, val timeUs: Long)

    init {
        var videoCodec: MediaCodec? = null
        var input: Surface? = null
        try {
            val prepared = Recording.prepareVideo(
                w = width,
                h = height,
                fps = fps.coerceAtLeast(1),
                bitrate = videoBitrateBps,
                iFrameInterval = keyframeIntervalSec,
                preferCbr = true,
            )
            videoCodec = prepared.first
            input = prepared.second
            video = videoCodec
            surface = input
            if (sampleRate != null) {
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1)
                format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                format.setInteger(MediaFormat.KEY_BIT_RATE, audioBitrateBps.coerceIn(32_000, 320_000))
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 8192)
                audio = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    audio = this
                    configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    start()
                }
            }
        } catch (error: Exception) {
            runCatching { audio?.release() }
            runCatching { input?.release() }
            runCatching { videoCodec?.release() }
            throw error
        }

        thread.start()
        handler = Handler(thread.looper)
        rtmp = RtmpClient(object : ConnectChecker {
            override fun onConnectionStarted(url: String) {
                handler.post {
                    if (!stopped && failure == null) onStatus(StreamStatus.CONNECTING)
                }
            }

            override fun onConnectionSuccess() {
                handler.post {
                    if (stopped || failure != null) return@post
                    connected = true
                    val sync = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                    runCatching { video.setParameters(sync) }
                    onStatus(StreamStatus.LIVE)
                }
            }

            override fun onConnectionFailed(reason: String) {
                handler.post {
                    if (stopped || failure != null) return@post
                    connected = false
                    Log.w(TAG, "RTMP connection failed: $reason")
                    if (rtmp.shouldRetry(reason)) {
                        onStatus(StreamStatus.RECONNECTING)
                        rtmp.reConnect(2_000L)
                    } else {
                        fail(UiFailure(R.string.stream_failed))
                    }
                }
            }

            override fun onNewBitrate(bitrate: Long) {
                if (!stopped && failure == null) onBitrate(bitrate)
            }

            override fun onDisconnect() {
                handler.post { connected = false }
            }

            override fun onAuthError() {
                handler.post {
                    if (stopped || failure != null) return@post
                    connected = false
                    fail(UiFailure(R.string.stream_auth_failed))
                }
            }

            override fun onAuthSuccess() = Unit
        }).apply {
            setVideoCodec(VideoCodec.H264)
            setAudioCodec(AudioCodec.AAC)
            setVideoResolution(width, height)
            setFps(fps.coerceAtLeast(1))
            setReTries(3)
            tlsHostVerification = true
            if (sampleRate != null) {
                setAudioInfo(sampleRate, false)
                setOnlyVideo(false)
            } else {
                setOnlyVideo(true)
            }
        }

        handler.post {
            if (!stopped && failure == null) {
                rtmp.connect(url)
                pump()
            }
        }
    }

    override fun offer(pcm: ShortArray, length: Int, firstSampleNanos: Long) {
        if (!acceptingFrames || sampleRate == null) return
        val skip = (((originNanos - firstSampleNanos).coerceAtLeast(0) * sampleRate) / 1_000_000_000)
            .coerceAtMost(length.toLong()).toInt()
        if (skip == length) return
        val timestamp = (firstSampleNanos - originNanos) / 1000 + skip * 1_000_000L / sampleRate
        packets.offer(Pcm(pcm.copyOfRange(skip, length), timestamp.coerceAtLeast(0)))
    }

    private fun pump() {
        if (stopped || failure != null || !acceptingFrames) return
        try {
            drainVideo()
            audio?.let {
                feedAudio(it)
                drainAudio(it)
            }
            handler.postDelayed(::pump, 8)
        } catch (error: Exception) {
            fail(error)
        }
    }

    private fun feedAudio(codec: MediaCodec) {
        val rate = checkNotNull(sampleRate)
        while (packets.isNotEmpty()) {
            val index = codec.dequeueInputBuffer(0)
            if (index < 0) return
            val packet = packets.poll() ?: return
            val buffer = checkNotNull(codec.getInputBuffer(index))
            buffer.clear()
            buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(packet.samples)
            val audioTimestamp = maxOf(packet.timeUs, lastPcmEnd)
            lastPcmEnd = audioTimestamp + packet.samples.size * 1_000_000L / rate
            codec.queueInputBuffer(index, 0, packet.samples.size * 2, audioTimestamp, 0)
        }
    }

    private fun drainVideo() {
        repeat(24) {
            when (val index = video.dequeueOutputBuffer(videoInfo, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> sendVideoConfig(video.outputFormat)
                in 0..Int.MAX_VALUE -> {
                    try {
                        if (videoInfo.size > 0) {
                            val buffer = checkNotNull(video.getOutputBuffer(index))
                            buffer.position(videoInfo.offset)
                            buffer.limit(videoInfo.offset + videoInfo.size)
                            if (videoInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                if (!videoInfoSent) {
                                    val bytes = ByteArray(videoInfo.size)
                                    buffer.get(bytes)
                                    extractAnnexBSpsPps(bytes)?.let { (sps, pps) ->
                                        rtmp.setVideoInfo(sps, pps, null)
                                        videoInfoSent = true
                                    }
                                }
                            } else if (connected && videoInfoSent) {
                                val copy = ByteBuffer.allocateDirect(videoInfo.size).apply { put(buffer); flip() }
                                val pts = maxOf(lastVideoTimeUs + 1, videoInfo.presentationTimeUs.coerceAtLeast(0L))
                                lastVideoTimeUs = pts
                                val meta = MediaCodec.BufferInfo().apply {
                                    set(0, copy.remaining(), pts, videoInfo.flags)
                                }
                                rtmp.sendVideo(copy, meta)
                            }
                        }
                    } finally {
                        video.releaseOutputBuffer(index, false)
                    }
                }
            }
        }
    }

    private fun drainAudio(codec: MediaCodec) {
        repeat(24) {
            when (val index = codec.dequeueOutputBuffer(audioInfo, 0)) {
                MediaCodec.INFO_TRY_AGAIN_LATER -> return
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                in 0..Int.MAX_VALUE -> {
                    try {
                        if (connected && videoInfoSent && audioInfo.size > 0 &&
                            audioInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            val buffer = checkNotNull(codec.getOutputBuffer(index))
                            buffer.position(audioInfo.offset)
                            buffer.limit(audioInfo.offset + audioInfo.size)
                            val copy = ByteBuffer.allocateDirect(audioInfo.size).apply { put(buffer); flip() }
                            val pts = maxOf(lastAudioTimeUs + 1, audioInfo.presentationTimeUs.coerceAtLeast(0L))
                            lastAudioTimeUs = pts
                            val meta = MediaCodec.BufferInfo().apply {
                                set(0, copy.remaining(), pts, audioInfo.flags)
                            }
                            rtmp.sendAudio(copy, meta)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                }
            }
        }
    }

    private fun sendVideoConfig(format: MediaFormat) {
        val csd0 = format.getByteBuffer("csd-0")
        val csd1 = format.getByteBuffer("csd-1")
        if (csd0 != null && csd1 != null) {
            val spsBytes = ByteArray(csd0.remaining()).also { csd0.duplicate().get(it) }
            val ppsBytes = ByteArray(csd1.remaining()).also { csd1.duplicate().get(it) }
            rtmp.setVideoInfo(ByteBuffer.wrap(spsBytes), ByteBuffer.wrap(ppsBytes), null)
            videoInfoSent = true
            return
        }
        if (csd0 != null) {
            val bytes = ByteArray(csd0.remaining()).also { csd0.duplicate().get(it) }
            extractAnnexBSpsPps(bytes)?.let { (sps, pps) ->
                rtmp.setVideoInfo(sps, pps, null)
                videoInfoSent = true
            }
        }
    }

    private fun fail(error: Throwable) {
        if (failure != null) return
        failure = error
        acceptingFrames = false
        failed(error)
    }

    fun finish(done: () -> Unit = {}) {
        acceptingFrames = false
        handler.post {
            stopped = true
            connected = false
            runCatching { rtmp.disconnect() }
            runCatching { surface.release() }
            runCatching { video.release() }
            runCatching { audio?.release() }
            done()
            thread.quitSafely()
        }
    }
}
