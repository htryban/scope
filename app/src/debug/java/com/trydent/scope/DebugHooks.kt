package com.trydent.scope

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.trydent.scope.usb.PixelFormat
import com.trydent.scope.usb.VideoMode
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/** am start -n com.trydent.scope/.MainActivity --ez demo true: works without a scope. */
internal object DebugHooks {
    var demo = false
        private set
    fun configure(intent: Intent) { demo = intent.getBooleanExtra("demo", false) }
    fun source(): FrameSource? = if (demo) DemoSource() else null
}

private class DemoSource : FrameSource {
    override val name = "Demo camera"
    override val modes = listOf(PixelFormat.YUY2, PixelFormat.MJPEG).flatMapIndexed { f, format ->
        listOf(640 to 480, 320 to 240, 1920 to 1080).filter { format == PixelFormat.MJPEG || it.first < 1000 }
            .mapIndexed { i, (w, h) -> VideoMode(format, f + 1, i + 1, w, h, 333333) }
    }
    override val stats = StreamStats()
    private var mode: VideoMode? = null
    private var bitmap: Bitmap? = null
    private var due = 0L

    override fun start(mode: VideoMode) { this.mode = mode; bitmap = Bitmap.createBitmap(mode.width, mode.height, Bitmap.Config.ARGB_8888); due = System.nanoTime() }
    override fun stop() { mode = null }
    override fun close() = stop()

    override fun next(timeoutMs: Int): Frame? {
        val m = mode ?: return null
        due += m.interval * 100L
        val wait = due - System.nanoTime()
        if (wait > 0) Thread.sleep(wait / 1_000_000) else due = System.nanoTime()
        stats.good++
        val b = bitmap!!
        paint(b)
        val data = if (m.format == PixelFormat.MJPEG) ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray() else yuy2(b)
        return Frame(m.format, m.width, m.height, ByteBuffer.allocateDirect(data.size).put(data).apply { flip() }, data.size, System.nanoTime())
    }

    private val brush = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun paint(b: Bitmap) {
        val c = Canvas(b)
        val w = b.width.toFloat(); val h = b.height.toFloat()
        c.drawColor(Color.rgb(40, 60, 80))
        listOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.CYAN, Color.MAGENTA, Color.WHITE, Color.GRAY).forEachIndexed { i, k ->
            brush.color = k; c.drawRect(i * w / 8, h * 0.8f, (i + 1) * w / 8, h, brush)
        }
        brush.color = Color.WHITE; brush.style = Paint.Style.STROKE; brush.strokeWidth = 4f
        c.drawRect(2f, 2f, w - 2, h - 2, brush)
        c.drawCircle(w / 2, h / 2, h / 5, brush)
        brush.style = Paint.Style.FILL; brush.textSize = h / 10
        c.drawText("TOP LEFT", 14f, h / 8, brush)
        c.drawText("frame ${stats.good}", w / 2, h * 0.75f, brush)
        val t = stats.good * 0.05
        c.drawCircle(w / 2 + (h / 5 * Math.cos(t)).toFloat(), h / 2 + (h / 5 * Math.sin(t)).toFloat(), h / 30, brush)
    }

    private fun yuy2(b: Bitmap): ByteArray {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val out = ByteArray(px.size * 2)
        for (i in px.indices step 2) for (k in 0..1) {
            val r = Color.red(px[i + k]); val g = Color.green(px[i + k]); val bl = Color.blue(px[i + k])
            out[2 * (i + k)] = (16 + (66 * r + 129 * g + 25 * bl) / 256).toByte()
            if (k == 0) {
                out[2 * i + 1] = (128 + (-38 * r - 74 * g + 112 * bl) / 256).toByte()
                out[2 * i + 3] = (128 + (112 * r - 94 * g - 18 * bl) / 256).toByte()
            }
        }
        return out
    }
}
