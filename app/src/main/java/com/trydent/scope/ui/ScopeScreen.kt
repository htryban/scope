package com.trydent.scope.ui

import android.view.HapticFeedbackConstants
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cable
import androidx.compose.material.icons.rounded.Flip
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.automirrored.rounded.RotateLeft
import androidx.compose.material.icons.automirrored.rounded.RotateRight
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.trydent.scope.ScopeEngine
import com.trydent.scope.ScopeEvent
import com.trydent.scope.ScopeState
import com.trydent.scope.capture.Capture
import com.trydent.scope.usb.PixelFormat
import com.trydent.scope.usb.VideoMode
import com.trydent.scope.view.Renderer
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private val Record = Color(0xFFFF453A)
private val Panel = Color(0xFF1C1C1F)

@Composable
fun ScopeScreen(
    engine: ScopeEngine,
    viewer: ViewerState,
    onAllowCamera: () -> Unit,
    onOpen: (Capture) -> Unit,
    onBars: (Boolean) -> Unit,
    onViewChanged: () -> Unit,
) {
    val state by engine.state.collectAsState()
    val live = state as? ScopeState.Live
    val recording by engine.recording.collectAsState()
    val last by engine.lastCapture.collectAsState()
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    var controls by remember { mutableStateOf(true) }
    var picking by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val flash = remember { Animatable(0f) }

    LaunchedEffect(live?.mode) { live?.mode?.let { viewer.setPicture(it.width, it.height) } }
    LaunchedEffect(viewer) { snapshotFlow { viewer.look }.collect(engine.renderer::setLook) }
    LaunchedEffect(live == null) { if (live == null) { controls = true; picking = false } }
    LaunchedEffect(controls) { onBars(controls) }
    DisposableEffect(live != null) { view.keepScreenOn = live != null; onDispose { view.keepScreenOn = false } }
    LaunchedEffect(engine) {
        engine.events.collect {
            when (it) {
                ScopeEvent.PhotoTaken -> { view.click(); flash.snapTo(0.75f); flash.animateTo(0f, tween(260)) }
                is ScopeEvent.Message -> message = it.text
            }
        }
    }
    LaunchedEffect(message) { if (message != null) { delay(3500); message = null } }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val rail = maxWidth > maxHeight * 1.15f
        val roomy = (if (rail) maxHeight else maxWidth) >= 560.dp
        val window = constraints.maxWidth to constraints.maxHeight

        Preview(engine.renderer, Modifier.fillMaxSize())

        val bar: @Composable () -> Unit = {
            AnimatedVisibility(controls, enter = fadeIn(), exit = fadeOut()) {
                Controls(
                    rail = rail, roomy = roomy, enabled = live != null, recording = recording != null, fill = viewer.fill,
                    mirror = viewer.look.mirror, last = last,
                    onTurn = { view.tick(); viewer.turn(scope, it) },
                    onFill = { view.tick(); viewer.toggleFill(scope); onViewChanged() },
                    onMirror = { view.tick(); viewer.toggleMirror(); onViewChanged() },
                    onPhoto = engine::takePhoto,
                    onRecord = { view.click(); engine.toggleRecording() },
                    onLast = { last?.let(onOpen) },
                )
            }
        }
        val stage: @Composable (Modifier) -> Unit = { modifier ->
            Box(modifier) {
                Box(
                    Modifier.fillMaxSize()
                        .viewport { rect -> placed(viewer, scope, rect, window) }
                        .drawBehind { if (flash.value > 0f) drawRect(Color.White.copy(alpha = flash.value)) }
                        .then(
                            if (live == null) Modifier else Modifier
                                .pointerInput(viewer) {
                                    detectTapGestures(
                                        onDoubleTap = { p -> viewer.doubleTap(scope, p + androidx.compose.ui.geometry.Offset(viewer.look.viewport.left, viewer.look.viewport.top)) },
                                        onTap = { controls = !controls },
                                    )
                                }
                                .pointerInput(viewer) { with(viewer) { gestures(scope) { view.tick() } } },
                        ),
                )
                if (live != null) {
                    AnimatedVisibility(controls, Modifier.align(Alignment.TopStart).padding(12.dp), enter = fadeIn(), exit = fadeOut()) {
                        ModeLabel(engine, live.mode, enabled = recording == null) { picking = true }
                    }
                }
                recording?.let { Timer(it, Modifier.align(Alignment.TopEnd).padding(12.dp)) }
                Column(Modifier.align(Alignment.BottomCenter).padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AnimatedVisibility(message != null, enter = fadeIn(), exit = fadeOut()) { Pill { Text(message.orEmpty(), color = Color.White, style = MaterialTheme.typography.labelLarge) } }
                    val degrees = viewer.shownAngle.roundToInt() % 360
                    AnimatedVisibility(live != null && controls && degrees != 0, enter = fadeIn(), exit = fadeOut()) {
                        Pill(Modifier.clickable(onClickLabel = "Back to 0°") { view.tick(); viewer.straighten(scope) }) {
                            Text("$degrees°", color = Color.White, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
                if (live == null) Notice(state, onAllowCamera, onRetry = { engine.connect(retry = true) }, Modifier.align(Alignment.Center))
            }
        }

        // With the controls hidden the picture gets the whole screen, apart from the camera hole.
        val insets = if (controls) WindowInsets.safeDrawing else WindowInsets.displayCutout
        if (rail) {
            Row(Modifier.fillMaxSize().windowInsetsPadding(insets)) { stage(Modifier.weight(1f).fillMaxHeight()); bar() }
        } else {
            Column(Modifier.fillMaxSize().windowInsetsPadding(insets)) { stage(Modifier.weight(1f).fillMaxWidth()); bar() }
        }
    }

    if (picking && live != null) ModeSheet(live, onDismiss = { picking = false }) { picking = false; engine.select(it) }
}

private var lastWindow = 0 to 0

/** Glides when the controls come or go; jumps when the window itself changed (folding, turning the device). */
private fun placed(viewer: ViewerState, scope: kotlinx.coroutines.CoroutineScope, r: Rect, window: Pair<Int, Int>) {
    val same = window == lastWindow
    lastWindow = window
    viewer.setViewport(scope, com.trydent.scope.view.Box(r.left, r.top, r.right, r.bottom), glide = same)
}

private fun Modifier.viewport(report: (Rect) -> Unit): Modifier = composedOnce(report)

private fun Modifier.composedOnce(report: (Rect) -> Unit): Modifier {
    var seen: Rect? = null
    return onGloballyPositioned { val b = it.boundsInRoot(); if (b != seen) { seen = b; report(b) } }
}

@Composable
private fun Preview(renderer: Renderer, modifier: Modifier) {
    AndroidView(
        factory = { context ->
            SurfaceView(context).apply {
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) = Unit
                    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, height: Int) = renderer.setScreen(h.surface, w, height)
                    override fun surfaceDestroyed(h: SurfaceHolder) = renderer.setScreen(null, 0, 0)
                })
            }
        },
        modifier = modifier,
    )
}

