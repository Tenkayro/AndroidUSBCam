package de.tenkayro.usbcam

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import de.tenkayro.usbcam.uvc.Control
import de.tenkayro.usbcam.uvc.ControlValue
import de.tenkayro.usbcam.uvc.NativeCamera
import de.tenkayro.usbcam.uvc.StreamMode
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal const val TAG = "USBCam"

internal enum class Connection { IDLE, WAITING, CAMERA_PERMISSION, USB_PERMISSION, OPENING, LIVE, ERROR }
internal data class Webcam(val id: Int, val name: String)
internal data class AudioChoice(val key: String, val name: String)
internal data class SessionState(
    val connection: Connection = Connection.IDLE,
    val cameras: List<Webcam> = emptyList(),
    val camera: Webcam? = null,
    val mode: StreamMode? = null,
    val modes: List<StreamMode> = emptyList(),
    val controls: Map<Control, ControlValue> = emptyMap(),
    val options: CameraOptions = CameraOptions(),
    val audioChoices: List<AudioChoice> = emptyList(),
    val audioSource: String? = null,
    val audioLevel: Float = 0f,
    val recordingSince: Long? = null,
    val recordingHasAudio: Boolean = false,
    val savingVideo: Boolean = false,
    val streamConfig: StreamConfig = StreamConfig(),
    val streamStatus: StreamStatus = StreamStatus.OFF,
    val streamSince: Long? = null,
    val streamBitrateBps: Long = 0L,
    val streamHasAudio: Boolean = false,
    val takingPhoto: Boolean = false,
    val recent: Capture? = null,
    val message: String? = null,
)

internal class UsbSession(context: Context) {
    private val app = context.applicationContext
    private val strings: Context get() = localizedAppContext(app)
    private val usb = app.getSystemService(UsbManager::class.java)
    private val audioManager = app.getSystemService(AudioManager::class.java)
    private val gallery = Gallery(app)
    private val streamPrefs = app.getSharedPreferences("streaming", Context.MODE_PRIVATE)
    private val io = Executors.newSingleThreadExecutor()
    private val thread = HandlerThread("USBCam-USB").apply { start() }
    private val worker = Handler(thread.looper)
    private val mutable = MutableStateFlow(SessionState(streamConfig = StreamConfig.load(streamPrefs)))
    val state = mutable.asStateFlow()
    private val permissionAction = "${app.packageName}.USB_PERMISSION"

