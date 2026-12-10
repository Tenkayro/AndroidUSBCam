package de.tenkayro.usbcam

import android.content.SharedPreferences
import androidx.core.content.edit
import de.tenkayro.usbcam.uvc.StreamMode
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val AUDIO_AUTO = "auto"
internal const val AUDIO_PHONE = "phone"

internal data class CameraOptions(
    val mode: String? = null,
    val transform: ImageTransform = ImageTransform(),
    val bitrate: Int = 0,
    val jpegQuality: Int = 94,
    val audio: String = AUDIO_AUTO,
    val muted: Boolean = false,
    val monitor: Boolean = false,
    val volume: Float = .5f,
    val noiseSuppression: Boolean = false,
) {
    fun save(prefs: SharedPreferences) {
        prefs.edit {
            putString("mode", mode)
            putBoolean("mirror", transform.mirror)
            putInt("rotation", transform.rotation)
            putInt("bitrate", bitrate)
            putInt("jpegQuality", jpegQuality)
            putString("audio", audio)
            putBoolean("muted", muted)
            putBoolean("monitor", monitor)
            putFloat("volume", volume)
            putBoolean("noiseSuppression", noiseSuppression)
        }
    }

    companion object {
        fun load(prefs: SharedPreferences) = CameraOptions(
            prefs.getString("mode", null),
            ImageTransform(prefs.getInt("rotation", 0), prefs.getBoolean("mirror", false)),
            prefs.getInt("bitrate", 0), prefs.getInt("jpegQuality", 94),
            prefs.getString("audio", AUDIO_AUTO) ?: AUDIO_AUTO,
            prefs.getBoolean("muted", false), prefs.getBoolean("monitor", false),
            prefs.getFloat("volume", .5f),
            prefs.getBoolean("noiseSuppression", false),
        )
    }
}

internal fun usableModes(modes: List<StreamMode>): List<StreamMode> {
    val filtered = modes.filter { mode ->
        mode.fps >= 5.0 && (mode.mjpeg || mode.width.toLong() * mode.height.toLong() * 2L <= 16L * 1024L * 1024L)
    }
    return filtered.ifEmpty { modes }
}

internal fun resolutionGroups(modes: List<StreamMode>): List<List<StreamMode>> {
    return modes.groupBy { Triple(it.width, it.height, it.mjpeg) }.values
        .map { group -> group.sortedByDescending { it.fps } }
        .sortedWith(
            compareByDescending<List<StreamMode>> { it.first().width * it.first().height }
                .thenByDescending { it.first().fps }
                .thenByDescending { it.first().mjpeg }
        )
}

internal fun resolutionCandidates(group: List<StreamMode>, currentFps: Double): List<StreamMode> {
    return group.sortedWith(
        compareBy<StreamMode> { (abs(it.fps - currentFps) * 20.0).roundToInt() }
            .thenBy { it.fps < 15.0 }
            .thenByDescending { it.fps }
    )
}

internal fun preferredModes(modes: List<StreamMode>, saved: String?): List<StreamMode> {
    return modes.sortedWith(compareBy<StreamMode> { it.preferenceKey != saved }
        .thenBy { it.width > 1280 || it.height > 720 }
        .thenBy { it.fps < 14 || it.fps > 31 }
        .thenBy { !it.mjpeg && it.width * it.height > 640 * 480 }
        .thenBy { abs(1280 * 720 - it.width * it.height) }
        .thenBy { abs(30.0 - it.fps) }
        .thenBy { !it.mjpeg })
}

internal fun videoBitrate(mode: StreamMode): Int =
    (mode.width * mode.height * mode.fps * .22).roundToInt().coerceIn(1_000_000, 32_000_000)
