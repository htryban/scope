package com.trydent.scope.view

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.sign
import kotlin.math.sin

/** A rectangle in pixels, y pointing down. */
data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2
    val centerY get() = (top + bottom) / 2
    val isEmpty get() = !(width > 0 && height > 0)
}

/** x' = a·x + c·y + tx, y' = b·x + d·y + ty */
data class Affine(val a: Float, val b: Float, val c: Float, val d: Float, val tx: Float, val ty: Float) {
    fun x(x: Float, y: Float) = a * x + c * y + tx
    fun y(x: Float, y: Float) = b * x + d * y + ty
    /** The same placement on a canvas whose origin is at ([left], [top]) and that is [k] times as large. */
    fun onto(left: Float, top: Float, k: Float) = Affine(a * k, b * k, c * k, d * k, (tx - left) * k, (ty - top) * k)
}

/**
 * How the picture is laid out. The size always follows from the angle, so turning the picture can
 * never leave it too big or too small; [zoom] is on top of that.
 *
 * @param viewport the part of the screen the picture may use
 * @param angle clockwise, in degrees
 * @param centerX what is in the middle of the viewport, in picture pixels from the picture's own middle
 * @param fill 0 = the whole picture is visible, 1 = it covers the viewport
 */
data class Look(
    val viewport: Box,
    val angle: Float = 0f,
    val zoom: Float = 1f,
    val centerX: Float = 0f,
    val centerY: Float = 0f,
    val mirror: Boolean = false,
    val fill: Float = 0f,
)

object Geometry {
    private fun c(angle: Float) = cos(angle * PI / 180).toFloat().let { if (abs(it) < 1e-6f) 0f else it }
    private fun s(angle: Float) = sin(angle * PI / 180).toFloat().let { if (abs(it) < 1e-6f) 0f else it }

    /** Largest scale at which a turned [w] x [h] picture is entirely inside the view. */
    fun fitScale(w: Float, h: Float, viewW: Float, viewH: Float, angle: Float): Float {
        val c = abs(c(angle)); val s = abs(s(angle))
        return min(viewW / (w * c + h * s), viewH / (w * s + h * c))
    }

    /** Smallest scale at which a turned picture leaves no empty corner in the view. */
    fun fillScale(w: Float, h: Float, viewW: Float, viewH: Float, angle: Float): Float {
        val c = abs(c(angle)); val s = abs(s(angle))
        return max((viewW * c + viewH * s) / w, (viewW * s + viewH * c) / h)
    }

    /** Screen pixels per picture pixel before zooming. */
    fun baseScale(w: Int, h: Int, look: Look): Float {
        val fit = fitScale(w.toFloat(), h.toFloat(), look.viewport.width, look.viewport.height, look.angle)
        if (look.fill <= 0f) return fit
        return fit + (fillScale(w.toFloat(), h.toFloat(), look.viewport.width, look.viewport.height, look.angle) - fit) * look.fill
    }

    /** From picture pixels to screen pixels. */
    fun place(w: Int, h: Int, look: Look): Affine {
        val scale = baseScale(w, h, look) * look.zoom
        val c = c(look.angle) * scale; val s = s(look.angle) * scale
        val m = if (look.mirror) -1f else 1f
        val px = w / 2f + look.centerX; val py = h / 2f + look.centerY
        return Affine(
            c * m, s * m, -s, c,
            look.viewport.centerX - (c * m * px - s * py),
            look.viewport.centerY - (s * m * px + c * py),
        )
    }

