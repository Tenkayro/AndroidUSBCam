package de.tenkayro.usbcam

import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalConfiguration
import de.tenkayro.usbcam.update.UpdateDialog
import de.tenkayro.usbcam.update.UpdateState
import de.tenkayro.usbcam.update.UpdateViewModel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import de.tenkayro.usbcam.uvc.StreamMode
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private val LiveColor = Color(0xFF81E1CF)
private val RecordColor = Color(0xFFFF737C)
private val ConnectingColor = Color(0xFFFFCA62)
internal enum class Panel { RESOLUTION, FPS, AUDIO, SETTINGS, STREAM }

@Composable
internal fun CameraScreen(state: SessionState, session: UsbSession, requestCamera: () -> Unit,
    withMicrophone: (() -> Unit) -> Unit, withCapture: (Boolean, () -> Unit) -> Unit,
    openRecent: (Capture) -> Unit, immersive: (Boolean) -> Unit,
    updates: UpdateViewModel, foreground: Boolean, installAllowed: Boolean, installUpdate: () -> Unit,
    orientation: AppOrientation, changeOrientation: (AppOrientation) -> Unit) {
    var fullscreen by rememberSaveable { mutableStateOf(false) }
    var panel by rememberSaveable { mutableStateOf<Panel?>(null) }
    var appSettings by rememberSaveable { mutableStateOf(false) }
    var updateDialog by rememberSaveable { mutableStateOf(false) }
    var seenRelease by rememberSaveable { mutableStateOf<String?>(null) }
    val update by updates.state.collectAsState()
    val automatic by updates.automatic.collectAsState()
    val showUpdate = updateDialog && (update is UpdateState.Available || update is UpdateState.Downloading || update is UpdateState.Ready)
    val idle = state.recordingSince == null && !state.savingVideo && !state.takingPhoto && state.streamStatus == StreamStatus.OFF
    val updateAllowed = idle && state.connection in setOf(Connection.LIVE, Connection.WAITING, Connection.ERROR)
    val live = state.connection == Connection.LIVE
    LaunchedEffect(update, foreground, updateAllowed, fullscreen) {
        if (!foreground || !updateAllowed || fullscreen) return@LaunchedEffect
        val offered = (update as? UpdateState.Available)?.release
        if (offered != null && seenRelease != offered.version) {
            seenRelease = offered.version
            updateDialog = true
        }
        val ready = update as? UpdateState.Ready ?: return@LaunchedEffect
        if (ready.offerInstaller) {
            updates.handledInstallerOffer()
            if (installAllowed) {
                updateDialog = false
                installUpdate()
            } else updateDialog = true
        }
    }
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    LaunchedEffect(fullscreen) { immersive(fullscreen) }
    BackHandler(fullscreen) { fullscreen = false }

    val isCurrentlyLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val rotateScreen: () -> Unit = {
        changeOrientation(nextToggleOrientation(orientation, isCurrentlyLandscape))
    }

    val record: () -> Unit = {
        if (state.recordingSince == null) {
            withCapture(!state.options.muted && state.audioSource != null) { session.toggleVideo() }
        } else {
            session.toggleVideo()
        }
    }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val landscape = maxWidth > maxHeight && maxWidth >= 550.dp
            val shape = RoundedCornerShape(if (fullscreen) 0.dp else 24.dp)
            if (fullscreen) {
                CameraPreview(Modifier.fillMaxSize(), shape, state, session, requestCamera, true, rotateScreen) { fullscreen = false }
                Box(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 14.dp)) {
                    Actions(state, session, record, openRecent, Modifier.clip(RoundedCornerShape(26.dp))
                        .background(MaterialTheme.colorScheme.surface).padding(horizontal = 10.dp, vertical = 4.dp))
                }
                if (state.message != null && state.connection != Connection.ERROR) {
                    Box(Modifier.align(Alignment.TopCenter).padding(top = 52.dp, start = 16.dp, end = 16.dp)
                        .clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface)) {
                        Message(state, session)
                    }
                }
            } else if (landscape) {
                Row(Modifier.fillMaxSize().padding(
                    start = insets.calculateStartPadding(direction) + 12.dp,
                    top = insets.calculateTopPadding() + 6.dp,
                    end = insets.calculateEndPadding(direction) + 12.dp,
                    bottom = insets.calculateBottomPadding() + 6.dp,
                ), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    CameraPreview(Modifier.weight(1f).fillMaxHeight(), shape, state, session, requestCamera, false, rotateScreen) { fullscreen = true }
                    Column(Modifier.width(250.dp).fillMaxHeight().verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Header(state, session, true, rotateScreen) { appSettings = true }
                        QuickSettings(state) { panel = it }
                        Actions(state, session, record, openRecent)
                        Message(state, session)
                    }
                }
            } else {
                Column(Modifier.fillMaxSize().padding(
                    start = insets.calculateStartPadding(direction) + 16.dp,
                    top = insets.calculateTopPadding() + 8.dp,
                    end = insets.calculateEndPadding(direction) + 16.dp,
                    bottom = insets.calculateBottomPadding() + 10.dp,
                ), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Header(state, session, false, rotateScreen) { appSettings = true }
                    CameraPreview(Modifier.fillMaxWidth().weight(1f), shape, state, session, requestCamera, false, rotateScreen) { fullscreen = true }
                    QuickSettings(state) { panel = it }
                    Message(state, session)
                    Actions(state, session, record, openRecent, Modifier.fillMaxWidth())
                }
            }
        }
    }

    LaunchedEffect(live) { if (!live) panel = null }
    panel?.takeIf { live && !appSettings && !showUpdate }?.let { CameraSheet(it, state, session, withMicrophone, withCapture) { panel = null } }
    if (appSettings && !showUpdate) {
        AppSettings(idle, orientation, changeOrientation, update, automatic, updates::automatic,
            updates::checkNow, { updateDialog = true }) {
            appSettings = false
        }
    }
    if (showUpdate && updateAllowed && !fullscreen) {
        UpdateDialog(update, installAllowed, updates::download, updates::cancelDownload,
            install = { if (installAllowed) updateDialog = false; installUpdate() },
            discard = updates::discard, dismiss = { updateDialog = false })
    }
}

