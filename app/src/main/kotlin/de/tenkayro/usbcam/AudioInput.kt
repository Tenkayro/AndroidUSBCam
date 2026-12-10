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

internal data class AudioEndpoint(val id: Int, val type: Int, val address: String)

internal fun pickBuiltInMicIndex(endpoints: List<AudioEndpoint>): Int =
    endpoints.indices
        .filter { endpoints[it].type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        .minWithOrNull(
            compareBy<Int> { !endpoints[it].address.equals("bottom", ignoreCase = true) }
                .thenBy { endpoints[it].address.isNotBlank() }
                .thenBy { endpoints[it].id }
        ) ?: -1

internal fun matchesExpectedRoute(expectedType: Int, expectedId: Int, routed: List<AudioEndpoint>): Boolean {
    if (routed.isEmpty()) return false
    if (expectedType == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
        return routed.all { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }
    return routed.any { it.id == expectedId } && routed.all { it.type == expectedType }
}

internal fun audioSourcesForDeviceType(deviceType: Int): List<Int> =
    if (deviceType == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
        listOf(
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
        )
    } else {
        listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.MIC,
        )
    }

internal fun AudioDeviceInfo.toEndpoint(): AudioEndpoint = AudioEndpoint(id, type, address)

internal class AudioInput(
    context: Context,
    private val device: AudioDeviceInfo,
    private val level: (Float) -> Unit,
    private val playbackFailed: (Throwable) -> Unit,
    private val failed: (Throwable) -> Unit,
) {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val sources = audioSourcesForDeviceType(device.type)
    private var sourceIndex: Int
    @Volatile private var capture: AudioRecord
    val sampleRate: Int

    @Volatile var sink: AudioSink? = null
    @Volatile var play = false
    @Volatile var volume = .5f
    @Volatile var noiseSuppression = false
    @Volatile private var running = true
    private val reader: Thread

    init {
        val created = createRecord(appContext, device, sources)
        capture = created.record
        sourceIndex = created.sourceIndex
        sampleRate = created.record.sampleRate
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
        var noiseFilter: AudioNoiseFilter? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val samples = ShortArray(sampleRate / 50)
            val timestamp = AudioTimestamp()
            var attemptStartedAt = System.nanoTime()
            var readFrames = 0L
            var lastLevel = attemptStartedAt
            var confirmed = false
            while (running) {
                val activeCapture = capture
                val before = hasExpectedRoute(activeCapture)
                val count = activeCapture.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                val now = System.nanoTime()
                if (!running) break
                check(count > 0) { throw UiFailure(R.string.microphone_no_audio) }
                val first = readFrames
                readFrames += count
                val after = hasExpectedRoute(activeCapture)
                if (!before || !after) {
                    if (!confirmed && now - attemptStartedAt >= 350_000_000L && sourceIndex + 1 < sources.size) {
                        if (tryNextAudioSource()) {
                            attemptStartedAt = System.nanoTime()
                            readFrames = 0L
                            continue
                        }
                    }
                    check(!confirmed && now - attemptStartedAt < 850_000_000L) {
                        throw UiFailure(R.string.microphone_wrong_route)
                    }
                    continue
                }
                confirmed = true
                val firstSample = if (activeCapture.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == 0) {
                    timestamp.nanoTime + (first - timestamp.framePosition) * 1_000_000_000L / sampleRate
                } else {
                    now - count * 1_000_000_000L / sampleRate
                }
                if (noiseSuppression) {
                    val activeFilter = noiseFilter ?: runCatching { AudioNoiseFilter(sampleRate) }
                        .getOrNull()
                        ?.also { noiseFilter = it }
                    activeFilter?.process(samples, count)
                } else if (noiseFilter != null) {
                    noiseFilter.close()
                    noiseFilter = null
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
            noiseFilter?.close()
            output?.release()
            synchronized(lock) {
                running = false
                capture.release()
            }
        }
    }

    private fun tryNextAudioSource(): Boolean {
        for (nextIndex in (sourceIndex + 1) until sources.size) {
            val nextRecord = openRecordForSource(appContext, device, sources[nextIndex], sampleRate) ?: continue
            val started = runCatching {
                nextRecord.startRecording()
                nextRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING
            }.getOrDefault(false)
            if (!started) {
                nextRecord.release()
                continue
            }
            synchronized(lock) {
                if (!running) {
                    runCatching { nextRecord.stop() }
                    nextRecord.release()
                    return false
                }
                val previous = capture
                capture = nextRecord
                sourceIndex = nextIndex
                runCatching { previous.stop() }
                previous.release()
                return true
            }
        }
        return false
    }

    fun close() {
        synchronized(lock) {
            if (!running) return
            running = false
            sink = null
            runCatching { capture.stop() }
        }
    }

    private fun hasExpectedRoute(record: AudioRecord): Boolean {
        val routed = if (Build.VERSION.SDK_INT >= 36) {
            record.routedDevices.map { it.toEndpoint() }
        } else {
            listOfNotNull(record.routedDevice?.toEndpoint())
        }
        return matchesExpectedRoute(device.type, device.id, routed)
    }

    private data class CreatedRecord(val record: AudioRecord, val sourceIndex: Int)

    companion object {
        @SuppressLint("MissingPermission")
        private fun openRecordForSource(
            context: Context,
            device: AudioDeviceInfo,
            source: Int,
            rate: Int,
        ): AudioRecord? {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                return null
            }
            val size = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (size <= 0) return null
            val record = runCatching {
                AudioRecord.Builder()
                    .setAudioSource(source)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(size, rate / 10))
                    .build()
            }.getOrNull() ?: return null
            if (record.state == AudioRecord.STATE_INITIALIZED && record.setPreferredDevice(device)) return record
            record.release()
            return null
        }

        private fun createRecord(
            context: Context,
            device: AudioDeviceInfo,
            sources: List<Int>,
        ): CreatedRecord {
            check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                throw UiFailure(R.string.audio_permission_missing)
            }
            val declared = device.sampleRates.toSet()
            val rates = (listOf(48_000, 44_100, 32_000, 16_000) + declared).distinct()
                .filter { it in 8_000..96_000 && (declared.isEmpty() || it in declared) }
            for (rate in rates) {
                for (index in sources.indices) {
                    val record = openRecordForSource(context, device, sources[index], rate)
                    if (record != null) return CreatedRecord(record, index)
                }
            }
            throw UiFailure(R.string.audio_format_unsupported)
        }

        private fun openOutput(rate: Int): AudioTrack {
            val size = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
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