    private var active = false
    private var uiVisible = false
    private var backgroundServiceActive = false
    private var destroyed = false
    private var input: Surface? = null
    private var renderError: Throwable? = null
    private var selected: UsbDevice? = null
    private var engine: NativeCamera? = null
    private var preferences: SharedPreferences? = null
    private var inputAudio: AudioInput? = null
    private var inputAudioId: Int? = null
    private var video: Recording? = null
    private var liveStream: LiveStream? = null
    private var videoDestination: Capture? = null
    private var expectAudioId: Int? = null
    private var pendingPermission: Int? = null
    private val denied = mutableSetOf<Int>()
    private var token = 0L
    private var frameTimeout: Runnable? = null
    private var streamWatch: Runnable? = null
    private var choices: List<StreamMode> = emptyList()
    private var fallbacks: ArrayDeque<StreamMode> = ArrayDeque()
    private val failedModes = mutableSetOf<String>()
    private var lastKnownMode: StreamMode? = null
    private val preview = Preview(
        ready = { surface -> worker.post { input = surface; scan() } },
        frameShown = { token -> worker.post { firstFrame(token) } },
        failed = { error -> worker.post { graphicsError(error) } },
    )

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.usbDevice() ?: return
            worker.post {
                if (pendingPermission != device.deviceId) return@post
                pendingPermission = null
                if (!usb.hasPermission(device)) denied.add(device.deviceId)
                scan()
            }
        }
    }

    private val deviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val detached = if (intent.action == UsbManager.ACTION_USB_DEVICE_DETACHED) intent.usbDevice() else null
            worker.post {
                if (detached != null) {
                    denied.remove(detached.deviceId)
                    if (pendingPermission == detached.deviceId) pendingPermission = null
                    if (selected?.deviceId == detached.deviceId) {
                        closeCamera()
                        selected = null
                    }
                }
                scan()
            }
        }
    }

    private val audioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<AudioDeviceInfo>) = refreshAudio()
        override fun onAudioDevicesRemoved(removedDevices: Array<AudioDeviceInfo>) = refreshAudio()
    }

    init {
        val permission = IntentFilter(permissionAction)
        val devices = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(app, permissionReceiver, permission, ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(app, deviceReceiver, devices, ContextCompat.RECEIVER_EXPORTED)
        audioManager.registerAudioDeviceCallback(audioCallback, worker)
        io.execute {
            val last = gallery.recent()
            worker.post { mutable.update { it.copy(recent = last) } }
        }
    }

    fun resume() = setUiVisible(true)

    fun pause() = setUiVisible(false)

    fun setUiVisible(visible: Boolean) = worker.post {
        uiVisible = visible
        if (visible) {
            active = true
            scan()
            if (engine != null) refreshAudio()
        } else if (hasBackgroundWork()) {
            active = true
            refreshAudio()
        } else {
            active = false
            // USB permission and external gallery may cover the activity.
            closeCamera()
        }
    }

    fun stopActiveCapture() = worker.post {
        if (video != null) stopVideo()
        if (liveStream != null) stopStream(notifyStopped = true)
    }

    private fun hasBackgroundWork(): Boolean =
        video != null || mutable.value.savingVideo || liveStream != null

    private fun syncCaptureService() {
        val shouldRun = hasBackgroundWork()
        if (shouldRun && !backgroundServiceActive) {
            backgroundServiceActive = true
            CaptureService.sync(app, true)
        } else if (!shouldRun) {
            backgroundServiceActive = false
        }
    }

    fun rescan() = worker.post { scan() }

    fun destroy() {
        app.unregisterReceiver(permissionReceiver)
        app.unregisterReceiver(deviceReceiver)
        audioManager.unregisterAudioDeviceCallback(audioCallback)
        worker.post {
            active = false
            destroyed = true
            closeCamera()
            if (!mutable.value.savingVideo) finishDestroy()
        }
    }

    fun previewAvailable(texture: SurfaceTexture) { preview.attach(texture) }
    fun previewDestroyed(texture: SurfaceTexture) { preview.detach(texture) }
    fun previewResized() { preview.resize() }

    private fun scan() {
        if (!active || destroyed) return
        renderError?.let { connectionError(it, R.string.graphics_failed); return }
        val devices = usb.deviceList.values.filter(UsbDevice::isWebcam).sortedBy { it.deviceId }
        val match = devices.find { it.deviceId == selected?.deviceId } ?: devices.firstOrNull()
        if (match?.deviceId != selected?.deviceId) {
            closeCamera()
            selected = match
        }
        val webcams = devices.map { it.webcam(strings) }
        mutable.update { it.copy(cameras = webcams, camera = match?.webcam(strings)) }
        if (engine != null) return
        if (match == null) {
            mutable.update { it.copy(connection = Connection.WAITING) }
        } else if (app.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            mutable.update { it.copy(connection = Connection.CAMERA_PERMISSION) }
        } else if (usb.hasPermission(match)) {
            if (input != null && !mutable.value.savingVideo) openCamera(match)
        } else if (match.deviceId in denied) {
            mutable.update { it.copy(connection = Connection.ERROR, message = strings.getString(R.string.usb_denied)) }
        } else {
            mutable.update { it.copy(connection = Connection.USB_PERMISSION) }
            if (pendingPermission == null) {
                try {
                    pendingPermission = match.deviceId
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                        (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                    val request = PendingIntent.getBroadcast(app, match.deviceId,
                        Intent(permissionAction).setPackage(app.packageName), flags)
                    usb.requestPermission(match, request)
                } catch (error: Exception) {
                    pendingPermission = null
                    connectionError(error)
                }
            }
        }
    }

    fun select(id: Int) = worker.post {
        val next = usb.deviceList.values.find { it.isWebcam() && it.deviceId == id } ?: return@post
        if (next.deviceId == selected?.deviceId || video != null || mutable.value.savingVideo || liveStream != null) return@post
        closeCamera()
        selected = next
        scan()
    }

    fun retry() = worker.post {
        selected?.let { denied.remove(it.deviceId) }
        closeCamera()
        scan()
    }

    private fun openCamera(device: UsbDevice) {
        mutable.update { it.copy(connection = Connection.OPENING, message = null) }
        try {
            val serial = runCatching { device.serialNumber }.getOrNull()
            val id = "${device.vendorId}:${device.productId}:${serial ?: device.version}"
            val prefs = app.getSharedPreferences("webcam_${id.hashCode().toUInt().toString(16)}", Context.MODE_PRIVATE)
            preferences = prefs
            val config = CameraOptions.load(prefs)
            val connection = checkNotNull(usb.openDevice(device)) { throw UiFailure(R.string.usb_open_failed) }
            val camera = NativeCamera(device, connection)
            engine = camera
            choices = usableModes(camera.modes())
            check(choices.isNotEmpty()) { throw UiFailure(R.string.no_supported_modes) }
            mutable.update { it.copy(options = config, modes = choices) }
            preview.transform(config.transform)
            fallbacks = ArrayDeque(preferredModes(choices, config.mode).take(16))
            startNextMode()
        } catch (error: Exception) {
            connectionError(error)
        } catch (error: LinkageError) {
            connectionError(error)
        }
    }

    private fun markModeFailed(mode: StreamMode) {
        failedModes.add(mode.preferenceKey)
        val remaining = choices.filterNot { it.preferenceKey in failedModes }
        if (remaining.isNotEmpty() && remaining.size != choices.size) {
            choices = remaining
            mutable.update { it.copy(modes = choices) }
        }
    }

    private fun startNextMode(restore: StreamMode? = null) {
        val camera = engine ?: return
        val surface = input ?: return
        while (fallbacks.isNotEmpty()) {
            val mode = fallbacks.removeFirst()
            val generation = ++token
            try {
                camera.stop()
                preview.stream(mode.width, mode.height, generation)
                camera.start(surface, mode)
                mutable.update { it.copy(connection = Connection.OPENING, mode = mode) }
                frameTimeout = Runnable {
                    if (token != generation || engine !== camera) return@Runnable
                    if (mode != restore) markModeFailed(mode)
                    startNextMode(restore)
                }.also { worker.postDelayed(it, 3_000) }
                return
            } catch (error: Exception) {
                Log.w(TAG, "Webcam mode ${mode.preferenceKey}", error)
                if (mode != restore) markModeFailed(mode)
            }
        }
        if (restore != null) {
            fallbacks.add(restore)
            notify(strings.getString(R.string.mode_failed))
            startNextMode()
        } else {
            connectionError(UiFailure(R.string.no_frames))
        }
    }

    private fun firstFrame(generation: Long) {
        if (token != generation || engine == null || !active) return
        frameTimeout?.let(worker::removeCallbacks)
        frameTimeout = null
        val mode = mutable.value.mode ?: return
        lastKnownMode = mode
        streamWatch?.let(worker::removeCallbacks)
        streamWatch = object : Runnable {
            override fun run() {
                if (token != generation || engine == null || !active) return
                val elapsed = android.os.SystemClock.elapsedRealtime() - preview.lastFrameAt
                if (elapsed > 4_000) {
                    connectionError(UiFailure(R.string.stream_stalled))
                } else worker.postDelayed(this, 2_000)
            }
        }.also { worker.postDelayed(it, 2_000) }
        val prefs = preferences ?: return
        val camera = engine ?: return
        if (mutable.value.controls.isEmpty()) {
            var autoExposure = true
            val controls = buildMap {
                for (control in Control.entries) {
                    val value = camera.read(control) ?: continue
                    val saved = prefs.getInt("control.${control.name}", value.current)
                    val valid = if (control == Control.EXPOSURE_MODE) saved and value.max != 0
                        else saved in value.min..value.max
                    val forceZero = control == Control.EXPOSURE_PRIORITY && saved == 0 && autoExposure
                    val updated = if (valid && (saved != value.current || forceZero) && camera.set(control, saved)) {
                        camera.read(control) ?: value
                    } else value
                    if (control == Control.EXPOSURE_MODE) autoExposure = updated.current in listOf(2, 8)
                    put(control, updated)
                }
            }
            mutable.update { it.copy(controls = controls) }
        } else {
            val currentControls = mutable.value.controls
            val priority = currentControls[Control.EXPOSURE_PRIORITY]
            val exposureMode = currentControls[Control.EXPOSURE_MODE]?.current ?: 2
            if (priority != null && priority.current == 0 && exposureMode in listOf(2, 8) &&
                camera.set(Control.EXPOSURE_PRIORITY, 0)) {
                val actual = camera.read(Control.EXPOSURE_PRIORITY)?.current ?: 0
                mutable.update { it.copy(controls = it.controls + (Control.EXPOSURE_PRIORITY to priority.copy(current = actual))) }
            }
        }
        val options = mutable.value.options.copy(mode = mode.preferenceKey)
        options.save(prefs)
        mutable.update { it.copy(connection = Connection.LIVE, options = options) }
        refreshAudio()
    }

    fun mode(mode: StreamMode) = worker.post {
        if (video != null || mutable.value.savingVideo || liveStream != null || mutable.value.connection != Connection.LIVE ||
            mode !in choices || mode == lastKnownMode) return@post
        fallbacks = ArrayDeque(listOf(mode))
        startNextMode(lastKnownMode)
    }

    fun selectResolution(candidates: List<StreamMode>) = worker.post {
        if (video != null || mutable.value.savingVideo || liveStream != null || mutable.value.connection != Connection.LIVE) return@post
        val valid = candidates.filter { it in choices }
        if (valid.isEmpty() || valid.first() == lastKnownMode) return@post
        fallbacks = ArrayDeque(valid)
        startNextMode(lastKnownMode)
    }

    fun control(control: Control, newValue: Int) = worker.post {
        val camera = engine ?: return@post
        val value = mutable.value.controls[control] ?: return@post
        val requested = if (control == Control.EXPOSURE_MODE) {
            if (newValue !in listOf(1, 2, 4, 8) || newValue and value.max == 0) return@post
            newValue
        } else {
            val safe = newValue.coerceIn(value.min, value.max)
            value.min + (((safe.toLong() - value.min + value.step / 2) / value.step) * value.step)
                .coerceAtMost(value.max.toLong() - value.min).toInt()
        }
        if (!camera.set(control, requested)) {
            notify(strings.getString(R.string.control_rejected, strings.getString(control.labelRes)))
            return@post
        }
        val actual = camera.read(control)?.current ?: requested
        preferences?.edit { putInt("control.${control.name}", actual) }
        mutable.update { it.copy(controls = it.controls + (control to value.copy(current = actual))) }
        if (control == Control.EXPOSURE_MODE && actual in listOf(2, 8)) {
            val priority = mutable.value.controls[Control.EXPOSURE_PRIORITY]
            if (priority != null && priority.current == 0 && camera.set(Control.EXPOSURE_PRIORITY, 0)) {
                val priorityActual = camera.read(Control.EXPOSURE_PRIORITY)?.current ?: 0
                mutable.update { it.copy(controls = it.controls + (Control.EXPOSURE_PRIORITY to priority.copy(current = priorityActual))) }
            }
        }
    }

    fun options(update: (CameraOptions) -> CameraOptions) = worker.post {
        val prefs = preferences ?: return@post
        val current = mutable.value.options
        val next = update(current)
        if ((video != null || mutable.value.savingVideo || liveStream != null) &&
            (next.transform != current.transform || next.audio != current.audio || next.muted != current.muted)) return@post
        next.save(prefs)
        mutable.update { it.copy(options = next) }
        if (next.transform != current.transform) preview.transform(next.transform)
        refreshAudio()
    }

    fun streamConfig(update: (StreamConfig) -> StreamConfig) = worker.post {
        if (liveStream != null || mutable.value.streamStatus != StreamStatus.OFF) return@post
        val next = update(mutable.value.streamConfig)
        next.save(streamPrefs)
        mutable.update { it.copy(streamConfig = next) }
    }

    fun resetSettings() = worker.post {
        val prefs = preferences ?: return@post
        val camera = engine ?: return@post
        if (video != null || mutable.value.savingVideo || liveStream != null || mutable.value.connection != Connection.LIVE) return@post

        prefs.edit { clear() }
        val defaultMode = preferredModes(choices, null).firstOrNull()
        val resetOptions = CameraOptions(mode = (defaultMode ?: lastKnownMode)?.preferenceKey)
        resetOptions.save(prefs)
        mutable.update { it.copy(options = resetOptions) }
        preview.transform(resetOptions.transform)
        refreshAudio()

        val currentControls = mutable.value.controls
        if (currentControls.isNotEmpty()) {
            val updatedControls = buildMap<Control, ControlValue> {
                for (control in Control.entries) {
                    val value = currentControls[control] ?: continue
                    val shouldReset = when (control) {
                        Control.FOCUS -> (get(Control.AUTO_FOCUS)?.current ?: 0) == 0
                        Control.WHITE_BALANCE -> (get(Control.AUTO_WHITE_BALANCE)?.current ?: 0) == 0
                        Control.EXPOSURE -> (get(Control.EXPOSURE_MODE)?.current ?: 1) in listOf(1, 4)
                        Control.EXPOSURE_PRIORITY -> (get(Control.EXPOSURE_MODE)?.current ?: 2) in listOf(2, 8)
                        else -> true
                    }
                    val next = if (shouldReset && camera.set(control, value.default)) {
                        camera.read(control) ?: value.copy(current = value.default)
                    } else {
                        camera.read(control) ?: value
                    }
                    put(control, next)
                }
            }
            mutable.update { it.copy(controls = updatedControls) }
        }

        if (defaultMode != null && defaultMode != lastKnownMode) {
            fallbacks = ArrayDeque(listOf(defaultMode))
            startNextMode(lastKnownMode)
        }
        notify(strings.getString(R.string.settings_reset))
    }

    private fun audioDevices(): Map<String, AudioDeviceInfo> {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val external = devices.filter { it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY }
        val builtInIndex = pickBuiltInMicIndex(devices.map { it.toEndpoint() })
        return buildMap {
            for (device in external.sortedBy { it.address }) {
                // A unique product name survives a port change. Identical endpoints use their address.
                val name = device.productName.toString()
                val unique = external.count { it.productName.toString() == name } == 1
                val id = if (unique) name else "$name:${device.address}"
                put("usb:$id", device)
            }
            if (builtInIndex >= 0) put(AUDIO_PHONE, devices[builtInIndex])
        }
    }

    private fun preferredAudio(devices: Map<String, AudioDeviceInfo>): AudioDeviceInfo? {
        val selection = mutable.value.options.audio
        if (selection != AUDIO_AUTO) return devices[selection]
        val webcam = selected ?: return null
        if (!webcam.hasInterface(UsbConstants.USB_CLASS_AUDIO)) return null
        val usbInputs = devices.filterKeys { it.startsWith("usb:") }.values
        val product = webcam.productName?.trim()?.takeIf(String::isNotEmpty)
        val usbAudioDevices = usb.deviceList.values.filter { it.hasInterface(UsbConstants.USB_CLASS_AUDIO) }
        val matched = product?.takeIf { name ->
            usbAudioDevices.count { it.productName?.trim().equals(name, ignoreCase = true) } == 1
        }?.let { name -> usbInputs.singleOrNull { it.productName.toString().trim().equals(name, ignoreCase = true) } }
        return matched ?: usbInputs.singleOrNull()?.takeIf { usbAudioDevices.size == 1 }
    }

    fun audioPermissionResult() = worker.post { refreshAudio() }
    fun refreshAudioDevices() = worker.post { refreshAudio() }

    private fun refreshAudio() {
        if (destroyed || engine == null || !active) return
        val devices = audioDevices()
        val chosen = preferredAudio(devices)
        val config = mutable.value.options
        val hasExternal = devices.keys.any { it.startsWith("usb:") }
        val hasUsbAudio = hasExternal || selected?.hasInterface(UsbConstants.USB_CLASS_AUDIO) == true
        val listedChoices = devices.map { (key, device) ->
            AudioChoice(key, if (key == AUDIO_PHONE) strings.getString(R.string.phone_microphone) else device.productName.toString())
        }
        mutable.update { it.copy(
            audioChoices = if (hasUsbAudio) {
                listOf(AudioChoice(AUDIO_AUTO, strings.getString(R.string.usb_microphone_auto))) + listedChoices
            } else listedChoices,
            audioSource = chosen?.let { device ->
                if (device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) strings.getString(R.string.phone_microphone) else device.productName.toString()
            },
        ) }
        if ((video != null || liveStream != null) && expectAudioId != null && chosen?.id != expectAudioId) {
            notify(strings.getString(R.string.microphone_disconnected))
            stopVideo()
            stopStream()
        }
        val wantMonitor = config.monitor && uiVisible
        val enabled = active && !config.muted && (wantMonitor || expectAudioId != null)
        if (!enabled || chosen == null || chosen.id != inputAudioId) closeAudio()
        if (!enabled || chosen == null ||
            app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        try {
            val audio = audio(chosen)
            audio.play = wantMonitor
            audio.volume = config.volume
            audio.noiseSuppression = config.noiseSuppression
        } catch (error: Exception) {
            audioError(error)
        }
    }

    private fun audio(device: AudioDeviceInfo): AudioInput {
        if (inputAudioId == device.id) inputAudio?.let { return it }
        closeAudio()
        lateinit var created: AudioInput
        created = AudioInput(app, device,
            level = { value -> worker.post {
                if (inputAudio === created) mutable.update { it.copy(audioLevel = value) }
            } },
            playbackFailed = { error -> worker.post {
                if (inputAudio === created) {
                    disablingMonitor()
                    if (video == null && liveStream == null) closeAudio()
                    notify(strings.errorText(error, R.string.playback_failed), error)
                }
            } },
            failed = { error -> worker.post {
                if (inputAudio === created) audioError(error)
            } })
        created.noiseSuppression = mutable.value.options.noiseSuppression
        inputAudio = created
        inputAudioId = device.id
        return created
    }

    private fun closeAudio() {
        inputAudio?.close()
        inputAudio = null
        inputAudioId = null
        mutable.update { it.copy(audioLevel = 0f) }
    }

    private fun audioError(error: Throwable) {
        closeAudio()
        disablingMonitor()
        notify(strings.errorText(error, R.string.microphone_failed), error)
        if (expectAudioId != null) {
            stopVideo()
            stopStream()
        }
    }

    private fun disablingMonitor() {
        val options = mutable.value.options.copy(monitor = false)
        preferences?.let(options::save)
        mutable.update { it.copy(options = options) }
    }

    fun photo() = worker.post {
        val current = mutable.value
        if (current.connection != Connection.LIVE || current.takingPhoto || destroyed) return@post
        mutable.update { it.copy(takingPhoto = true) }
        preview.photo { outcome -> worker.post {
            if (destroyed) {
                outcome.getOrNull()?.recycle()
                return@post
            }
            io.execute {
                val result = outcome.mapCatching { bitmap ->
                    try { gallery.photo(bitmap, current.options.jpegQuality) } finally { bitmap.recycle() }
                }
                worker.post {
                    mutable.update { it.copy(takingPhoto = false) }
                    saved(result)
                }
            }
        } }
    }

    fun toggleVideo() = worker.post {
        if (video != null) { stopVideo(); return@post }
        val current = mutable.value
        val mode = current.mode ?: return@post
        if (current.connection != Connection.LIVE || current.savingVideo || liveStream != null) return@post
        try {
            val config = current.options
            val device = if (config.muted) null else preferredAudio(audioDevices())
            check(config.muted || config.audio == AUDIO_AUTO || device != null) {
                throw UiFailure(R.string.microphone_unavailable)
            }
            val capture = device?.let(::audio)
            val w = if (config.transform.sideways) mode.height else mode.width
            val h = if (config.transform.sideways) mode.width else mode.height
            val (destination, recording) = gallery.startVideo { output ->
                Recording(w, h, mode.fps,
                    config.bitrate.takeIf { it > 0 } ?: videoBitrate(mode), capture?.sampleRate, output,
                    failed = { error -> worker.post { notify(strings.errorText(error, R.string.encoder_error), error); stopVideo() } })
            }
            videoDestination = destination
            video = recording
            expectAudioId = device?.id
            capture?.sink = recording
            mutable.update { it.copy(recordingSince = android.os.SystemClock.elapsedRealtime(), recordingHasAudio = capture != null,
                message = if (device == null && !config.muted) strings.getString(R.string.recording_without_audio) else null) }
            syncCaptureService()
            preview.record(recording) { result ->
                result.exceptionOrNull()?.let { error -> worker.post {
                    if (video === recording) {
                        notify(strings.errorText(error, R.string.recording_start_failed), error)
                        stopVideo()
                    }
                } }
            }
        } catch (error: Exception) {
            notify(strings.errorText(error, R.string.recording_start_failed), error)
            refreshAudio()
        }
    }

    private fun stopVideo() {
        val recording = video ?: return
        val destination = checkNotNull(videoDestination)
        video = null
        videoDestination = null
        expectAudioId = null
        inputAudio?.sink = null
        if (!mutable.value.options.monitor) closeAudio()
        mutable.update { it.copy(recordingSince = null, savingVideo = true) }
        preview.stopRecording {
            recording.finish { finished ->
                // Keep using the I/O executor until the active recording has been published.
                io.execute {
                    val result = gallery.completeVideo(destination, finished)
                    worker.post {
                        mutable.update { it.copy(savingVideo = false) }
                        saved(result)
                        syncCaptureService()
                        if (!uiVisible && !hasBackgroundWork()) {
                            active = false
                            closeCamera()
                        } else if (destroyed) {
                            finishDestroy()
                        } else if (engine == null) {
                            scan()
                        }
                    }
                }
            }
        }
    }

    fun toggleStream() = worker.post {
        if (liveStream != null) {
            stopStream(notifyStopped = true)
            return@post
        }
        val current = mutable.value
        val mode = current.mode ?: return@post
        if (current.connection != Connection.LIVE || video != null || current.savingVideo) return@post
        val streamCfg = current.streamConfig
        val url = buildStreamUrl(streamCfg.serverUrl, streamCfg.streamKey)
        if (url == null) {
            notify(strings.getString(R.string.stream_url_invalid))
            return@post
        }
        try {
            val camOpts = current.options
            val wantsAudio = streamCfg.includeAudio && !camOpts.muted
            val device = if (!wantsAudio) null else preferredAudio(audioDevices())
            check(!wantsAudio || camOpts.audio == AUDIO_AUTO || device != null) {
                throw UiFailure(R.string.microphone_unavailable)
            }
            val capture = device?.let(::audio)
            val (w, h) = resolveStreamDimensions(streamCfg.resolution, mode.width, mode.height, camOpts.transform.sideways)
            val fps = resolveStreamFps(streamCfg.fps, mode.fps)
            lateinit var stream: LiveStream
            stream = LiveStream(
                width = w,
                height = h,
                fps = fps,
                videoBitrateBps = streamCfg.videoBitrateKbps * 1000,
                audioBitrateBps = streamCfg.audioBitrateKbps * 1000,
                keyframeIntervalSec = streamCfg.keyframeIntervalSec,
                sampleRate = capture?.sampleRate,
                url = url,
                onStatus = { status -> worker.post {
                    if (liveStream !== stream) return@post
                    mutable.update {
                        val since = if (status == StreamStatus.LIVE) it.streamSince ?: android.os.SystemClock.elapsedRealtime() else it.streamSince
                        it.copy(
                            streamStatus = status,
                            streamSince = since,
                            message = if (status == StreamStatus.LIVE && it.streamSince == null) strings.getString(R.string.stream_started) else it.message,
                        )
                    }
                } },
                onBitrate = { bitrate -> worker.post {
                    if (liveStream === stream) mutable.update { it.copy(streamBitrateBps = bitrate) }
                } },
                failed = { error -> worker.post {
                    if (liveStream === stream) {
                        notify(strings.errorText(error, R.string.stream_failed), error)
                        stopStream()
                    }
                } },
            )
            liveStream = stream
            expectAudioId = device?.id
            capture?.sink = stream
            mutable.update {
                it.copy(
                    streamStatus = StreamStatus.CONNECTING,
                    streamSince = null,
                    streamBitrateBps = 0L,
                    streamHasAudio = capture != null,
                    message = if (wantsAudio && device == null) strings.getString(R.string.streaming_without_audio) else null,
                )
            }
            syncCaptureService()
            preview.record(stream) { result ->
                result.exceptionOrNull()?.let { error -> worker.post {
                    if (liveStream === stream) {
                        notify(strings.errorText(error, R.string.stream_failed), error)
                        stopStream()
                    }
                } }
            }
        } catch (error: Exception) {
            notify(strings.errorText(error, R.string.stream_failed), error)
            refreshAudio()
        }
    }

    private fun stopStream(notifyStopped: Boolean = false) {
        val stream = liveStream ?: return
        liveStream = null
        expectAudioId = null
        inputAudio?.sink = null
        if (!mutable.value.options.monitor) closeAudio()
        mutable.update {
            it.copy(
                streamStatus = StreamStatus.OFF,
                streamSince = null,
                streamBitrateBps = 0L,
                streamHasAudio = false,
                message = if (notifyStopped) strings.getString(R.string.stream_stopped) else it.message,
            )
        }
        preview.stopRecording {
            stream.finish()
            worker.post {
                syncCaptureService()
                if (!uiVisible && !hasBackgroundWork()) {
                    active = false
                    closeCamera()
                }
            }
        }
    }

    private fun saved(result: Result<Capture>) {
        result.onSuccess { capture ->
            mutable.update { it.copy(recent = capture, message = if (capture.mime == "video/mp4") strings.getString(R.string.video_saved) else strings.getString(R.string.photo_saved)) }
        }.onFailure { notify(strings.errorText(it, R.string.capture_save_failed), it) }
    }

    fun notify(message: String, error: Throwable? = null) {
        if (error != null) Log.w(TAG, message, error)
        mutable.update { it.copy(message = message) }
    }

    fun dismissMessage() { mutable.update { it.copy(message = null) } }

    private fun graphicsError(error: Throwable) {
        if (video != null) {
            notify(strings.errorText(error, R.string.recording_failed), error)
            stopVideo()
        } else if (liveStream != null) {
            notify(strings.errorText(error, R.string.stream_failed), error)
            stopStream()
        } else if (active) {
            if (input == null) renderError = error
            connectionError(error, R.string.graphics_failed)
        } else if (input == null) {
            renderError = error
        }
    }

    private fun connectionError(error: Throwable, fallback: Int = R.string.usb_open_failed) {
        closeCamera()
        Log.w(TAG, "USB connection", error)
        mutable.update { it.copy(connection = Connection.ERROR, message = strings.errorText(error, fallback)) }
    }

    private fun closeCamera() {
        stopVideo()
        stopStream()
        closeAudio()
        ++token
        frameTimeout?.let(worker::removeCallbacks)
        frameTimeout = null
        streamWatch?.let(worker::removeCallbacks)
        streamWatch = null
        engine?.close()
        engine = null
        preferences = null
        choices = emptyList()
        fallbacks.clear()
        failedModes.clear()
        lastKnownMode = null
        preview.stream(1, 1, 0)
        mutable.update { it.copy(connection = Connection.IDLE, modes = emptyList(), controls = emptyMap(),
            mode = null, audioSource = null, audioChoices = emptyList()) }
    }

    private fun finishDestroy() {
        preview.close()
        io.shutdown()
        thread.quitSafely()
    }
}

private fun Intent.usbDevice(): UsbDevice? = if (Build.VERSION.SDK_INT >= 33)
    getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
else {
    @Suppress("DEPRECATION")
    getParcelableExtra(UsbManager.EXTRA_DEVICE)
}

private fun UsbDevice.hasInterface(deviceClass: Int): Boolean =
    this.deviceClass == deviceClass || (0 until interfaceCount).any { getInterface(it).interfaceClass == deviceClass }

private fun UsbDevice.isWebcam() = hasInterface(UsbConstants.USB_CLASS_VIDEO)
private fun UsbDevice.webcam(context: Context) = Webcam(deviceId, productName?.takeIf(String::isNotBlank) ?: context.getString(R.string.usb_webcam))
