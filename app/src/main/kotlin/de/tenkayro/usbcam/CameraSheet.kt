package de.tenkayro.usbcam

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import de.tenkayro.usbcam.uvc.Control
import de.tenkayro.usbcam.uvc.ControlValue
import de.tenkayro.usbcam.uvc.StreamMode
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CameraSheet(panel: Panel, state: SessionState, session: UsbSession,
    withMicrophone: (() -> Unit) -> Unit, withCapture: (Boolean, () -> Unit) -> Unit, close: () -> Unit) {
    val mode = state.mode ?: return
    val canChange = state.recordingSince == null && !state.savingVideo && state.streamStatus == StreamStatus.OFF
    LaunchedEffect(panel) {
        if (panel == Panel.AUDIO) session.refreshAudioDevices()
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = close, sheetState = sheetState) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding()
            .padding(start = 22.dp, end = 22.dp, bottom = 22.dp)) {
            Text(when (panel) {
                Panel.RESOLUTION -> stringResource(R.string.resolution)
                Panel.FPS -> stringResource(R.string.frame_rate)
                Panel.AUDIO -> stringResource(R.string.microphone)
                Panel.SETTINGS -> stringResource(R.string.camera_settings)
                Panel.STREAM -> stringResource(R.string.stream_settings)
            }, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 10.dp))
            when (panel) {
                Panel.RESOLUTION -> {
                    val locale = LocalConfiguration.current.locales[0]
                    resolutionGroups(state.modes).forEach { group ->
                        val first = group.first()
                        val format = stringResource(if (first.mjpeg) R.string.format_mjpeg else R.string.format_yuy2)
                        val maxFps = fpsLabel(first, locale)
                        val detail = stringResource(
                            if (group.size == 1) R.string.resolution_detail_single else R.string.resolution_detail_range,
                            format,
                            maxFps,
                        )
                        Choice(
                            stringResource(R.string.resolution_value, first.width, first.height),
                            mode in group,
                            canChange,
                            detail,
                        ) { session.selectResolution(resolutionCandidates(group, mode.fps)); close() }
                    }
                }
                Panel.FPS -> state.modes.filter { it.width == mode.width && it.height == mode.height && it.mjpeg == mode.mjpeg }
                    .sortedByDescending { it.fps }.forEach { candidate ->
                        Choice(stringResource(R.string.fps_value, fpsLabel(candidate, LocalConfiguration.current.locales[0])), mode == candidate, canChange) {
                            session.mode(candidate); close()
                        }
                    }
                Panel.AUDIO -> AudioSettings(state, session, canChange, withMicrophone)
                Panel.SETTINGS -> ImageSettings(state, session, mode, canChange, close)
                Panel.STREAM -> StreamSettings(state, session, canChange, withCapture, close)
            }
        }
    }
}

