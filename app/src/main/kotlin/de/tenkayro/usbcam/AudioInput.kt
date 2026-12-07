package de.tenkayro.usbcam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

internal class AudioInput(
    context: Context,
    private val device: AudioDeviceInfo,
    private val level: (Float) -> Unit,
    private val playbackFailed: (Throwable) -> Unit,
    private val failed: (Throwable) -> Unit,
) {
    private val capture = createRecord(context, device)
    val sampleRate = capture.sampleRate

    @Volatile var sink: Recording? = null
    @Volatile var play = false
    @Volatile var volume = .5f
    @Volatile private var running = true
    private val reader: Thread

    init {
        try {
            capture.startRecording()
            check(capture.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                throw UiFailure(R.string.microphone_busy)
            }
            reader = thread(name = "USBCam-Audio") { read() }
        } catch (error: Exception) {
            capture.release()
            throw error
        }
    }

    private fun read() {
        var output: AudioTrack? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val samples = ShortArray(sampleRate / 50)
            val timestamp = AudioTimestamp()
            val openedAt = System.nanoTime()
            var readFrames = 0L
            var lastLevel = openedAt
            var confirmed = false
            while (running) {
                val before = hasExpectedRoute()
                val count = capture.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                val now = System.nanoTime()
                if (!running) break
                check(count > 0) { throw UiFailure(R.string.microphone_no_audio) }
                val first = readFrames
                readFrames += count
                val after = hasExpectedRoute()
                if (!before || !after) {
                    check(!confirmed && now - openedAt < 850_000_000L) {
                        throw UiFailure(R.string.microphone_wrong_route)
                    }
                    continue
                }
                confirmed = true
                val firstSample = if (capture.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == 0) {
                    timestamp.nanoTime + (first - timestamp.framePosition) * 1_000_000_000L / sampleRate
                } else {
                    now - count * 1_000_000_000L / sampleRate
                }
                sink?.offer(samples, count, firstSample)
                if (play) {
                    try {
                        val track = output ?: openOutput(sampleRate).also { output = it }
                        track.setVolume(volume)
                        check(track.write(samples, 0, count, AudioTrack.WRITE_NON_BLOCKING) >= 0) {
                            throw UiFailure(R.string.audio_output_ended)
                        }
                    } catch (error: Exception) {
                        output?.release()
                        output = null
                        play = false
                        playbackFailed(error)
                    }
                } else if (output != null) {
                    output.release()
                    output = null
                }
                if (now - lastLevel >= 65_000_000L) {
                    var sum = 0.0
                    for (i in 0 until count) {
                        val sample = samples[i] / 32768.0
                        sum += sample * sample
                    }
                    val rms = sqrt(sum / count).coerceAtLeast(.0001)
                    level(((20 * log10(rms) + 60) / 60).toFloat().coerceIn(0f, 1f))
                    lastLevel = now
                }
            }
        } catch (error: Exception) {
            if (running) failed(error)
        } finally {
            output?.release()
            synchronized(capture) {
                running = false
                capture.release()
            }
        }
    }

    fun close() {
        synchronized(capture) {
            if (!running) return
            running = false
            sink = null
            runCatching { capture.stop() }
        }
    }

    private fun hasExpectedRoute(): Boolean =
        if (Build.VERSION.SDK_INT >= 36) capture.routedDevices.let { routes ->
            routes.size == 1 && routes.single().id == device.id
        } else capture.routedDevice?.id == device.id

    companion object {
        @SuppressLint("MissingPermission")
        private fun createRecord(context: Context, device: AudioDeviceInfo): AudioRecord {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                throw UiFailure(R.string.audio_permission_missing)
            }
            val declared = device.sampleRates.toSet()
            val rates = (listOf(48_000, 44_100, 32_000, 16_000) + declared).distinct()
                .filter { it in 8_000..96_000 && (declared.isEmpty() || it in declared) }
            for (rate in rates) {
                val size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (size <= 0) continue
                val record = runCatching {
                    AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                        .setBufferSizeInBytes(maxOf(size, rate / 10)).build()
                }.getOrNull() ?: continue
                if (record.state == AudioRecord.STATE_INITIALIZED && record.setPreferredDevice(device)) return record
                record.release()
            }
            throw UiFailure(R.string.audio_format_unsupported)
        }

        private fun openOutput(rate: Int): AudioTrack {
            val size = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(maxOf(size, rate / 20))
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            try {
                track.play()
                return track
            } catch (error: Exception) {
                track.release()
                throw error
            }
        }
    }
}