    /** Moves the center just enough that the picture can't be pushed away from the screen's edges. */
    fun clampCenter(w: Int, h: Int, look: Look): Pair<Float, Float> {
        val scale = baseScale(w, h, look) * look.zoom
        val c = c(look.angle); val s = s(look.angle)
        val vw = look.viewport.width; val vh = look.viewport.height
        val m = if (look.mirror) -1f else 1f
        if (look.fill > 0.5f) {
            // Measured along the picture's own edges: no empty corners.
            val mx = max(0f, w / 2f - (vw * abs(c) + vh * abs(s)) / 2 / scale)
            val my = max(0f, h / 2f - (vw * abs(s) + vh * abs(c)) / 2 / scale)
            return look.centerX.coerceIn(-mx, mx) to look.centerY.coerceIn(-my, my)
        }
        // Measured along the screen: every part of the picture can be brought into view.
        val mx = max(0f, (scale * (w * abs(c) + h * abs(s)) - vw) / 2)
        val my = max(0f, (scale * (w * abs(s) + h * abs(c)) - vh) / 2)
        val x = look.centerX * m; val y = look.centerY
        val ox = ((x * c - y * s) * scale).coerceIn(-mx, mx) / scale
        val oy = ((x * s + y * c) * scale).coerceIn(-my, my) / scale
        return (ox * c + oy * s) * m to (-ox * s + oy * c)
    }

    /** A distance on the screen as a distance in the picture. */
    fun toPicture(dx: Float, dy: Float, look: Look, scale: Float): Pair<Float, Float> {
        val c = c(look.angle); val s = s(look.angle)
        val x = (dx * c + dy * s) / scale
        return (if (look.mirror) -x else x) to (-dx * s + dy * c) / scale
    }

    /** The part of the screen that shows picture: what a photo or video contains. */
    fun visible(w: Int, h: Int, look: Look): Box {
        val m = place(w, h, look)
        val xs = floatArrayOf(m.x(0f, 0f), m.x(w.toFloat(), 0f), m.x(0f, h.toFloat()), m.x(w.toFloat(), h.toFloat()))
        val ys = floatArrayOf(m.y(0f, 0f), m.y(w.toFloat(), 0f), m.y(0f, h.toFloat()), m.y(w.toFloat(), h.toFloat()))
        val v = look.viewport
        return Box(max(v.left, xs.min()), max(v.top, ys.min()), min(v.right, xs.max()), min(v.bottom, ys.max()))
    }

    class Shot(val width: Int, val height: Int, val place: Affine)

    /**
     * A canvas for what is on the screen. The whole picture keeps the camera's own pixels (times
     * [upscale]); a zoomed or filled one is enlarged by as much, so close-ups don't become tiny files.
     */
    fun shot(w: Int, h: Int, look: Look, upscale: Float = 1f): Shot {
        val box = visible(w, h, look)
        val k = upscale / fitScale(w.toFloat(), h.toFloat(), look.viewport.width, look.viewport.height, look.angle)
        val width = max(2, round(box.width * k).toInt()); val height = max(2, round(box.height * k).toInt())
        return Shot(width, height, place(w, h, look).onto(box.left, box.top, k))
    }

    /** The same picture on a canvas of a given size: centered, as large as possible. For a video whose view changes. */
    fun onCanvas(w: Int, h: Int, look: Look, canvasW: Int, canvasH: Int): Affine {
        val box = visible(w, h, look)
        val k = min(canvasW / box.width, canvasH / box.height)
        return place(w, h, look).onto(box.centerX - canvasW / 2f / k, box.centerY - canvasH / 2f / k, k)
    }

    fun nearestRightAngle(angle: Float) = round(angle / 90f) * 90f

    /** Holds the angle at 0, 90, 180 and 270 a little, without a jump on the way out. */
    fun magnet(angle: Float): Float {
        val right = nearestRightAngle(angle)
        val off = angle - right
        return when {
            abs(off) < HOLD -> right
            abs(off) < RELEASE -> right + off.sign * (abs(off) - HOLD) * RELEASE / (RELEASE - HOLD)
            else -> angle
        }
    }

    fun normalize(angle: Float) = ((angle % 360f) + 360f) % 360f

    private const val HOLD = 4f
    private const val RELEASE = 14f
    /** Let go this close to a right angle and the picture straightens itself. */
    const val SETTLE = 9f
}