@Composable
private fun StreamSettings(
    state: SessionState,
    session: UsbSession,
    canChange: Boolean,
    withCapture: (Boolean, () -> Unit) -> Unit,
    close: () -> Unit,
) {
    val context = LocalContext.current
    val config = state.streamConfig
    val streaming = state.streamStatus != StreamStatus.OFF
    val canToggleStream = state.recordingSince == null && !state.savingVideo
    var showKey by remember { mutableStateOf(false) }
    var confirmGoLive by remember { mutableStateOf(false) }
    var serverUrl by remember { mutableStateOf(config.serverUrl) }
    var streamKey by remember { mutableStateOf(config.streamKey) }
    var validationError by remember { mutableStateOf<String?>(null) }
    val wantsAudio = config.includeAudio && !state.options.muted && state.audioSource != null

    LaunchedEffect(config.serverUrl) {
        if (serverUrl != config.serverUrl) serverUrl = config.serverUrl
    }
    LaunchedEffect(config.streamKey) {
        if (streamKey != config.streamKey) streamKey = config.streamKey
    }

    val invalidUrlMessage = stringResource(R.string.stream_url_invalid)
    val startOrStop: () -> Unit = {
        if (streaming) {
            session.toggleStream()
        } else if (buildStreamUrl(serverUrl, streamKey) == null) {
            validationError = invalidUrlMessage
        } else {
            validationError = null
            confirmGoLive = true
        }
    }

    if (confirmGoLive) {
        val platformLabel = stringResource(presetLabelRes(config.preset))
        val resolutionLabel = streamResolutionLabel(config.resolution, context)
        val audioLabel = stringResource(if (wantsAudio) R.string.stream_confirm_audio_on else R.string.stream_confirm_audio_off)
        AlertDialog(
            onDismissRequest = { confirmGoLive = false },
            title = { Text(stringResource(R.string.stream_confirm_title)) },
            text = { Text(stringResource(R.string.stream_confirm_body, platformLabel, resolutionLabel, config.videoBitrateKbps, audioLabel)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmGoLive = false
                    close()
                    withCapture(wantsAudio) { session.toggleStream() }
                }) { Text(stringResource(R.string.stream_confirm_action)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmGoLive = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    Button(
        onClick = startOrStop,
        enabled = canToggleStream,
        colors = if (streaming) ButtonDefaults.buttonColors(
            containerColor = RecordColor,
            contentColor = Color(0xFF321014),
        ) else ButtonDefaults.buttonColors(),
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
    ) {
        Text(stringResource(if (streaming) R.string.stream_stop else R.string.stream_start))
    }

    if (validationError != null) {
        Text(
            validationError!!,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }

    if (streaming) {
        val statusText = when (state.streamStatus) {
            StreamStatus.CONNECTING -> stringResource(R.string.stream_connecting)
            StreamStatus.RECONNECTING -> stringResource(R.string.stream_reconnecting)
            StreamStatus.LIVE -> {
                val liveTag = stringResource(R.string.live)
                val header = stringResource(
                    R.string.status_with_detail,
                    liveTag,
                    state.streamSince?.let { elapsed(it) } ?: liveTag,
                )
                val kbps = (state.streamBitrateBps / 1000L).toInt()
                if (kbps > 0) stringResource(R.string.stream_tile_summary, header, kbps) else header
            }
            StreamStatus.OFF -> ""
        }
        Text(
            statusText,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }

    DropdownSetting(
        label = stringResource(R.string.stream_platform),
        currentLabel = stringResource(presetLabelRes(config.preset)),
        enabled = canChange,
        options = StreamPreset.entries.map { it to stringResource(presetLabelRes(it)) },
    ) { preset ->
        val nextUrl = when {
            preset != StreamPreset.CUSTOM -> preset.defaultUrl
            serverUrl == StreamPreset.TWITCH.defaultUrl ||
                serverUrl == StreamPreset.YOUTUBE.defaultUrl -> ""
            else -> serverUrl
        }
        serverUrl = nextUrl
        validationError = null
        session.streamConfig { current -> current.copy(preset = preset, serverUrl = nextUrl) }
    }

    OutlinedTextField(
        value = serverUrl,
        onValueChange = { url ->
            serverUrl = url
            validationError = null
            session.streamConfig { it.copy(serverUrl = url) }
        },
        label = { Text(stringResource(R.string.stream_server_url)) },
        enabled = canChange,
        singleLine = true,
        isError = validationError != null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )

    OutlinedTextField(
        value = streamKey,
        onValueChange = { key ->
            streamKey = key
            validationError = null
            session.streamConfig { it.copy(streamKey = key) }
        },
        label = { Text(stringResource(R.string.stream_key)) },
        enabled = canChange,
        singleLine = true,
        isError = validationError != null,
        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            TextButton(onClick = { showKey = !showKey }) {
                Text(stringResource(if (showKey) R.string.stream_key_hide else R.string.stream_key_show))
            }
        },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    )

    HorizontalDivider(Modifier.padding(vertical = 9.dp))

    DropdownSetting(
        label = stringResource(R.string.resolution),
        currentLabel = streamResolutionLabel(config.resolution, context),
        enabled = canChange,
        options = StreamResolution.entries.map { it to streamResolutionLabel(it, context) },
    ) { res ->
        session.streamConfig { it.copy(resolution = res) }
    }

    DropdownSetting(
        label = stringResource(R.string.frame_rate),
        currentLabel = streamFpsLabel(config.fps, context),
        enabled = canChange,
        options = StreamConfig.fpsChoices.map { it to streamFpsLabel(it, context) },
    ) { fps ->
        session.streamConfig { it.copy(fps = fps) }
    }

    FloatSetting(
        label = stringResource(R.string.stream_video_bitrate),
        value = config.videoBitrateKbps.toFloat(),
        range = 500f..12000f,
        display = { current ->
            val snapped = ((current / 250f).roundToInt() * 250).coerceIn(500, 12_000)
            context.getString(R.string.stream_kbps_value, snapped)
        },
        enabled = canChange,
    ) { value ->
        val snapped = ((value / 250f).roundToInt() * 250).coerceIn(500, 12_000)
        session.streamConfig { it.copy(videoBitrateKbps = snapped) }
    }

    DropdownSetting(
        label = stringResource(R.string.stream_keyframe_interval),
        currentLabel = stringResource(R.string.stream_seconds_value, config.keyframeIntervalSec),
        enabled = canChange,
        options = StreamConfig.keyframeChoices.map { it to stringResource(R.string.stream_seconds_value, it) },
    ) { sec ->
        session.streamConfig { it.copy(keyframeIntervalSec = sec) }
    }

    SwitchRow(stringResource(R.string.stream_include_audio), config.includeAudio, canChange) { value ->
        session.streamConfig { it.copy(includeAudio = value) }
    }

    if (config.includeAudio) {
        DropdownSetting(
            label = stringResource(R.string.stream_audio_bitrate),
            currentLabel = stringResource(R.string.stream_kbps_value, config.audioBitrateKbps),
            enabled = canChange,
            options = StreamConfig.audioBitrateChoices.map { it to stringResource(R.string.stream_kbps_value, it) },
        ) { kbps ->
            session.streamConfig { it.copy(audioBitrateKbps = kbps) }
        }
    }
}

private fun presetLabelRes(preset: StreamPreset): Int = when (preset) {
    StreamPreset.TWITCH -> R.string.stream_preset_twitch
    StreamPreset.YOUTUBE -> R.string.stream_preset_youtube
    StreamPreset.CUSTOM -> R.string.stream_preset_custom
}

private fun streamResolutionLabel(resolution: StreamResolution, context: android.content.Context): String = when (resolution) {
    StreamResolution.MATCH_CAMERA -> context.getString(R.string.stream_resolution_camera)
    else -> context.getString(R.string.resolution_value, resolution.width, resolution.height)
}

private fun streamFpsLabel(fps: Int, context: android.content.Context): String =
    if (fps <= 0) context.getString(R.string.stream_fps_camera)
    else context.getString(R.string.fps_value, fps.toString())

@Composable
private fun <T> DropdownSetting(
    label: String,
    currentLabel: String,
    enabled: Boolean,
    options: List<Pair<T, String>>,
    select: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Box {
            TextButton(onClick = { expanded = true }, enabled = enabled) { Text(currentLabel) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (value, text) ->
                    DropdownMenuItem(text = { Text(text) }, onClick = {
                        expanded = false
                        select(value)
                    })
                }
            }
        }
    }
}

@Composable
private fun AudioSettings(state: SessionState, session: UsbSession, canChange: Boolean,
    withMicrophone: (() -> Unit) -> Unit) {
    val context = LocalContext.current
    state.audioChoices.forEach { source ->
        Choice(source.name, state.options.audio == source.key, canChange) {
            session.options { it.copy(audio = source.key) }
        }
    }
    if (!canChange) {
        Text(
            stringResource(R.string.microphone_locked_while_active),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
    HorizontalDivider(Modifier.padding(vertical = 9.dp))
    SwitchRow(stringResource(R.string.mute_microphone), state.options.muted, canChange) { value ->
        session.options { it.copy(muted = value) }
    }
    if (state.audioSource != null && !state.options.muted) {
        SwitchRow(
            stringResource(R.string.noise_suppression),
            state.options.noiseSuppression,
            true,
            stringResource(R.string.noise_suppression_detail),
        ) { enabled ->
            session.options { it.copy(noiseSuppression = enabled) }
        }
        SwitchRow(stringResource(R.string.monitor_audio), state.options.monitor, true) { enabled ->
            if (enabled) withMicrophone { session.options { it.copy(monitor = true) } }
            else session.options { it.copy(monitor = false) }
        }
        if (state.options.monitor) {
            FloatSetting(stringResource(R.string.playback_volume), state.options.volume, 0f..1f,
                { context.getString(R.string.percent_value, (it * 100).roundToInt()) }) { volume -> session.options { it.copy(volume = volume) } }
        }
        if (state.options.monitor || state.recordingSince != null || state.streamStatus != StreamStatus.OFF) {
            val microphoneLevel = stringResource(R.string.microphone_level)
            LinearProgressIndicator(
                progress = { state.audioLevel },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(6.dp).clip(CircleShape)
                    .semantics { contentDescription = microphoneLevel },
                gapSize = 0.dp,
                drawStopIndicator = {},
            )
        }
    }
}

@Composable
private fun ImageSettings(state: SessionState, session: UsbSession, mode: StreamMode, canChange: Boolean, close: () -> Unit) {
    val context = LocalContext.current
    var confirmReset by remember { mutableStateOf(false) }
    SwitchRow(stringResource(R.string.mirror_image), state.options.transform.mirror, canChange) { value ->
        session.options { it.copy(transform = it.transform.copy(mirror = value)) }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.rotate_image), Modifier.weight(1f))
        TextButton(enabled = canChange, onClick = {
            session.options { it.copy(transform = it.transform.copy(rotation = (it.transform.rotation + 90) % 360)) }
        }) { Text(stringResource(R.string.degrees, state.options.transform.rotation)) }
    }
    val bitrate = state.options.bitrate
    SwitchRow(stringResource(R.string.auto_bitrate), bitrate == 0, canChange) { value ->
        session.options { it.copy(bitrate = if (value) 0 else videoBitrate(mode)) }
    }
    if (bitrate > 0) {
        FloatSetting(stringResource(R.string.video_bitrate), bitrate / 1_000_000f, 1f..48f,
            { context.getString(R.string.bitrate_value, it) }, canChange) { value ->
            session.options { it.copy(bitrate = (value * 1_000_000).roundToInt()) }
        }
    }
    FloatSetting(stringResource(R.string.photo_quality), state.options.jpegQuality.toFloat(), 60f..100f,
        { context.getString(R.string.percent_value, it.roundToInt()) }) { value -> session.options { it.copy(jpegQuality = value.roundToInt()) } }
    if (state.controls.isNotEmpty()) {
        HorizontalDivider(Modifier.padding(vertical = 9.dp))
        state.controls.forEach { (control, value) ->
            WebcamControl(control, value, state.controls) { session.control(control, it) }
        }
    }
    HorizontalDivider(Modifier.padding(vertical = 9.dp))
    TextButton(
        onClick = { confirmReset = true },
        enabled = canChange,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(stringResource(R.string.reset_defaults))
    }
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.reset_camera_confirm_title)) },
            text = { Text(stringResource(R.string.reset_camera_confirm_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    session.resetSettings()
                    close()
                }) { Text(stringResource(R.string.reset_action)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun WebcamControl(control: Control, value: ControlValue, values: Map<Control, ControlValue>,
    change: (Int) -> Unit) {
    val context = LocalContext.current
    val label = stringResource(control.labelRes)
    val locale = LocalConfiguration.current.locales[0]
    when (control) {
        Control.AUTO_FOCUS, Control.AUTO_WHITE_BALANCE ->
            SwitchRow(label, value.current != 0, true) { change(if (it) 1 else 0) }
        Control.EXPOSURE_PRIORITY -> {
            val autoExposure = (values[Control.EXPOSURE_MODE]?.current ?: 2) in listOf(2, 8)
            SwitchRow(label, value.current == 0, autoExposure, stringResource(R.string.constant_frame_rate_detail)) {
                change(if (it) 0 else 1)
            }
        }
        Control.EXPOSURE_MODE -> {
            val modes = mapOf(1 to R.string.manual, 2 to R.string.automatic, 4 to R.string.shutter_priority, 8 to R.string.aperture_priority)
                .filterKeys { it and value.max != 0 }
            if (modes.size > 1) {
                var menu by remember { mutableStateOf(false) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(label, Modifier.weight(1f))
                    Box {
                        TextButton(onClick = { menu = true }) { Text(stringResource(modes[value.current] ?: R.string.select)) }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            modes.forEach { (id, label) ->
                                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { menu = false; change(id) })
                            }
                        }
                    }
                }
            }
        }
        else -> {
            val enabled = when (control) {
                Control.FOCUS -> (values[Control.AUTO_FOCUS]?.current ?: 0) == 0
                Control.WHITE_BALANCE -> (values[Control.AUTO_WHITE_BALANCE]?.current ?: 0) == 0
                Control.EXPOSURE -> (values[Control.EXPOSURE_MODE]?.current ?: 1) in listOf(1, 4)
                else -> true
            }
            val display: (Float) -> String = when (control) {
                Control.EXPOSURE -> { current -> context.getString(R.string.exposure_value, current / 10f) }
                Control.WHITE_BALANCE -> { current -> context.getString(R.string.kelvin_value, current.roundToInt()) }
                else -> { current -> String.format(locale, "%d", current.roundToInt()) }
            }
            FloatSetting(label, value.current.toFloat(), value.min.toFloat()..value.max.toFloat(), display, enabled) {
                change(it.roundToInt())
            }
        }
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, enabled: Boolean, detail: String? = null, select: () -> Unit) {
    Surface(onClick = select, enabled = enabled, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        shape = RoundedCornerShape(12.dp),
        color = if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 13.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyMedium)
                if (detail != null) {
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            if (selected) Box(Modifier.size(9.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
        }
    }
}

@Composable
private fun SwitchRow(label: String, value: Boolean, enabled: Boolean, detail: String? = null, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(checked = value, enabled = enabled, onCheckedChange = change,
            modifier = Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun FloatSetting(label: String, value: Float, range: ClosedFloatingPointRange<Float>, display: (Float) -> String,
    enabled: Boolean = true, change: (Float) -> Unit) {
    var dragged by remember(value) { mutableFloatStateOf(value.coerceIn(range)) }
    var activeDrag by remember { mutableStateOf(false) }
    val currentOnChange by rememberUpdatedState(change)
    val currentRange by rememberUpdatedState(range)
    val layoutDirection = LocalLayoutDirection.current
    val thumbRadiusPx = with(LocalDensity.current) { 9.dp.toPx() }
    val colors = MaterialTheme.colorScheme
    val activeTrackColor = if (enabled) colors.primary else colors.onSurface.copy(alpha = 0.38f)
    val inactiveTrackColor = if (enabled) colors.secondaryContainer else colors.onSurface.copy(alpha = 0.12f)
    val thumbColor = if (enabled) colors.primary else colors.onSurface.copy(alpha = 0.38f)
    val formatted = display(dragged)

    Column(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
            contentDescription = label
            stateDescription = formatted
            progressBarRangeInfo = ProgressBarRangeInfo(dragged.coerceIn(range), range)
            if (enabled) {
                setProgress { target ->
                    val clamped = target.coerceIn(range)
                    dragged = clamped
                    currentOnChange(clamped)
                    true
                }
            }
        }
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(formatted, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
        }
        Canvas(
            Modifier.fillMaxWidth().height(44.dp)
                .pointerInput(enabled, range, layoutDirection, thumbRadiusPx) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        try {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val slop = viewConfiguration.touchSlop
                            var totalDx = 0f
                            var totalDy = 0f
                            var dragging = false
                            var lastX = down.position.x
                            var committed = dragged

                            while (true) {
                                val event = awaitPointerEvent()
                                val pointer = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!pointer.pressed) {
                                    if (dragging) currentOnChange(committed)
                                    break
                                }
                                val delta = pointer.positionChange()
                                if (!dragging) {
                                    totalDx += delta.x
                                    totalDy += delta.y
                                    val absDx = abs(totalDx)
                                    val absDy = abs(totalDy)
                                    if (absDy > slop && absDy >= absDx) break
                                    if (absDx > slop && absDx > absDy * 1.25f) {
                                        dragging = true
                                        activeDrag = true
                                        pointer.consume()
                                        lastX = pointer.position.x
                                        committed = sliderValueForX(
                                            lastX,
                                            size.width.toFloat(),
                                            thumbRadiusPx,
                                            layoutDirection,
                                            currentRange,
                                        )
                                        dragged = committed
                                    }
                                } else {
                                    pointer.consume()
                                    if (pointer.position.x != lastX) {
                                        lastX = pointer.position.x
                                        committed = sliderValueForX(
                                            lastX,
                                            size.width.toFloat(),
                                            thumbRadiusPx,
                                            layoutDirection,
                                            currentRange,
                                        )
                                        dragged = committed
                                    }
                                }
                            }
                        } finally {
                            activeDrag = false
                        }
                    }
                }
        ) {
            val span = range.endInclusive - range.start
            val fraction = if (span > 0f) ((dragged - range.start) / span).coerceIn(0f, 1f) else 0f
            val visualFraction = if (layoutDirection == LayoutDirection.Rtl) 1f - fraction else fraction
            val trackStart = thumbRadiusPx
            val trackEnd = (size.width - thumbRadiusPx).coerceAtLeast(trackStart + 1f)
            val thumbX = trackStart + visualFraction * (trackEnd - trackStart)
            val centerY = size.height / 2f
            val stroke = 4.dp.toPx()

            drawLine(inactiveTrackColor, Offset(trackStart, centerY), Offset(trackEnd, centerY), stroke, StrokeCap.Round)
            val activeStart = if (layoutDirection == LayoutDirection.Rtl) thumbX else trackStart
            val activeEnd = if (layoutDirection == LayoutDirection.Rtl) trackEnd else thumbX
            drawLine(activeTrackColor, Offset(activeStart, centerY), Offset(activeEnd, centerY), stroke, StrokeCap.Round)
            if (activeDrag) {
                drawCircle(thumbColor.copy(alpha = 0.16f), 18.dp.toPx(), Offset(thumbX, centerY))
            }
            drawCircle(thumbColor, thumbRadiusPx, Offset(thumbX, centerY))
        }
    }
}

private fun sliderValueForX(
    pointerX: Float,
    width: Float,
    thumbRadiusPx: Float,
    layoutDirection: LayoutDirection,
    range: ClosedFloatingPointRange<Float>,
): Float {
    val trackStart = thumbRadiusPx
    val trackEnd = (width - thumbRadiusPx).coerceAtLeast(trackStart + 1f)
    val rawFraction = ((pointerX - trackStart) / (trackEnd - trackStart)).coerceIn(0f, 1f)
    val fraction = if (layoutDirection == LayoutDirection.Rtl) 1f - rawFraction else rawFraction
    return (range.start + fraction * (range.endInclusive - range.start)).coerceIn(range)
}
