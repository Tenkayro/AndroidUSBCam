package de.tenkayro.usbcam.update

import de.tenkayro.usbcam.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal data class StableVersion(val major: Int, val minor: Int, val patch: Int) : Comparable<StableVersion> {
    override fun compareTo(other: StableVersion): Int =
        compareValuesBy(this, other, StableVersion::major, StableVersion::minor, StableVersion::patch)

    companion object {
        private val pattern = Regex("(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)")

        fun parse(value: String): StableVersion? {
            val parts = pattern.matchEntire(value.removePrefix("v"))?.groupValues ?: return null
            return StableVersion(parts[1].toIntOrNull() ?: return null, parts[2].toIntOrNull() ?: return null,
                parts[3].toIntOrNull() ?: return null)
        }
    }
}

internal data class Release(val version: String, val size: Long, val notes: String, val download: URI,
    val sha256: String?)

internal class InvalidUpdate : IOException()

internal object GitHubReleases {
    private val hosts = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com",
        "objects.githubusercontent.com", "github-releases.githubusercontent.com")
    private val digestPattern = Regex("sha256:([a-fA-F0-9]{64})")
    private const val MAX_APK = 256L * 1024 * 1024
    private const val MAX_METADATA = 512 * 1024

    sealed interface Latest {
        data object Unavailable : Latest
        data class Found(val release: Release?) : Latest
    }

    suspend fun latest(installed: String): Latest {
        val url = URI("https://api.github.com/repos/${BuildConfig.RELEASE_REPOSITORY}/releases/latest")
        return request(url, "application/vnd.github+json") { response, status ->
            if (status == 404) return@request Latest.Unavailable
            if (status != 200) throw IOException("GitHub release status: $status")
            val bytes = ByteArrayOutputStream()
            response.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (bytes.size() + count > MAX_METADATA) throw IOException("Release metadata too large")
                    bytes.write(buffer, 0, count)
                }
            }
            Latest.Found(parseLatest(JSONObject(bytes.toString(Charsets.UTF_8.name())), installed))
        }
    }

    fun parseLatest(json: JSONObject, installed: String): Release? {
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
        val tag = json.optString("tag_name")
        val version = StableVersion.parse(tag) ?: return null
        if (version <= (StableVersion.parse(installed) ?: return null)) return null
        val assets = json.optJSONArray("assets") ?: return null
        for (index in 0 until assets.length()) {
            val item = assets.optJSONObject(index) ?: continue
            if (item.optString("name") != BuildConfig.RELEASE_ASSET || item.optString("state") != "uploaded") continue
            val size = item.optLong("size")
            if (size !in 1..MAX_APK) continue
            val expected = URI("https://github.com/${BuildConfig.RELEASE_REPOSITORY}/releases/download/$tag/${BuildConfig.RELEASE_ASSET}")
            val download = runCatching { URI(item.getString("browser_download_url")) }.getOrNull()
            if (download != expected) continue
            val rawDigest = if (item.isNull("digest")) "" else item.optString("digest")
            val sha256 = digestPattern.matchEntire(rawDigest)?.groupValues?.get(1)
            if (rawDigest.isNotEmpty() && sha256 == null) continue
            val notes = if (json.isNull("body")) "" else json.optString("body")
            return Release(tag.removePrefix("v"), size, notes, expected, sha256)
        }
        throw IOException("Stable release has no usable APK asset")
    }

    suspend fun download(release: Release, destination: File, progress: (Int) -> Unit) {
        request(release.download, "application/octet-stream") { response, status ->
            if (status != 200) throw IOException("GitHub asset status: $status")
            val length = response.contentLengthLong
            if (length >= 0 && length != release.size) throw InvalidUpdate()
            val hash = MessageDigest.getInstance("SHA-256")
            var transferred = 0L
            var percent = 0
            response.inputStream.use { input ->
                destination.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        transferred += count
                        if (transferred > release.size) throw InvalidUpdate()
                        hash.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        val next = (transferred * 100 / release.size).toInt()
                        if (next != percent) {
                            percent = next
                            progress(percent)
                        }
                    }
                }
            }
            if (transferred != release.size) throw InvalidUpdate()
            if (release.sha256 != null) {
                val digest = hash.digest().joinToString("") { "%02x".format(it) }
                if (!release.sha256.equals(digest, ignoreCase = true)) throw InvalidUpdate()
            }
        }
    }

    internal fun allowed(uri: URI): Boolean = uri.scheme == "https" && uri.host in hosts &&
        uri.userInfo == null && (uri.port == -1 || uri.port == 443) && uri.fragment == null

    private suspend fun <T> request(initial: URI, accept: String,
        read: suspend (HttpsURLConnection, Int) -> T): T {
        var uri = initial
        repeat(5) {
            currentCoroutineContext().ensureActive()
            if (!allowed(uri)) throw IOException("Untrusted update URL")
            val connection = uri.toURL().openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 8_000
                connection.readTimeout = 8_000
                connection.setRequestProperty("Accept", accept)
                connection.setRequestProperty("Accept-Encoding", "identity")
                connection.setRequestProperty("User-Agent", "USBCam")
                val status = connection.responseCode
                if (status !in setOf(301, 302, 303, 307, 308)) return read(connection, status)
                // Asset downloads may redirect to GitHub's HTTPS CDN.
                uri = uri.resolve(connection.getHeaderField("Location") ?: throw IOException("Missing redirect"))
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("Too many redirects")
    }
}
