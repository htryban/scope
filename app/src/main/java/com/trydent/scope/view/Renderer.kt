package com.trydent.scope.view

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import com.trydent.scope.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Draws the newest camera picture, turned and sized, to the screen, to photos and to the video encoder.
 * All three use the same placement, so what is saved is what was on the screen. Owns its own thread.
 */
class Renderer {
    private val thread = HandlerThread("scope-gl", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private lateinit var config: EGLConfig
    private var idle: EGLSurface = EGL14.EGL_NO_SURFACE
    private var screen: EGLSurface = EGL14.EGL_NO_SURFACE
    private var screenW = 0
    private var screenH = 0
    private var encoder: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderW = 0
    private var encoderH = 0

    private var drawProgram = 0
    private var yuvProgram = 0
    private var rawTexture = 0
    private var picture = 0
    private var pictureBuffer = 0
    private var srcW = 0
    private var srcH = 0
    private var rawSize = 0L
    private var hasPicture = false

    @Volatile private var look = Look(Box(0f, 0f, 0f, 0f))
    private var scheduled = false

    init {
        handler.post {
            runCatching { setUp() }.onFailure { Log.e(TAG, "no OpenGL", it) }
        }
    }

    private fun <T> blocking(block: () -> T): T? {
        if (Thread.currentThread() === thread) return block()
        val done = CountDownLatch(1)
        var result: Result<T>? = null
        handler.post { result = runCatching(block); done.countDown() }
        if (!done.await(3, TimeUnit.SECONDS)) { Log.e(TAG, "GL thread is stuck"); return null }
        return result!!.onFailure { Log.e(TAG, "GL", it) }.getOrNull()
    }

    // ---- Called from other threads

    /** The surface must not be used any more once this returns with null, hence the wait. */
    fun setScreen(surface: Surface?, w: Int, h: Int) {
        blocking {
            if (screen != EGL14.EGL_NO_SURFACE && (surface == null || w != screenW || h != screenH)) {
                current(idle)
                EGL14.eglDestroySurface(display, screen)
                screen = EGL14.EGL_NO_SURFACE
            }
            screenW = w; screenH = h
            if (surface != null) {
                if (screen == EGL14.EGL_NO_SURFACE) screen = window(surface)
                drawScreen()
            }
        }
    }

    fun setLook(l: Look) {
        look = l
        handler.post { schedule() }
    }

    /** Uploads the frame and shows it. Waits, so the caller can reuse the frame's memory afterwards. */
    fun submit(frame: Frame, decoded: Bitmap?) {
        blocking {
            current(idle)
            if (decoded != null) upload(decoded) else uploadRaw(frame)
            hasPicture = true
            drawEncoder(frame.timeNs)
            drawScreen()
        }
    }

    /** Back to black. */
    fun clear() {
        handler.post { hasPicture = false; drawScreen() }
    }

    /** What is on the screen right now at the camera's resolution. [done] runs on the GL thread. */
    fun photo(done: (Bitmap?) -> Unit) {
        handler.post { done(runCatching { takePhoto() }.onFailure { Log.e(TAG, "photo", it) }.getOrNull()) }
    }

    fun currentLook(): Look = look

    fun setEncoder(surface: Surface?, w: Int, h: Int): Boolean = blocking {
        if (encoder != EGL14.EGL_NO_SURFACE) {
            current(idle)
            EGL14.eglDestroySurface(display, encoder)
            encoder = EGL14.EGL_NO_SURFACE
        }
        encoderW = w; encoderH = h
        if (surface != null) encoder = window(surface)
        true
    } ?: false

    fun release() {
        handler.post {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                for (s in listOf(screen, encoder, idle)) if (s != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, s)
                EGL14.eglDestroyContext(display, context)
            }
            thread.quitSafely()
        }
    }

    // ---- GL thread

