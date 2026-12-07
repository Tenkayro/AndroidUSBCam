package de.tenkayro.usbcam.update

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.tenkayro.usbcam.BuildConfig
import de.tenkayro.usbcam.R
import de.tenkayro.usbcam.TAG
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class Status(val message: Int) : UpdateState
    data class Available(val release: Release, val error: Int? = null) : UpdateState
    data class Downloading(val release: Release, val progress: Int, val cancelling: Boolean = false) : UpdateState
    data class Ready(val version: String, val offerInstaller: Boolean = false) : UpdateState
}

internal class UpdateViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val files = UpdateFiles(application)
    private val mutable = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state = mutable.asStateFlow()
    private val mutableAutomatic = MutableStateFlow(prefs.getBoolean("automatic", true))
    val automatic = mutableAutomatic.asStateFlow()
    private var work: Job? = null
    private var cancellationRequested = false
    private var started = false

    fun start() {
        if (started || BuildConfig.DEBUG) return
        started = true
        work = viewModelScope.launch {
            val recovered = withContext(Dispatchers.IO) { files.recover() }
            if (recovered != null) mutable.value = UpdateState.Ready(recovered)
            else if (automatic.value) query(manual = false)
        }
    }

    fun automatic(enabled: Boolean) {
        prefs.edit { putBoolean("automatic", enabled) }
        mutableAutomatic.value = enabled
    }

    fun checkNow() {
        if (BuildConfig.DEBUG || work?.isActive == true || state.value is UpdateState.Ready) return
        work = viewModelScope.launch { query(manual = true) }
    }

    private suspend fun query(manual: Boolean) {
        if (manual) mutable.value = UpdateState.Checking
        try {
            val result = withContext(Dispatchers.IO) { GitHubReleases.latest(BuildConfig.VERSION_NAME) }
            val release = (result as? GitHubReleases.Latest.Found)?.release
            mutable.value = when {
                release != null && (manual || automatic.value) -> UpdateState.Available(release)
                manual && result is GitHubReleases.Latest.Unavailable -> UpdateState.Status(R.string.updates_unavailable)
                manual -> UpdateState.Status(R.string.updates_none)
                else -> UpdateState.Idle
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.i(TAG, "Update check", error)
            mutable.value = if (manual) UpdateState.Status(R.string.updates_check_failed) else UpdateState.Idle
        }
    }

    fun download(release: Release) {
        if (work?.isActive == true || (state.value as? UpdateState.Available)?.release != release) return
        cancellationRequested = false
        mutable.value = UpdateState.Downloading(release, 0)
        work = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    files.directory.mkdirs()
                    try {
                        GitHubReleases.download(release, files.partial) { percent ->
                            val current = mutable.value as? UpdateState.Downloading
                            if (current != null && !current.cancelling) mutable.compareAndSet(current, current.copy(progress = percent))
                        }
                        ensureActive()
                        if (files.verify(files.partial) != release.version) throw InvalidUpdate()
                        ensureActive()
                        if (!files.partial.renameTo(files.apk)) error("Could not stage verified APK")
                    } finally {
                        files.partial.delete()
                    }
                }
                mutable.value = UpdateState.Ready(release.version, offerInstaller = true)
            } catch (error: CancellationException) {
                // A cancelled transfer may finish moving the file before cancellation is delivered.
                if (cancellationRequested) {
                    files.apk.delete()
                    mutable.value = UpdateState.Available(release)
                }
                throw error
            } catch (error: Exception) {
                Log.i(TAG, "Update download", error)
                mutable.value = UpdateState.Available(release,
                    if (error is InvalidUpdate) R.string.updates_invalid_apk else R.string.updates_download_failed)
            }
        }
    }

    fun cancelDownload() {
        val current = state.value as? UpdateState.Downloading ?: return
        if (current.cancelling) return
        cancellationRequested = true
        mutable.value = current.copy(cancelling = true)
        work?.cancel()
        // The launch might have been cancelled before its first instruction.
        val cancelled = work
        viewModelScope.launch {
            cancelled?.join()
            if ((state.value as? UpdateState.Downloading)?.cancelling == true) {
                mutable.value = UpdateState.Available(current.release)
            }
        }
    }

    fun discard() {
        if (work?.isActive == true || state.value !is UpdateState.Ready) return
        work = viewModelScope.launch {
            withContext(Dispatchers.IO) { files.apk.delete() }
            mutable.value = UpdateState.Idle
        }
    }

    fun handledInstallerOffer() {
        val ready = state.value as? UpdateState.Ready ?: return
        mutable.value = ready.copy(offerInstaller = false)
    }

    suspend fun verifiedApk(): File? = withContext(Dispatchers.IO) {
        val ready = state.value as? UpdateState.Ready ?: return@withContext null
        val version = runCatching { files.verify(files.apk) }.getOrNull()
        if (version != ready.version) {
            files.apk.delete()
            mutable.value = UpdateState.Status(R.string.updates_invalid_apk)
            null
        } else files.apk
    }
}

internal class UpdateFiles(private val context: Context) {
    val directory = File(context.cacheDir, "updates")
    val partial = File(directory, "update.part.apk")
    val apk = File(directory, "update.apk")

    fun recover(): String? {
        partial.delete()
        if (!apk.isFile) return null
        val version = if (System.currentTimeMillis() - apk.lastModified() < 7L * 24 * 60 * 60 * 1000)
            runCatching { verify(apk) }.getOrNull() else null
        if (version == null) apk.delete()
        return version
    }

    fun verify(file: File): String? {
        if (!file.isFile) return null
        val manager = context.packageManager
        @Suppress("DEPRECATION")
        val installed = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        @Suppress("DEPRECATION")
        val candidate = manager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: return null
        val installedName = installed.versionName?.let(StableVersion::parse) ?: return null
        val candidateName = candidate.versionName?.let(StableVersion::parse) ?: return null
        if (candidate.packageName != context.packageName || candidate.longVersionCode <= installed.longVersionCode ||
            candidateName <= installedName) return null
        val signer = signers(installed)
        val candidateSigner = signers(candidate)
        return candidate.versionName.takeIf { signer.isNotEmpty() && signer == candidateSigner }
    }

    private fun signers(info: PackageInfo) = info.signingInfo?.apkContentsSigners?.toSet().orEmpty()
}

class UpdateCleanupReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val files = UpdateFiles(context)
        // Android has already replaced the package; the installer consumed the APK.
        files.apk.delete()
        files.partial.delete()
    }
}
