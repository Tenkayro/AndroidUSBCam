package de.tenkayro.usbcam

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import de.tenkayro.usbcam.update.UpdateViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : AppCompatActivity() {
    private val updates by viewModels<UpdateViewModel>()
    private val displayPreferences by lazy { getSharedPreferences("display", MODE_PRIVATE) }
    private var orientation by mutableStateOf(AppOrientation.AUTOMATIC)
    private var foreground by mutableStateOf(false)
    private var installAllowed by mutableStateOf(false)
    private var openingInstaller = false
    private val installPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        installAllowed = packageManager.canRequestPackageInstalls()
        if (installAllowed) installUpdate()
    }
    private lateinit var session: UsbSession
    private var autoRequestedCamera = false
    private var askedNotifications = false
    private var audioAction: (() -> Unit)? = null
    private var captureAction: (() -> Unit)? = null
    private var captureNeedsMic = false
    private val cameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        session.rescan()
    }
    private val audioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        session.audioPermissionResult()
        val action = audioAction
        audioAction = null
        if (allowed) action?.invoke()
        else session.notify(getString(R.string.mic_denied))
    }
    private val capturePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val needsMic = captureNeedsMic
        val action = captureAction
        captureAction = null
        captureNeedsMic = false
        if (needsMic) session.audioPermissionResult()
        if (!needsMic || checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            action?.invoke()
        } else {
            session.notify(getString(R.string.mic_denied))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        autoRequestedCamera = savedInstanceState?.getBoolean("cameraAsked") ?: false
        askedNotifications = savedInstanceState?.getBoolean("notificationsAsked") ?: false
        enableEdgeToEdge()
        session = SessionHost.get(applicationContext)
        val savedOrientation = displayPreferences.getString("orientation", null)
        orientation = AppOrientation.entries.firstOrNull { it.name == savedOrientation } ?: AppOrientation.AUTOMATIC
        if (requestedOrientation != orientation.request) requestedOrientation = orientation.request
        setContent {
            val state by session.state.collectAsState()
            LaunchedEffect(state.connection) {
                if (state.connection == Connection.CAMERA_PERMISSION && !autoRequestedCamera) {
                    autoRequestedCamera = true
                    cameraPermission.launch(Manifest.permission.CAMERA)
                }
                if (state.connection == Connection.WAITING) autoRequestedCamera = false
                if (state.connection == Connection.LIVE) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light) {
                CameraScreen(state, session, { cameraPermission.launch(Manifest.permission.CAMERA) },
                    ::withMicrophone, ::withCapture, ::openRecent, ::immersive, updates, foreground, installAllowed, ::installUpdate,
                    orientation, ::changeOrientation)
            }
        }
        updates.start()
    }

    override fun onStart() { super.onStart(); session.setUiVisible(true) }
    override fun onResume() {
        super.onResume()
        foreground = true
        installAllowed = !BuildConfig.DEBUG && packageManager.canRequestPackageInstalls()
    }

    override fun onPause() {
        foreground = false
        super.onPause()
    }

    override fun onStop() { session.setUiVisible(false); super.onStop() }
    override fun onDestroy() { super.onDestroy() }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); session.rescan() }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("cameraAsked", autoRequestedCamera)
        outState.putBoolean("notificationsAsked", askedNotifications)
        super.onSaveInstanceState(outState)
    }

    private fun withMicrophone(action: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) action()
        else if (audioAction == null && captureAction == null) {
            audioAction = action
            audioPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun withCapture(needsMic: Boolean, action: () -> Unit) {
        val missing = buildList {
            if (needsMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= 33 && !askedNotifications &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isEmpty()) {
            action()
            return
        }
        if (audioAction != null || captureAction != null) return
        if (Manifest.permission.POST_NOTIFICATIONS in missing) askedNotifications = true
        captureNeedsMic = Manifest.permission.RECORD_AUDIO in missing
        captureAction = action
        capturePermissions.launch(missing.toTypedArray())
    }

    private fun openRecent(capture: Capture) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(capture.uri, capture.mime).apply {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri(getString(R.string.app_name), capture.uri)
            })
        } catch (_: android.content.ActivityNotFoundException) {
            session.notify(getString(R.string.no_gallery))
        } catch (_: SecurityException) {
            session.notify(getString(R.string.capture_missing))
        }
    }

    private fun installUpdate() {
        if (openingInstaller || session.state.value.recordingSince != null || session.state.value.savingVideo) return
        if (!packageManager.canRequestPackageInstalls()) {
            try {
                installPermission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.fromParts("package", packageName, null)))
            } catch (_: android.content.ActivityNotFoundException) {
                session.notify(getString(R.string.updates_install_failed))
            }
            return
        }
        openingInstaller = true
        lifecycleScope.launch {
            try {
                val apk = updates.verifiedApk() ?: return@launch
                if (!foreground || session.state.value.recordingSince != null) return@launch
                val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.updates", apk)
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive").apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    clipData = ClipData.newRawUri(getString(R.string.app_name), uri)
                })
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                session.notify(getString(R.string.updates_install_failed), error)
            } finally {
                openingInstaller = false
            }
        }
    }

    private fun changeOrientation(value: AppOrientation) {
        orientation = value
        displayPreferences.edit { putString("orientation", value.name) }
        if (requestedOrientation != value.request) requestedOrientation = value.request
    }

    private fun immersive(full: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (full) controller.hide(WindowInsetsCompat.Type.systemBars())
        else controller.show(WindowInsetsCompat.Type.systemBars())
    }
}

private val Dark = darkColorScheme(
    primary = Color(0xFF92E5D6), onPrimary = Color(0xFF003731),
    primaryContainer = Color(0xFF155047), onPrimaryContainer = Color(0xFFAEF2E6),
    secondaryContainer = Color(0xFF253734), onSecondaryContainer = Color(0xFFD8E8E3),
    background = Color(0xFF101316), surface = Color(0xFF101316), surfaceContainer = Color(0xFF1D2427),
    surfaceVariant = Color(0xFF253034), onSurface = Color(0xFFE7EEEF), onSurfaceVariant = Color(0xFFB6C5C6),
    outlineVariant = Color(0xFF334145), error = Color(0xFFFFB4AB),
)
private val Light = lightColorScheme(
    primary = Color(0xFF12695D), onPrimary = Color.White,
    secondaryContainer = Color(0xFFDAEAE5), onSecondaryContainer = Color(0xFF18332E),
    background = Color(0xFFF3F7F6), surface = Color(0xFFF3F7F6), surfaceContainer = Color(0xFFE4ECEA),
    surfaceVariant = Color(0xFFDCE7E5), onSurface = Color(0xFF162425), onSurfaceVariant = Color(0xFF435553),
)