    private fun setUp() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(display, v, 0, v, 1)) { "eglInitialize" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        val wanted = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
        )
        check(EGL14.eglChooseConfig(display, wanted, 0, configs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        config = configs[0]!!
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        idle = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        current(idle)
        drawProgram = program(DRAW_VERTEX, DRAW_FRAGMENT)
        yuvProgram = program(YUV_VERTEX, YUV_FRAGMENT)
        val t = IntArray(2)
        GLES30.glGenTextures(2, t, 0)
        rawTexture = t[0]; picture = t[1]
        for ((id, filter) in listOf(rawTexture to GLES30.GL_NEAREST, picture to GLES30.GL_LINEAR)) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }
        GLES30.glGenFramebuffers(1, t, 0)
        pictureBuffer = t[0]
    }

    private fun current(s: EGLSurface) = EGL14.eglMakeCurrent(display, s, s, context)

    private fun window(surface: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            .also { check(it != null && it != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface ${EGL14.eglGetError()}" } }
            // Never wait for the display: it may refresh slowly while little moves, and frames would be lost.
            .also { current(it); EGL14.eglSwapInterval(display, 0); current(idle) }

    private fun program(vertex: String, fragment: String): Int {
        val p = GLES30.glCreateProgram()
        for ((type, source) in listOf(GLES30.GL_VERTEX_SHADER to vertex, GLES30.GL_FRAGMENT_SHADER to fragment)) {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, source)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES30.glGetShaderInfoLog(s) }
            GLES30.glAttachShader(p, s)
        }
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES30.glGetProgramInfoLog(p) }
        return p
    }

    private fun resizePicture(w: Int, h: Int) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, picture)
        if (w == srcW && h == srcH) return
        srcW = w; srcH = h
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, h, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, pictureBuffer)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, picture, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun upload(b: Bitmap) {
        resizePicture(b.width, b.height)
        GLUtils.texSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, b)
    }

    private fun uploadRaw(f: Frame) {
        resizePicture(f.width, f.height)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexture)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        val size = f.width.toLong() shl 32 or f.height.toLong()
        if (size != rawSize) {
            rawSize = size
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, f.width / 2, f.height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, f.data)
        } else {
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, f.width / 2, f.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, f.data)
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, pictureBuffer)
        GLES30.glViewport(0, 0, f.width, f.height)
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glUseProgram(yuvProgram)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    /** Draws the picture on the current target. [flip]: the first row in memory is the top one, as for photos. */
    private fun draw(m: Affine, w: Int, h: Int, flip: Boolean) {
        val scale = kotlin.math.hypot(m.a, m.b)
        val sy = if (flip) 2f / h else -2f / h
        val oy = if (flip) -1f else 1f
        GLES30.glUseProgram(drawProgram)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, picture)
        fun at(name: String) = GLES30.glGetUniformLocation(drawProgram, name)
        GLES30.glUniform4f(at("linear"), m.a * 2 / w, m.b * sy, m.c * 2 / w, m.d * sy)
        GLES30.glUniform2f(at("offset"), m.tx * 2 / w - 1, m.ty * sy + oy)
        GLES30.glUniform2f(at("size"), srcW.toFloat(), srcH.toFloat())
        GLES30.glUniform1f(at("scale"), scale)
        // Smooth edges only where they cut across pixels; straight ones stay exact.
        GLES30.glUniform1f(at("soften"), if (m.b == 0f && m.c == 0f || m.a == 0f && m.d == 0f) 0f else 1f)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun schedule() {
        if (scheduled || screen == EGL14.EGL_NO_SURFACE) return
        scheduled = true
        Choreographer.getInstance().postFrameCallback { if (scheduled) runCatching { drawScreen() }.onFailure { Log.e(TAG, "draw", it) } }
    }

    private fun black() {
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
    }

    private fun drawScreen() {
        scheduled = false
        if (screen == EGL14.EGL_NO_SURFACE || !current(screen)) return
        val l = look
        GLES30.glViewport(0, 0, screenW, screenH)
        black()
        if (hasPicture && !l.viewport.isEmpty) {
            GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
            val v = l.viewport
            GLES30.glScissor(v.left.toInt(), (screenH - v.bottom).toInt(), Math.round(v.width), Math.round(v.height))
            draw(Geometry.place(srcW, srcH, l), screenW, screenH, false)
        }
        EGL14.eglSwapBuffers(display, screen)
        current(idle)
    }

    private fun drawEncoder(timeNs: Long) {
        if (encoder == EGL14.EGL_NO_SURFACE || look.viewport.isEmpty || !current(encoder)) return
        GLES30.glViewport(0, 0, encoderW, encoderH)
        black()
        draw(Geometry.onCanvas(srcW, srcH, look, encoderW, encoderH), encoderW, encoderH, false)
        EGLExt.eglPresentationTimeANDROID(display, encoder, timeNs)
        EGL14.eglSwapBuffers(display, encoder)
        current(idle)
    }

    private fun takePhoto(): Bitmap? {
        if (!hasPicture || look.viewport.isEmpty) return null
        current(idle)
        val shot = Geometry.shot(srcW, srcH, look)
        val ids = IntArray(2)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glGenFramebuffers(1, ids, 1)
        try {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, shot.width, shot.height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, ids[1])
            GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, ids[0], 0)
            check(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER) == GLES30.GL_FRAMEBUFFER_COMPLETE) { "photo buffer" }
            GLES30.glViewport(0, 0, shot.width, shot.height)
            black()
            draw(shot.place, shot.width, shot.height, true)
            val pixels = ByteBuffer.allocateDirect(shot.width * shot.height * 4).order(ByteOrder.nativeOrder())
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 4)
            GLES30.glReadPixels(0, 0, shot.width, shot.height, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
            return Bitmap.createBitmap(shot.width, shot.height, Bitmap.Config.ARGB_8888).apply { copyPixelsFromBuffer(pixels) }
        } finally {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            GLES30.glDeleteFramebuffers(1, ids, 1)
            GLES30.glDeleteTextures(1, ids, 0)
        }
    }

    private companion object {
        const val TAG = "ScopeGl"

        const val DRAW_VERTEX = """#version 300 es
            uniform vec4 linear;
            uniform vec2 offset, size;
            uniform float scale, soften;
            out highp vec2 at;
            void main() {
                vec2 corner = vec2(float(gl_VertexID & 1), float(gl_VertexID >> 1));
                at = corner * size + (corner * 2.0 - 1.0) * soften / scale;
                gl_Position = vec4(linear.xy * at.x + linear.zw * at.y + offset, 0.0, 1.0);
            }"""

        // Catmull-Rom: much sharper than plain bilinear when a small picture fills a big screen.
        const val DRAW_FRAGMENT = """#version 300 es
            precision highp float;
            uniform sampler2D picture;
            uniform vec2 size;
            uniform float scale, soften;
            in vec2 at;
            out vec4 color;
            vec3 sharp(vec2 p) {
                vec2 c = floor(p - 0.5) + 0.5, f = p - c;
                vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
                vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
                vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
                vec2 w3 = f * f * (-0.5 + 0.5 * f);
                vec2 w12 = w1 + w2;
                vec2 a = (c - 1.0) / size, m = (c + w2 / w12) / size, b = (c + 2.0) / size;
                vec3 s = texture(picture, vec2(m.x, a.y)).rgb * w12.x * w0.y
                       + texture(picture, vec2(a.x, m.y)).rgb * w0.x * w12.y
                       + texture(picture, m).rgb * w12.x * w12.y
                       + texture(picture, vec2(b.x, m.y)).rgb * w3.x * w12.y
                       + texture(picture, vec2(m.x, b.y)).rgb * w12.x * w3.y
                       + texture(picture, vec2(a.x, a.y)).rgb * w0.x * w0.y
                       + texture(picture, vec2(b.x, a.y)).rgb * w3.x * w0.y
                       + texture(picture, vec2(a.x, b.y)).rgb * w0.x * w3.y
                       + texture(picture, vec2(b.x, b.y)).rgb * w3.x * w3.y;
                return clamp(s, 0.0, 1.0);
            }
            void main() {
                vec3 c = scale < 1.0 ? texture(picture, at / size).rgb : sharp(at);
                vec2 edge = min(at, size - at) * scale + 0.5;
                float cover = soften > 0.0 ? clamp(edge.x, 0.0, 1.0) * clamp(edge.y, 0.0, 1.0) : 1.0;
                color = vec4(c * cover, 1.0);
            }"""

        const val YUV_VERTEX = """#version 300 es
            void main() {
                gl_Position = vec4(float(gl_VertexID & 1) * 2.0 - 1.0, float(gl_VertexID >> 1) * 2.0 - 1.0, 0.0, 1.0);
            }"""

        // YUY2: each texel holds two pixels that share their color. BT.601, video range, as the standard asks.
        const val YUV_FRAGMENT = """#version 300 es
            precision highp float;
            uniform sampler2D raw;
            out vec4 color;
            void main() {
                ivec2 p = ivec2(gl_FragCoord.xy);
                vec4 t = texelFetch(raw, ivec2(p.x >> 1, p.y), 0);
                float y = t.x;
                vec2 uv = t.yw;
                if ((p.x & 1) == 1) {
                    y = t.z;
                    vec4 n = texelFetch(raw, ivec2(min((p.x >> 1) + 1, textureSize(raw, 0).x - 1), p.y), 0);
                    uv = (uv + n.yw) * 0.5;
                }
                y = (y - 16.0 / 255.0) * 1.164384;
                uv -= 128.0 / 255.0;
                color = vec4(clamp(vec3(
                    y + 1.596027 * uv.y,
                    y - 0.391762 * uv.x - 0.812968 * uv.y,
                    y + 2.017232 * uv.x), 0.0, 1.0), 1.0);
            }"""
    }
}