@Composable
private fun Header(state: SessionState, session: UsbSession, compact: Boolean, onRotate: () -> Unit, openAppSettings: () -> Unit) {
    var chooseCamera by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().height(if (compact) 50.dp else 60.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(if (compact) 36.dp else 43.dp).clip(RoundedCornerShape(13.dp))
            .background(colorResource(R.color.brand_background)), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_usbcam), contentDescription = null,
                tint = Color.Unspecified, modifier = Modifier.fillMaxSize())
        }
        Spacer(Modifier.width(4.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.app_name), style = if (compact) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold)
            state.camera?.let {
                Text(it.name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (state.cameras.size > 1) {
            Box {
                TextButton(onClick = { chooseCamera = true },
                    enabled = state.recordingSince == null && !state.savingVideo) { Text(stringResource(R.string.switch_camera)) }
                DropdownMenu(expanded = chooseCamera, onDismissRequest = { chooseCamera = false }) {
                    state.cameras.forEach { camera ->
                        DropdownMenuItem(text = { Text(camera.name) }, onClick = {
                            chooseCamera = false
                            session.select(camera.id)
                        })
                    }
                }
            }
        }
        val iconColor = MaterialTheme.colorScheme.onSurfaceVariant
        val rotateDescription = stringResource(R.string.rotate_screen)
        IconButton(onClick = onRotate, modifier = Modifier.semantics { contentDescription = rotateDescription }) {
            RotateGlyph(iconColor, Modifier.size(21.dp))
        }
        val settingsDescription = stringResource(R.string.app_settings)
        IconButton(onClick = openAppSettings, modifier = Modifier.semantics { contentDescription = settingsDescription }) {
            Canvas(Modifier.size(21.dp)) {
                val radius = size.minDimension / 2
                val stroke = 1.65.dp.toPx()
                val outline = Path()
                repeat(32) { index ->
                    val angle = (index - .5) * Math.PI / 16
                    val outer = index % 4 == 1 || index % 4 == 2
                    val distance = radius * if (outer) .87f else .68f
                    val offset = center + Offset(kotlin.math.cos(angle).toFloat(), kotlin.math.sin(angle).toFloat()) * distance
                    if (index == 0) outline.moveTo(offset.x, offset.y) else outline.lineTo(offset.x, offset.y)
                }
                outline.close()
                drawPath(outline, iconColor, style = Stroke(stroke))
                drawCircle(iconColor, radius * .28f, style = Stroke(stroke))
            }
        }
    }
}

