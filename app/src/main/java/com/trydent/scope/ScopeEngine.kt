package com.trydent.scope

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.trydent.scope.capture.Capture
import com.trydent.scope.capture.Gallery
import com.trydent.scope.capture.VideoRecorder
import com.trydent.scope.usb.Jpeg
import com.trydent.scope.usb.PixelFormat
import com.trydent.scope.usb.SuperCamera
import com.trydent.scope.usb.UvcCamera
import com.trydent.scope.usb.VideoMode
import com.trydent.scope.view.Renderer
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

sealed interface ScopeState {
    data object Unplugged : ScopeState
    data object NeedsCameraPermission : ScopeState
    data object NeedsUsbPermission : ScopeState
    data object Connecting : ScopeState
    data class Live(val name: String, val mode: VideoMode, val modes: List<VideoMode>) : ScopeState
    data class Failed(val message: String) : ScopeState
}

sealed interface ScopeEvent {
    data object PhotoTaken : ScopeEvent
    data class Message(val text: String) : ScopeEvent
}

/** Finds the scope, keeps its picture running and takes photos and videos. Everything public is for the main thread. */
class ScopeEngine(private val context: Context) {
    val renderer = Renderer()
    val gallery = Gallery(context)

    private val usb = context.getSystemService(UsbManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val files = Executors.newSingleThreadExecutor()
    private val prefs = context.getSharedPreferences("scope", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow<ScopeState>(ScopeState.Unplugged)
    val state = _state.asStateFlow()
    private val _events = MutableSharedFlow<ScopeEvent>(extraBufferCapacity = 16)
    val events = _events.asSharedFlow()
    private val _last = MutableStateFlow<Capture?>(null)
    val lastCapture = _last.asStateFlow()
    /** elapsedRealtime at the start of the recording, or null. */
    private val _recording = MutableStateFlow<Long?>(null)
    val recording = _recording.asStateFlow()
    /** Frames that arrived in the last second. */
    private val _fps = MutableStateFlow(0)
    val fps = _fps.asStateFlow()

    private var visible = false
    private var resumed = false
    private var session: Session? = null
    private var asked: String? = null
    private var recorder: VideoRecorder? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    @Suppress("DEPRECATION") val d = i.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (d != null && d.deviceName == asked) asked = null
                    if (d != null && d.deviceName == session?.deviceName) endSession(ScopeState.Unplugged)
                    connect()
                }
                // Plugged in while the app is open. The system may be asking which app to use right now.
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> main.postDelayed({ connect() }, 600)
                PERMISSION -> connect()
            }
        }
    }

    init {
        ContextCompat.registerReceiver(context, receiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(PERMISSION)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun onStart() {
        visible = true
        connect()
        files.execute { val c = gallery.latest(); main.post { _last.value = c } }
    }

    /** Not resumed means another window is in front, such as the system asking which app should open the scope. */
    fun onResume() { resumed = true; connect() }
    fun onPause() { resumed = false }

    /** The scope is only kept running while it can be seen; a running recording is saved. */
    fun onStop() {
        visible = false
        endSession(if (session != null) ScopeState.Connecting else _state.value)
    }

    fun release() {
        endSession(ScopeState.Unplugged)
        context.unregisterReceiver(receiver)
        files.shutdown()
        renderer.release()
    }

    /** Safe to call at any time; does whatever the next step is. */
    fun connect(retry: Boolean = false) {
        if (!visible) return
        if (retry) { asked = null; if (_state.value is ScopeState.Failed) endSession(ScopeState.Connecting) }
        if (session != null) return
        DebugHooks.source()?.let { made -> begin("demo") { made }; return }
        val device = usb.deviceList.values.firstOrNull { UvcCamera.isCamera(it) || SuperCamera.isCamera(it) }
        when {
            device == null -> _state.value = ScopeState.Unplugged
            // Android guards standard USB cameras with the ordinary camera permission.
            UvcCamera.isCamera(device) && context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED -> _state.value = ScopeState.NeedsCameraPermission
            !usb.hasPermission(device) -> {
                _state.value = ScopeState.NeedsUsbPermission
                if (resumed && asked != device.deviceName) { asked = device.deviceName; requestUsb(device) }
            }
            else -> begin(device.deviceName) { if (UvcCamera.isCamera(device)) UvcCamera.open(usb, device) else SuperCamera.open(usb, device) }
        }
    }

    private fun requestUsb(device: UsbDevice) {
        val intent = Intent(PERMISSION).setPackage(context.packageName)
        usb.requestPermission(device, PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }

    private fun begin(name: String, open: () -> FrameSource) {
        _state.value = ScopeState.Connecting
        session = Session(name, previous, open).also { previous = it; it.start() }
    }

    private var previous: Session? = null

    private fun endSession(then: ScopeState) {
        stopRecording()
        session?.stopping = true
        session = null
        _fps.value = 0
        if (then != ScopeState.Connecting) renderer.clear()
        _state.value = then
    }

    fun select(mode: VideoMode) {
        val live = _state.value as? ScopeState.Live ?: return
        if (mode == live.mode || _recording.value != null) return
        prefs.edit().putString("mode " + live.name, mode.key).apply()
        endSession(ScopeState.Connecting)
        connect()
    }

    // ---- Photos and videos

    fun takePhoto() {
        if (_state.value !is ScopeState.Live) return
        _events.tryEmit(ScopeEvent.PhotoTaken)
        renderer.photo { photo ->
            if (photo == null) say("No picture to save yet") else files.execute {
                runCatching { gallery.savePhoto(photo) }
                    .onSuccess { c -> main.post { _last.value = c } }
                    .onFailure { Log.e(TAG, "photo", it); say("The photo could not be saved") }
            }
        }
    }

    fun toggleRecording() = if (_recording.value != null) stopRecording() else startRecording()

    private fun startRecording() {
        val live = _state.value as? ScopeState.Live ?: return
        if (recorder != null) return
        val r = VideoRecorder(context, gallery, renderer)
        recorder = r
        r.onBroken = { main.post { if (recorder === r) { stopRecording(); say("Recording stopped: " + if (freeSpaceLow()) "storage is full" else "the encoder failed") } } }
        _recording.value = SystemClock.elapsedRealtime()
        val look = renderer.currentLook()
        files.execute {
            runCatching { r.start(live.mode.width, live.mode.height, live.mode.fps, look) }.onFailure {
                Log.e(TAG, "video", it)
                main.post { if (recorder === r) { recorder = null; _recording.value = null } }
                say("The recording could not be started")
            }
        }
    }

    private fun freeSpaceLow() = context.getExternalFilesDir(null)?.usableSpace?.let { it < 50L shl 20 } ?: false

    private fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        _recording.value = null
        files.execute {
            runCatching { r.stop() }
                .onSuccess { c -> if (c != null) main.post { _last.value = c } }
                .onFailure { Log.e(TAG, "video", it); say("The video could not be saved") }
        }
    }

    private fun say(text: String) { _events.tryEmit(ScopeEvent.Message(text)) }

    // ---- The picture

    private enum class End { STOPPED, GONE, NO_VIDEO }

    /** One connection to the scope, on its own thread. Waits for the one before to let go of the camera. */
    private inner class Session(val deviceName: String, private var before: Session?, private val open: () -> FrameSource) : Thread("scope-session") {
        @Volatile var stopping = false
        private var jpeg = ByteArray(0)
        private var padded = ByteArray(0)
        private var bitmap: Bitmap? = null

        private fun tell(s: ScopeState) { main.post { if (session === this) _state.value = s } }

        override fun run() {
            before?.join(3000)
            before = null
            var source: FrameSource? = null
            try {
                source = openPatiently() ?: return
                val saved = prefs.getString("mode " + source.name, null)
                val order = source.modes.sortedByDescending { it.key == saved } // stable: the rest stays best first
                if (order.isEmpty()) throw java.io.IOException("This camera has no video format the app can show")
                var modes = order.take(MODES_TO_TRY)
                while (!stopping) {
                    var end = End.NO_VIDEO
                    for (m in modes) {
                        // A mode that has worked gets restarted, one that never did makes way for the next.
                        var tries = 0
                        while (!stopping && tries < 2) {
                            val (e, worked) = play(source, m)
                            end = e
                            if (e != End.NO_VIDEO) return
                            tries = if (worked) 0 else tries + 1
                            if (worked) modes = listOf(m) + (modes - m)
                        }
                    }
                    if (end == End.NO_VIDEO && !stopping) throw java.io.IOException("The scope is connected but sends no picture. Unplug it and plug it back in.")
                }
            } catch (e: SourceGone) {
                Log.i(TAG, "gone: ${e.message}")
            } catch (e: Exception) {
                Log.e(TAG, "session", e)
                if (!stopping) main.post { if (session === this) { stopRecording(); _state.value = ScopeState.Failed(e.message ?: "The scope could not be started"); renderer.clear() } }
            } finally {
                runCatching { source?.close() }
                bitmap?.recycle()
            }
        }

        /** Right after plugging in, the camera is often not ready yet or still held by another app. */
        private fun openPatiently(): FrameSource? {
            var last: Exception? = null
            repeat(5) { n ->
                if (stopping) return null
                try { return open() } catch (e: java.io.IOException) { last = e; Log.w(TAG, "open, try ${n + 1}: ${e.message}") }
                sleep(250L * (n + 1))
            }
            throw last!!
        }

        /** Runs one mode until something ends it. The second value: did it deliver video? */
        private fun play(source: FrameSource, mode: VideoMode): Pair<End, Boolean> {
            try {
                source.start(mode)
            } catch (e: java.io.IOException) {
                Log.w(TAG, "${mode.key}: ${e.message}")
                sleep(200)
                return End.NO_VIDEO to false
            }
            (source as? UvcCamera)?.holdFrameRate(true)
            val started = SystemClock.elapsedRealtime()
            var lastFrame = started
            var live = false
            var presses = 0L
            var transfers = 0L
            var lastTransfer = started
            var second = started
            var counted = 0L
            var judged = false
            try {
                while (!stopping) {
                    val frame = source.next(200)
                    val now = SystemClock.elapsedRealtime()
                    val s = source.stats
                    if (frame != null && show(frame)) {
                        lastFrame = now
                        if (!live) { live = true; tell(ScopeState.Live(source.name, mode, source.modes)) }
                    }
                    if (s.presses > presses) { presses = s.presses; if (live) main.post { if (session === this) takePhoto() } }
                    if (now - second >= 1000) {
                        val n = ((s.good - counted) * 1000 / (now - second)).toInt()
                        counted = s.good; second = now
                        main.post { if (session === this) _fps.value = n }
                        Log.d(TAG, "$n fps, ${s.broken} broken, ${s.skipped} skipped, ${s.packetErrors} packet errors")
                    }
                    if (!judged && now - started > 3000) {
                        judged = true
                        if (s.broken > 5 && s.broken * 4 > s.good) { Log.w(TAG, "${mode.key} loses too many frames"); return End.NO_VIDEO to false }
                    }
                    if (s.transfers != transfers) { transfers = s.transfers; lastTransfer = now }
                    // Requests come back every few milliseconds, picture or not. If they don't, USB is stuck.
                    if (source is UvcCamera && now - lastTransfer > 500) {
                        Log.w(TAG, "USB is stuck after $transfers transfers, starting over")
                        source.markStalled()
                        return End.NO_VIDEO to (now - started > 5000)
                    }
                    if (now - lastFrame > if (live) 2000 else 3500) { Log.w(TAG, "${mode.key} went quiet"); tell(ScopeState.Connecting); return End.NO_VIDEO to live }
                }
                return End.STOPPED to live
            } finally {
                source.stop()
            }
        }

        private fun show(f: Frame): Boolean {
            if (f.format == PixelFormat.YUY2) { renderer.submit(f, null); return true }
            if (jpeg.size < f.size) { jpeg = ByteArray(f.size * 3 / 2); padded = ByteArray(f.size * 3 / 2 + 1024) }
            f.data.get(jpeg, 0, f.size)
            val n = Jpeg.complete(jpeg, f.size, padded)
            val options = BitmapFactory.Options().apply { inMutable = true; inBitmap = bitmap }
            val b = try { BitmapFactory.decodeByteArray(padded, 0, n, options) } catch (_: IllegalArgumentException) { bitmap = null; null } ?: return false
            bitmap = b
            renderer.submit(f, b)
            return true
        }
    }

    private companion object {
        const val TAG = "Scope"
        const val PERMISSION = "com.trydent.scope.USB_PERMISSION"
        const val MODES_TO_TRY = 4
    }
}
