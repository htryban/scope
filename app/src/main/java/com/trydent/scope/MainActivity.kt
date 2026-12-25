package com.trydent.scope

import android.Manifest
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.lifecycleScope
import com.trydent.scope.capture.Capture
import com.trydent.scope.ui.ScopeScreen
import com.trydent.scope.ui.ViewerState
import kotlinx.coroutines.launch

class ScopeModel(app: Application) : AndroidViewModel(app) {
    val engine = ScopeEngine(app)
    val viewer = ViewerState()
    private val prefs = app.getSharedPreferences("scope", Application.MODE_PRIVATE)
    var askedForCamera = false

    init { viewer.restore(prefs.getBoolean("fill", false), prefs.getBoolean("mirror", false)) }

    fun saveView() = prefs.edit().putBoolean("fill", viewer.fill).putBoolean("mirror", viewer.look.mirror).apply()

    override fun onCleared() = engine.release()
}

class MainActivity : ComponentActivity() {
    private val model: ScopeModel by viewModels()
    private val engine get() = model.engine

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) engine.connect()
        else if (!shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) && model.askedForCamera) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dark = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(dark, dark)
        DebugHooks.configure(intent)
        setContent {
            MaterialTheme(if (Build.VERSION.SDK_INT >= 31) dynamicDarkColorScheme(this) else darkColorScheme()) {
                ScopeScreen(
                    engine, model.viewer,
                    onAllowCamera = { askCamera.launch(Manifest.permission.CAMERA); model.askedForCamera = true },
                    onOpen = ::open,
                    onBars = ::showBars,
                    onViewChanged = model::saveView,
                )
            }
        }
        lifecycleScope.launch {
            engine.state.collect {
                if (it == ScopeState.NeedsCameraPermission && !model.askedForCamera) { model.askedForCamera = true; askCamera.launch(Manifest.permission.CAMERA) }
            }
        }
    }

    override fun onStart() { super.onStart(); engine.onStart() }
    override fun onResume() { super.onResume(); engine.onResume() }
    override fun onPause() { engine.onPause(); super.onPause() }
    override fun onStop() { engine.onStop(); super.onStop() }

    // Plugged in while the app was already open.
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); engine.connect() }

    private fun showBars(show: Boolean) {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (show) show(WindowInsetsCompat.Type.systemBars()) else hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun open(c: Capture) {
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(c.uri, if (c.video) "video/mp4" else "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(view) }
    }

    /** The volume keys work as a shutter, as in other camera apps. */
    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (code !in SHUTTER_KEYS || engine.state.value !is ScopeState.Live) return super.onKeyDown(code, event)
        if (event.repeatCount == 0) engine.takePhoto()
        return true
    }

    override fun onKeyUp(code: Int, event: KeyEvent): Boolean =
        if (code in SHUTTER_KEYS && engine.state.value is ScopeState.Live) true else super.onKeyUp(code, event)

    private companion object {
        val SHUTTER_KEYS = setOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_CAMERA)
    }
}