@Composable
private fun Controls(
    rail: Boolean, roomy: Boolean, enabled: Boolean, recording: Boolean, fill: Boolean, mirror: Boolean, last: Capture?,
    onTurn: (Float) -> Unit, onFill: () -> Unit, onMirror: () -> Unit, onPhoto: () -> Unit, onRecord: () -> Unit, onLast: () -> Unit,
) {
    val left: @Composable () -> Unit = { Tool(Icons.AutoMirrored.Rounded.RotateLeft, "Turn left", enabled, big = true) { onTurn(-90f) } }
    val right: @Composable () -> Unit = { Tool(Icons.AutoMirrored.Rounded.RotateRight, "Turn right", enabled, big = true) { onTurn(90f) } }
    val size: @Composable () -> Unit = {
        Tool(if (fill) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen, if (fill) "Show the whole picture" else "Fill the screen", enabled, on = fill, onClick = onFill)
    }
    val flip: @Composable () -> Unit = { Tool(Icons.Rounded.Flip, "Mirror", enabled, on = mirror, onClick = onMirror) }
    val shutter: @Composable () -> Unit = { Shutter(enabled, onPhoto) }
    val record: @Composable () -> Unit = { RecordButton(enabled, recording, onRecord) }
    val thumb: @Composable () -> Unit = { Thumbnail(last, onLast) }

    // The same order everywhere; where there is room, it all goes in one line and leaves more for the picture.
    when {
        rail && roomy -> Line(true, Modifier.padding(horizontal = 12.dp)) { record(); flip(); right(); shutter(); left(); size(); thumb() }
        rail -> Row(Modifier.padding(horizontal = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Line(true) { right(); flip(); size(); left() }
            Line(true) { record(); shutter(); thumb() }
        }
        roomy -> Line(false, Modifier.padding(vertical = 12.dp)) { thumb(); size(); left(); shutter(); right(); flip(); record() }
        else -> Column(Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Line(false) { left(); size(); flip(); right() }
            Line(false) { thumb(); shutter(); record() }
        }
    }
}

@Composable
private fun Line(vertical: Boolean, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    if (vertical) Column(modifier.fillMaxHeight().padding(vertical = 12.dp), Arrangement.SpaceEvenly, Alignment.CenterHorizontally) { content() }
    else Box(modifier.fillMaxWidth(), Alignment.Center) {
        Row(Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(horizontal = 16.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) { content() }
    }
}

@Composable
private fun Tool(icon: ImageVector, label: String, enabled: Boolean, big: Boolean = false, on: Boolean = false, onClick: () -> Unit) {
    val background = if (on) MaterialTheme.colorScheme.primary else Panel
    val color = if (on) MaterialTheme.colorScheme.onPrimary else Color.White
    Box(
        Modifier.size(if (big) 60.dp else 52.dp).graphicsLayer { alpha = if (enabled) 1f else 0.35f }
            .clip(CircleShape).background(background).clickable(enabled, role = Role.Button, onClick = onClick),
        Alignment.Center,
    ) { Icon(icon, label, tint = color, modifier = Modifier.size(if (big) 30.dp else 24.dp)) }
}

@Composable
private fun Pressable(size: Dp, label: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit, content: @Composable () -> Unit) {
    val touch = remember { MutableInteractionSource() }
    val pressed by touch.collectIsPressedAsState()
    Box(
        modifier.size(size).graphicsLayer { alpha = if (enabled) 1f else 0.35f; val s = if (pressed) 0.92f else 1f; scaleX = s; scaleY = s }
            .clip(CircleShape).clickable(touch, null, enabled, role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        Alignment.Center,
    ) { content() }
}

@Composable
private fun Shutter(enabled: Boolean, onClick: () -> Unit) = Pressable(76.dp, "Take photo", enabled, Modifier.border(4.dp, Color.White, CircleShape), onClick) {
    Box(Modifier.size(60.dp).background(Color.White, CircleShape))
}

@Composable
private fun RecordButton(enabled: Boolean, recording: Boolean, onClick: () -> Unit) =
    Pressable(56.dp, if (recording) "Stop recording" else "Record video", enabled, Modifier.border(3.dp, Color.White, CircleShape), onClick) {
        if (recording) Box(Modifier.size(22.dp).background(Record, RoundedCornerShape(5.dp)))
        else Box(Modifier.size(40.dp).background(Record, CircleShape))
    }

@Composable
private fun Thumbnail(last: Capture?, onClick: () -> Unit) {
    Box(
        Modifier.size(56.dp).clip(RoundedCornerShape(14.dp)).background(Panel)
            .clickable(last != null, onClickLabel = "Open", role = Role.Button, onClick = onClick),
        Alignment.Center,
    ) {
        val image = last?.thumbnail
        if (image != null) {
            androidx.compose.foundation.Image(remember(image) { image.asImageBitmap() }, "Last capture", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (last.video) Icon(Icons.Rounded.PlayArrow, null, tint = Color.White, modifier = Modifier.size(24.dp).background(Color.Black.copy(alpha = 0.5f), CircleShape))
        } else {
            Icon(Icons.Rounded.PhotoLibrary, "No captures yet", tint = Color.White.copy(alpha = if (last == null) 0.3f else 0.9f))
        }
    }
}

@Composable
private fun Pill(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(Modifier.clip(CircleShape).background(Color.Black.copy(alpha = 0.6f)).then(modifier).padding(horizontal = 14.dp, vertical = 8.dp), Alignment.Center) { content() }
}

@Composable
private fun ModeLabel(engine: ScopeEngine, mode: VideoMode, enabled: Boolean, onClick: () -> Unit) {
    val fps by engine.fps.collectAsState()
    Pill(Modifier.clickable(enabled, onClickLabel = "Change resolution", onClick = onClick)) {
        Text("${mode.width} × ${mode.height}" + if (fps > 0) "  ·  $fps fps" else "", color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun Timer(since: Long, modifier: Modifier) {
    var now by remember { mutableLongStateOf(since) }
    LaunchedEffect(since) { while (true) { now = android.os.SystemClock.elapsedRealtime(); delay(250) } }
    val s = (now - since).coerceAtLeast(0) / 1000
    Box(modifier) {
        Pill {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.size(10.dp).background(Record, CircleShape))
                Text(if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60), color = Color.White, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
private fun Notice(state: ScopeState, onAllowCamera: () -> Unit, onRetry: () -> Unit, modifier: Modifier) {
    Column(modifier.widthIn(max = 380.dp).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        @Composable fun say(title: String, text: String) {
            Text(title, color = Color.White, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
            Text(text, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        }
        when (state) {
            ScopeState.Connecting, is ScopeState.Live -> {
                CircularProgressIndicator(color = Color.White)
                Text("Starting the scope", color = Color.White, style = MaterialTheme.typography.titleMedium)
            }
            else -> {
                Icon(Icons.Rounded.Cable, null, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(48.dp))
                when (state) {
                    ScopeState.NeedsCameraPermission -> {
                        say("Camera access needed", "Android treats USB scopes as cameras. Scope only uses the one you plug in.")
                        Button(onAllowCamera) { Text("Allow camera") }
                    }
                    ScopeState.NeedsUsbPermission -> {
                        say("Scope found", "Android asks once before an app may use it.")
                        Button(onRetry) { Text("Connect") }
                    }
                    is ScopeState.Failed -> {
                        say("No picture", state.message)
                        Button(onRetry) { Text("Try again") }
                    }
                    else -> say("Plug in your scope", "The picture appears by itself.")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModeSheet(live: ScopeState.Live, onDismiss: () -> Unit, onPick: (VideoMode) -> Unit) {
    ModalBottomSheet(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            Text(live.name, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(horizontal = 24.dp))
            Text("What this scope offers, best first", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 24.dp))
            Spacer(Modifier.height(8.dp))
            for (m in live.modes) {
                Row(
                    Modifier.fillMaxWidth().selectable(m == live.mode, role = Role.RadioButton) { onPick(m) }.padding(horizontal = 24.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    RadioButton(m == live.mode, null)
                    Column {
                        Text("${m.width} × ${m.height}", style = MaterialTheme.typography.bodyLarge)
                        Text((if (m.fps > 0) "${m.fps.roundToInt()} fps, " else "") + if (m.format == PixelFormat.YUY2) "uncompressed" else "compressed (MJPEG)", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun View.tick() { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
private fun View.click() { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
