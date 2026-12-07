package de.tenkayro.usbcam

import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.platform.app.InstrumentationRegistry
import de.tenkayro.usbcam.update.GitHubReleases
import de.tenkayro.usbcam.update.UpdateFiles
import de.tenkayro.usbcam.update.renderChangelog
import java.io.File
import java.io.IOException
import java.net.URI
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LocalizationAndUpdatesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun germanIsTranslatedAndUnsupportedLocalesFallBackToEnglish() {
        fun label(language: Locale): String {
            val configuration = Configuration(context.resources.configuration).apply { setLocales(LocaleList(language)) }
            return context.createConfigurationContext(configuration).getString(R.string.connect_webcam)
        }
        assertEquals("USB-Webcam anschließen", label(Locale.GERMAN))
        assertEquals("Connect a USB webcam", label(Locale.ENGLISH))
        assertEquals("Connect a USB webcam", label(Locale.FRENCH))
    }

    @Test fun latestParsesOnlyNewStableReleasesWithTheExpectedAsset() {
        val json = release("v1.10.0")
        assertEquals("1.10.0", GitHubReleases.parseLatest(json, "1.9.9")?.version)
        assertNull(GitHubReleases.parseLatest(json, "1.10.0"))
        assertNull(GitHubReleases.parseLatest(json, "2.0.0"))
        assertNull(GitHubReleases.parseLatest(release("v1.11.0-rc.1"), "1.10.0"))
        assertNull(GitHubReleases.parseLatest(json.put("draft", true), "1.9.9"))
        assertNull(GitHubReleases.parseLatest(json.put("draft", false).put("prerelease", true), "1.9.9"))
    }

    @Test fun rejectsUnexpectedReleaseUrlsAndUnsafeRedirectDestinations() {
        val json = release("v2.0.0")
        json.getJSONArray("assets").getJSONObject(0)
            .put("browser_download_url", "https://github.com.invalid/USBCam-release.apk")
        assertThrows(IOException::class.java) { GitHubReleases.parseLatest(json, "1.9.9") }

        assertTrue(GitHubReleases.allowed(URI("https://release-assets.githubusercontent.com/asset")))
        assertFalse(GitHubReleases.allowed(URI("http://github.com/asset")))
        assertFalse(GitHubReleases.allowed(URI("https://github.com.invalid/asset")))
        assertFalse(GitHubReleases.allowed(URI("https://user@github.com/asset")))
    }

    @Test fun rejectsAnInstalledOrMalformedApk() {
        val files = UpdateFiles(context)
        assertNull(files.verify(File(context.applicationInfo.sourceDir)))
        val malformed = File.createTempFile("invalid-update", ".apk", context.cacheDir)
        try {
            malformed.writeText("not an APK")
            assertNull(files.verify(malformed))
        } finally {
            malformed.delete()
        }
    }

    @Test fun commonMarkFormatsNotesWithoutAllowingExecutableMarkup() {
        val html = renderChangelog("## Release\n\n- **Fixed**\n\n<script>alert(1)</script>")
        assertTrue(html.contains("<h2>Release</h2>"))
        assertTrue(html.contains("<strong>Fixed</strong>"))
        assertFalse(html.contains("<script>"))
    }

    private fun release(tag: String) = JSONObject().put("tag_name", tag).put("body", "## Changes")
        .put("assets", JSONArray().put(JSONObject()
            .put("name", BuildConfig.RELEASE_ASSET).put("state", "uploaded").put("size", 4096)
            .put("browser_download_url",
                "https://github.com/${BuildConfig.RELEASE_REPOSITORY}/releases/download/$tag/${BuildConfig.RELEASE_ASSET}")))
}
