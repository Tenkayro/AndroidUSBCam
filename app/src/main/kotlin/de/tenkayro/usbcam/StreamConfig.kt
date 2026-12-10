package de.tenkayro.usbcam

import android.content.SharedPreferences
import androidx.core.content.edit
import java.net.URI
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal enum class StreamPreset(val defaultUrl: String) {
    TWITCH("rtmps://ingest.global-contribute.live-video.net/app"),
    YOUTUBE("rtmps://a.rtmps.youtube.com/live2"),
    CUSTOM(""),
}

internal enum class StreamResolution(val width: Int, val height: Int) {
    MATCH_CAMERA(0, 0),
    P1080(1920, 1080),
    P720(1280, 720),
    P480(854, 480),
}

internal enum class StreamStatus { OFF, CONNECTING, LIVE, RECONNECTING }

internal data class StreamConfig(
    val preset: StreamPreset = StreamPreset.TWITCH,
    val serverUrl: String = StreamPreset.TWITCH.defaultUrl,
    val streamKey: String = "",
    val resolution: StreamResolution = StreamResolution.MATCH_CAMERA,
    val fps: Int = 30,
    val videoBitrateKbps: Int = 4500,
    val audioBitrateKbps: Int = 128,
    val keyframeIntervalSec: Int = 2,
    val includeAudio: Boolean = true,
) {
    fun save(prefs: SharedPreferences) {
        prefs.edit {
            putString("preset", preset.name)
            putString("serverUrl", serverUrl)
            putString("streamKey", streamKey)
            putString("resolution", resolution.name)
            putInt("fps", fps)
            putInt("videoBitrateKbps", videoBitrateKbps)
            putInt("audioBitrateKbps", audioBitrateKbps)
            putInt("keyframeIntervalSec", keyframeIntervalSec)
            putBoolean("includeAudio", includeAudio)
        }
    }

    companion object {
        val fpsChoices = listOf(0, 24, 30, 60)
        val audioBitrateChoices = listOf(64, 96, 128, 160, 192)
        val keyframeChoices = listOf(1, 2, 3, 4)

        fun load(prefs: SharedPreferences): StreamConfig {
            val presetName = prefs.getString("preset", null)
            val preset = StreamPreset.entries.firstOrNull { it.name == presetName } ?: StreamPreset.TWITCH
            val resolutionName = prefs.getString("resolution", null)
            val resolution = StreamResolution.entries.firstOrNull { it.name == resolutionName } ?: StreamResolution.MATCH_CAMERA
            val fps = prefs.getInt("fps", 30).let { if (it in fpsChoices) it else 30 }
            val videoBitrate = prefs.getInt("videoBitrateKbps", 4500).coerceIn(500, 12_000)
            val audioBitrate = prefs.getInt("audioBitrateKbps", 128).let { if (it in audioBitrateChoices) it else 128 }
            val keyframe = prefs.getInt("keyframeIntervalSec", 2).let { if (it in keyframeChoices) it else 2 }
            return StreamConfig(
                preset = preset,
                serverUrl = prefs.getString("serverUrl", preset.defaultUrl) ?: preset.defaultUrl,
                streamKey = prefs.getString("streamKey", "") ?: "",
                resolution = resolution,
                fps = fps,
                videoBitrateKbps = videoBitrate,
                audioBitrateKbps = audioBitrate,
                keyframeIntervalSec = keyframe,
                includeAudio = prefs.getBoolean("includeAudio", true),
            )
        }
    }
}

private val supportedSchemes = setOf("rtmp", "rtmps", "rtmpt", "rtmpts")

internal fun buildStreamUrl(serverUrl: String, streamKey: String): String? {
    val base = serverUrl.trim()
    val key = streamKey.trim()
    if (base.isEmpty()) return null
    val uri = runCatching { URI.create(base) }.getOrNull() ?: return null
    val scheme = uri.scheme?.lowercase() ?: return null
    if (scheme !in supportedSchemes || uri.host.isNullOrBlank()) return null

    if (key.isEmpty()) {
        val path = uri.path?.trim('/') ?: ""
        return if (path.isEmpty()) null else base.trimEnd('/')
    }
    return "${base.trimEnd('/')}/${key.trimStart('/')}"
}

internal fun resolveStreamDimensions(
    resolution: StreamResolution,
    cameraWidth: Int,
    cameraHeight: Int,
    sideways: Boolean,
): Pair<Int, Int> {
    val rawW: Int
    val rawH: Int
    if (resolution == StreamResolution.MATCH_CAMERA) {
        rawW = if (sideways) cameraHeight else cameraWidth
        rawH = if (sideways) cameraWidth else cameraHeight
    } else {
        rawW = if (sideways) resolution.height else resolution.width
        rawH = if (sideways) resolution.width else resolution.height
    }
    val evenW = (rawW and 1.inv()).coerceAtLeast(16)
    val evenH = (rawH and 1.inv()).coerceAtLeast(16)
    return evenW to evenH
}

internal fun resolveStreamFps(requestedFps: Int, cameraFps: Double): Int {
    val camera = cameraFps.roundToInt().coerceAtLeast(1)
    return if (requestedFps <= 0) camera else minOf(requestedFps, camera)
}

internal fun extractAnnexBSpsPps(csd: ByteArray): Pair<ByteBuffer, ByteBuffer>? {
    val starts = mutableListOf<Pair<Int, Int>>()
    var i = 0
    while (i + 2 < csd.size) {
        if (csd[i] == 0.toByte() && csd[i + 1] == 0.toByte()) {
            if (csd[i + 2] == 1.toByte()) {
                starts.add(i to 3)
                i += 3
                continue
            } else if (i + 3 < csd.size && csd[i + 2] == 0.toByte() && csd[i + 3] == 1.toByte()) {
                starts.add(i to 4)
                i += 4
                continue
            }
        }
        i++
    }
    if (starts.isEmpty()) return null

    var sps: ByteArray? = null
    var pps: ByteArray? = null
    for (idx in starts.indices) {
        val (offset, codeLen) = starts[idx]
        val nalStart = offset + codeLen
        val nalEnd = if (idx + 1 < starts.size) starts[idx + 1].first else csd.size
        if (nalStart >= nalEnd) continue
        val nalType = csd[nalStart].toInt() and 0x1F
        if (nalType == 7 && sps == null) {
            sps = csd.copyOfRange(nalStart, nalEnd)
        } else if (nalType == 8 && pps == null) {
            pps = csd.copyOfRange(nalStart, nalEnd)
        }
    }
    val foundSps = sps ?: return null
    val foundPps = pps ?: return null
    return ByteBuffer.wrap(foundSps) to ByteBuffer.wrap(foundPps)
}
