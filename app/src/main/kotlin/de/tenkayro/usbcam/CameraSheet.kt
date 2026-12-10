package de.tenkayro.usbcam

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
    withMicrophone: (() -> Unit) -> Unit, close: () -> Unit) {
    val mode = state.mode ?: return
    val canChange = state.recordingSince == null && !state.savingVideo
    ModalBottomSheet(onDismissRequest = close) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
            .padding(start = 22.dp, end = 22.dp, bottom = 22.dp)) {
            Text(when (panel) {
                Panel.RESOLUTION -> stringResource(R.string.resolution)
                Panel.FPS -> stringResource(R.string.frame_rate)
                Panel.AUDIO -> stringResource(R.string.microphone)
                Panel.SETTINGS -> stringResource(R.string.camera_settings)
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
    HorizontalDivider(Modifier.padding(vertical = 9.dp))
    SwitchRow(stringResource(R.string.mute_microphone), state.options.muted, canChange) { value ->
        session.options { it.copy(muted = value) }
    }
    if (state.audioSource != null && !state.options.muted) {
        SwitchRow(stringResource(R.string.monitor_audio), state.options.monitor, true) { enabled ->
            if (enabled) withMicrophone { session.options { it.copy(monitor = true) } }
            else session.options { it.copy(monitor = false) }
        }
        if (state.options.monitor) {
            FloatSetting(stringResource(R.string.playback_volume), state.options.volume, 0f..1f,
                { context.getString(R.string.percent_value, (it * 100).roundToInt()) }) { volume -> session.options { it.copy(volume = volume) } }
        }
        val microphoneLevel = stringResource(R.string.microphone_level)
        LinearProgressIndicator(progress = { state.audioLevel }, modifier = Modifier.fillMaxWidth()
            .semantics { contentDescription = microphoneLevel })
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
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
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