@Composable
private fun RotateGlyph(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val stroke = 1.65.dp.toPx()
        val rectW = size.width * 0.42f
        val rectH = size.height * 0.56f
        val left = (size.width - rectW) / 2f
        val top = (size.height - rectH) / 2f
        drawRoundRect(
            color = color,
            topLeft = Offset(left, top),
            size = Size(rectW, rectH),
            cornerRadius = CornerRadius(2.5.dp.toPx()),
            style = Stroke(stroke),
        )
        drawArc(
            color = color,
            startAngle = -55f,
            sweepAngle = 245f,
            useCenter = false,
            topLeft = Offset(stroke, stroke),
            size = Size(size.width - 2 * stroke, size.height - 2 * stroke),
            style = Stroke(stroke, cap = StrokeCap.Round),
        )
        val ax = size.width * 0.72f
        val ay = size.height * 0.14f
        val tip = size.minDimension * 0.16f
        drawLine(color, Offset(ax, ay), Offset(ax - tip, ay + tip * 0.2f), stroke, StrokeCap.Round)
        drawLine(color, Offset(ax, ay), Offset(ax - tip * 0.25f, ay - tip * 0.9f), stroke, StrokeCap.Round)
    }
}

@Composable
private fun CameraPreview(modifier: Modifier, shape: RoundedCornerShape, state: SessionState, session: UsbSession,
    requestCamera: () -> Unit, fullscreen: Boolean, onRotate: () -> Unit, fullscreenToggle: () -> Unit) {
    Box(modifier.clip(shape).background(Color(0xFF080B0D))) {
        AndroidView(factory = { context ->
            TextureView(context).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) =
                        session.previewAvailable(surface)
                    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) =
                        session.previewResized()
                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                        session.previewDestroyed(surface)
                        return false
                    }
                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                }
            }
        }, modifier = Modifier.fillMaxSize())

        if (state.connection != Connection.LIVE) {
            Waiting(state, session, requestCamera, Modifier.align(Alignment.Center))
        } else {
            val badge = state.captureBadge()
            val pulsing = badge == CaptureBadge.REC || badge == CaptureBadge.STREAM_LIVE
            val dotAlpha = if (pulsing) {
                val transition = rememberInfiniteTransition(label = "status_dot")
                val animated by transition.animateFloat(
                    initialValue = 1f,
                    targetValue = 0.35f,
                    animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse),
                    label = "status_dot_alpha",
                )
                animated
            } else 1f
            val pillColor = when (badge) {
                CaptureBadge.REC, CaptureBadge.STREAM_LIVE -> Color(0xD9381216)
                CaptureBadge.STREAM_CONNECTING, CaptureBadge.STREAM_RECONNECTING, CaptureBadge.SAVING -> Color(0xD9332610)
                CaptureBadge.PREVIEW -> Color(0xCA152024)
            }
            val dotColor = when (badge) {
                CaptureBadge.REC, CaptureBadge.STREAM_LIVE -> RecordColor
                CaptureBadge.STREAM_CONNECTING, CaptureBadge.STREAM_RECONNECTING, CaptureBadge.SAVING -> ConnectingColor
                CaptureBadge.PREVIEW -> LiveColor
            }
            val badgeTag = when (badge) {
                CaptureBadge.REC, CaptureBadge.SAVING -> stringResource(R.string.rec)
                CaptureBadge.STREAM_CONNECTING, CaptureBadge.STREAM_RECONNECTING, CaptureBadge.STREAM_LIVE -> stringResource(R.string.live)
                CaptureBadge.PREVIEW -> null
            }
            val detailText = when (badge) {
                CaptureBadge.REC -> {
                    val duration = elapsed(state.recordingSince!!)
                    if (state.recordingHasAudio) duration else stringResource(R.string.without_audio, duration)
                }
                CaptureBadge.SAVING -> stringResource(R.string.saving)
                CaptureBadge.STREAM_CONNECTING -> stringResource(R.string.stream_connecting)
                CaptureBadge.STREAM_RECONNECTING -> stringResource(R.string.stream_reconnecting)
                CaptureBadge.STREAM_LIVE -> {
                    val duration = state.streamSince?.let { elapsed(it) } ?: stringResource(R.string.live)
                    val base = if (state.streamHasAudio) duration else stringResource(R.string.without_audio, duration)
                    val kbps = (state.streamBitrateBps / 1000L).toInt()
                    if (kbps > 0) stringResource(R.string.stream_tile_summary, base, kbps) else base
                }
                CaptureBadge.PREVIEW -> stringResource(R.string.preview)
            }
            Surface(Modifier.align(Alignment.TopStart).padding(12.dp), color = pillColor, shape = CircleShape) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor.copy(alpha = dotAlpha)))
                    if (badgeTag != null) {
                        Text(badgeTag, color = Color.White, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                        Text("·", color = Color.White.copy(alpha = 0.72f), style = MaterialTheme.typography.labelMedium)
                    }
                    Text(detailText, color = Color.White, style = MaterialTheme.typography.labelMedium)
                }
            }
            Row(Modifier.align(Alignment.TopEnd).padding(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (fullscreen) {
                    val rotateDescription = stringResource(R.string.rotate_screen)
                    IconButton(onClick = onRotate, modifier = Modifier.semantics { contentDescription = rotateDescription }) {
                        Box(Modifier.size(36.dp).clip(CircleShape).background(Color(0xCA152024)), contentAlignment = Alignment.Center) {
                            RotateGlyph(Color.White, Modifier.size(18.dp))
                        }
                    }
                }
                val fullscreenDescription = stringResource(R.string.fullscreen)
                IconButton(onClick = fullscreenToggle, modifier = Modifier.semantics { contentDescription = fullscreenDescription }) {
                    Box(Modifier.size(36.dp).clip(CircleShape).background(Color(0xCA152024)), contentAlignment = Alignment.Center) {
                        Canvas(Modifier.size(18.dp)) {
                            val left = size.width * .15f
                            val right = size.width * .85f
                            val line = size.width * .23f
                            for (x in listOf(left, right)) for (y in listOf(left, right)) {
                                drawLine(Color.White, Offset(x, y), Offset(x + if (x == left) line else -line, y), 1.8.dp.toPx())
                                drawLine(Color.White, Offset(x, y), Offset(x, y + if (y == left) line else -line), 1.8.dp.toPx())
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Waiting(state: SessionState, session: UsbSession, requestCamera: () -> Unit, modifier: Modifier) {
    val progress = state.connection == Connection.OPENING || state.connection == Connection.USB_PERMISSION
    val title = when (state.connection) {
        Connection.CAMERA_PERMISSION -> stringResource(R.string.camera_permission)
        Connection.USB_PERMISSION -> stringResource(R.string.usb_permission)
        Connection.OPENING -> stringResource(R.string.opening_camera)
        Connection.ERROR -> stringResource(R.string.connection_failed)
        else -> stringResource(R.string.connect_webcam)
    }
    val detail = when (state.connection) {
        Connection.CAMERA_PERMISSION -> stringResource(R.string.camera_permission_detail)
        Connection.USB_PERMISSION -> stringResource(R.string.usb_permission_detail)
        Connection.ERROR -> state.message ?: stringResource(R.string.check_connection)
        Connection.WAITING, Connection.IDLE -> stringResource(R.string.preview_automatic)
        else -> null
    }
    Column(modifier.padding(18.dp).widthIn(max = 300.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(11.dp)) {
        Box(Modifier.size(58.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xFF192426)),
            contentAlignment = Alignment.Center) {
            if (progress) CircularProgressIndicator(Modifier.size(27.dp), color = LiveColor, strokeWidth = 2.dp)
            else CameraGlyph(LiveColor, Modifier.size(30.dp))
        }
        Text(title, color = Color(0xFFE9F1F1), style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        if (detail != null) Text(detail, color = Color(0xFF9FB0B1), style = MaterialTheme.typography.bodySmall,
            textAlign = TextAlign.Center)
        if (state.connection == Connection.CAMERA_PERMISSION) {
            FilledTonalButton(onClick = requestCamera) { Text(stringResource(R.string.allow_access)) }
        }
        if (state.connection == Connection.ERROR) {
            FilledTonalButton(onClick = { session.retry() }) { Text(stringResource(R.string.retry)) }
        }
    }
}

@Composable
private fun QuickSettings(state: SessionState, open: (Panel) -> Unit) {
    if (state.connection != Connection.LIVE) return
    val idle = state.recordingSince == null && !state.savingVideo && state.streamStatus == StreamStatus.OFF
    val mode = state.mode ?: return
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            SettingTile(stringResource(R.string.resolution), stringResource(R.string.resolution_value, mode.width, mode.height), idle, Modifier.weight(1f)) { open(Panel.RESOLUTION) }
            SettingTile(stringResource(R.string.frame_rate), stringResource(R.string.fps_value, fpsLabel(mode, LocalConfiguration.current.locales[0])), idle, Modifier.weight(1f)) { open(Panel.FPS) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            if (state.audioChoices.isNotEmpty()) SettingTile(stringResource(R.string.microphone),
                if (state.options.muted) stringResource(R.string.muted) else state.audioSource ?: stringResource(R.string.off),
                true, Modifier.weight(1f)) { open(Panel.AUDIO) }
            SettingTile(stringResource(R.string.camera), stringResource(R.string.settings), true, Modifier.weight(1f)) { open(Panel.SETTINGS) }
        }
        val streamSummary = when (state.streamStatus) {
            StreamStatus.OFF -> {
                val presetLabel = stringResource(when (state.streamConfig.preset) {
                    StreamPreset.TWITCH -> R.string.stream_preset_twitch
                    StreamPreset.YOUTUBE -> R.string.stream_preset_youtube
                    StreamPreset.CUSTOM -> R.string.stream_preset_custom
                })
                stringResource(R.string.stream_tile_summary, presetLabel, state.streamConfig.videoBitrateKbps)
            }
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
        }
        SettingTile(stringResource(R.string.stream), streamSummary, true, Modifier.fillMaxWidth()) { open(Panel.STREAM) }
        if ((state.options.monitor || state.recordingSince != null || state.streamStatus != StreamStatus.OFF) &&
            state.audioSource != null && !state.options.muted) {
            val microphoneLevel = stringResource(R.string.microphone_level)
            LinearProgressIndicator(progress = { state.audioLevel }, modifier = Modifier.fillMaxWidth().height(3.dp)
                .semantics { contentDescription = microphoneLevel })
        }
    }
}

@Composable
private fun SettingTile(label: String, value: String, enabled: Boolean, modifier: Modifier, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.clip(RoundedCornerShape(13.dp)).background(colors.surfaceContainer)
        .clickable(enabled = enabled, onClick = click).padding(horizontal = 11.dp, vertical = 9.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
            color = colors.onSurface.copy(alpha = if (enabled) 1f else .65f))
    }
}

@Composable
private fun Actions(state: SessionState, session: UsbSession, record: () -> Unit,
    openRecent: (Capture) -> Unit, modifier: Modifier = Modifier) {
    val live = state.connection == Connection.LIVE
    val recording = state.recordingSince != null
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically) {
        val capture = state.recent
        val recentDescription = stringResource(R.string.open_recent)
        IconButton(onClick = { capture?.let(openRecent) }, enabled = capture != null,
            modifier = Modifier.semantics { contentDescription = recentDescription }) {
            val color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (capture != null) 1f else .45f)
            Canvas(Modifier.size(23.dp)) {
                val stroke = 1.7.dp.toPx()
                drawRoundRect(color, Offset(stroke, stroke), Size(size.width - 2 * stroke, size.height - 2 * stroke),
                    CornerRadius(stroke * 2), style = Stroke(stroke))
                drawCircle(color, stroke, Offset(size.width * .36f, size.height * .34f))
                drawLine(color, Offset(size.width * .21f, size.height * .72f), Offset(size.width * .46f, size.height * .53f),
                    stroke, StrokeCap.Round)
                drawLine(color, Offset(size.width * .46f, size.height * .53f), Offset(size.width * .63f, size.height * .68f),
                    stroke, StrokeCap.Round)
                drawLine(color, Offset(size.width * .63f, size.height * .68f), Offset(size.width * .79f, size.height * .48f),
                    stroke, StrokeCap.Round)
            }
        }
        FilledTonalButton(onClick = { session.photo() }, enabled = live && !state.takingPhoto,
            modifier = Modifier.height(49.dp), contentPadding = PaddingValues(horizontal = 13.dp)) {
            CameraGlyph(MaterialTheme.colorScheme.onSecondaryContainer, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.photo))
        }
        Button(onClick = record, enabled = (live && !state.savingVideo && state.streamStatus == StreamStatus.OFF) || recording,
            colors = if (recording) ButtonDefaults.buttonColors(containerColor = RecordColor, contentColor = Color(0xFF321014))
                else ButtonDefaults.buttonColors(), modifier = Modifier.height(49.dp), contentPadding = PaddingValues(horizontal = 13.dp)) {
            Canvas(Modifier.size(12.dp)) {
                val color = if (live) RecordColor else Color(0xFF798387)
                if (recording) drawRoundRect(Color(0xFF321014), cornerRadius = CornerRadius(2.dp.toPx()))
                else drawCircle(color)
            }
            Spacer(Modifier.width(7.dp))
            Text(if (recording) stringResource(R.string.stop) else if (state.savingVideo) stringResource(R.string.saving) else stringResource(R.string.video))
        }
    }
}

@Composable
private fun Message(state: SessionState, session: UsbSession) {
    val message = state.message ?: return
    if (state.connection == Connection.ERROR) return
    LaunchedEffect(message) {
        delay(4400)
        session.dismissMessage()
    }
    Text(message, Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun CameraGlyph(color: Color, modifier: Modifier) {
    Canvas(modifier) {
        val stroke = size.minDimension * .077f
        drawRoundRect(color, Offset(size.width * .08f, size.height * .29f),
            Size(size.width * .84f, size.height * .56f), CornerRadius(size.width * .12f), style = Stroke(stroke))
        drawLine(color, Offset(size.width * .34f, size.height * .18f), Offset(size.width * .66f, size.height * .18f),
            stroke, StrokeCap.Round)
        drawCircle(color, size.width * .16f, Offset(size.width * .50f, size.height * .57f), style = Stroke(stroke))
    }
}

@Composable
private fun elapsed(start: Long): String {
    var seconds by remember(start) { mutableLongStateOf(0) }
    LaunchedEffect(start) {
        while (true) {
            seconds = (android.os.SystemClock.elapsedRealtime() - start) / 1000
            delay(250)
        }
    }
    return stringResource(R.string.duration, seconds / 60, seconds % 60)
}

internal fun fpsLabel(mode: StreamMode, locale: Locale): String {
    val rounded = mode.fps.roundToInt()
    return if (abs(mode.fps - rounded) < .02) String.format(locale, "%d", rounded)
    else String.format(locale, "%.2f", mode.fps)
}
