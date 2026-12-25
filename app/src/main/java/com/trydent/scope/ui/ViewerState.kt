package com.trydent.scope.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.positionChanged
import com.trydent.scope.view.Box
import com.trydent.scope.view.Geometry
import com.trydent.scope.view.Look
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max

/** How the picture is turned, zoomed and placed. The renderer follows [look]. */
@Stable
class ViewerState {
    var pictureW by mutableStateOf(640)
        private set
    var pictureH by mutableStateOf(480)
        private set
    var look by mutableStateOf(Look(Box(0f, 0f, 0f, 0f)))
        private set

    /** Where the current turn ends; the buttons add to this, so quick taps add up. */
    private var angleGoal = 0f
    private var turning: Job? = null
    private var zooming: Job? = null
    private var filling: Job? = null
    private var sizing: Job? = null
    var fill by mutableStateOf(false)
        private set
    /** For the label: the angle a turn is heading for, 0 to 359. */
    var shownAngle by mutableFloatStateOf(0f)
        private set

    private fun set(l: Look) {
        if (l.viewport.isEmpty) { look = l; return }
        val (x, y) = Geometry.clampCenter(pictureW, pictureH, l)
        look = l.copy(centerX = x, centerY = y)
    }

    fun setPicture(w: Int, h: Int) {
        if (w == pictureW && h == pictureH) return
        val k = w.toFloat() / pictureW
        pictureW = w; pictureH = h
        set(look.copy(centerX = look.centerX * k, centerY = look.centerY * k))
    }

    fun setViewport(scope: CoroutineScope, to: Box, glide: Boolean) {
        sizing?.cancel()
        val from = look.viewport
        if (!glide || from.isEmpty) { set(look.copy(viewport = to)); return }
        sizing = scope.launch {
            animate(0f, 1f, animationSpec = SMOOTH) { t, _ ->
                fun mix(a: Float, b: Float) = a + (b - a) * t
                set(look.copy(viewport = Box(mix(from.left, to.left), mix(from.top, to.top), mix(from.right, to.right), mix(from.bottom, to.bottom))))
            }
            set(look.copy(viewport = to))
        }
    }

    private fun turnTo(scope: CoroutineScope, goal: Float) {
        turning?.cancel()
        angleGoal = goal
        shownAngle = Geometry.normalize(goal)
        turning = scope.launch {
            animate(look.angle, goal, animationSpec = SMOOTH) { v, _ -> set(look.copy(angle = v)) }
            angleGoal = Geometry.normalize(goal)
            set(look.copy(angle = angleGoal))
        }
    }

    fun turn(scope: CoroutineScope, by: Float) = turnTo(scope, angleGoal + by)

    /** Back to how the camera delivers it, the short way round. */
    fun straighten(scope: CoroutineScope) = turnTo(scope, Math.round(look.angle / 360f) * 360f)

    fun toggleMirror() {
        // Swaps left and right as seen on the screen, whatever the angle: mirrored about the picture's
        // own axis, the angle has to change sign.
        turning?.cancel()
        angleGoal = Geometry.normalize(-angleGoal)
        shownAngle = angleGoal
        set(look.copy(mirror = !look.mirror, angle = angleGoal))
    }

    fun restore(fill: Boolean, mirror: Boolean) {
        this.fill = fill
        set(look.copy(fill = if (fill) 1f else 0f, mirror = mirror))
    }

    fun toggleFill(scope: CoroutineScope) {
        fill = !fill
        filling?.cancel()
        val goal = if (fill) 1f else 0f
        filling = scope.launch {
            animate(look.fill, goal, animationSpec = SMOOTH) { v, _ -> set(look.copy(fill = v.coerceIn(0f, 1f))) }
        }
        zoomTo(scope, 1f, null)
    }

    private fun zoomAround(factor: Float, at: Offset, pan: Offset) {
        val l = look
        val zoom = (l.zoom * factor).coerceIn(0.8f, MAX_ZOOM)
        val base = Geometry.baseScale(pictureW, pictureH, l)
        // The spot under the fingers stays under the fingers.
        val fx = at.x - l.viewport.centerX; val fy = at.y - l.viewport.centerY
        val (x0, y0) = Geometry.toPicture(fx - pan.x, fy - pan.y, l, base * l.zoom)
        val (x1, y1) = Geometry.toPicture(fx, fy, l, base * zoom)
        set(l.copy(zoom = zoom, centerX = l.centerX + x0 - x1, centerY = l.centerY + y0 - y1))
    }

    private fun zoomTo(scope: CoroutineScope, goal: Float, at: Offset?) {
        zooming?.cancel()
        val spot = at ?: Offset(look.viewport.centerX, look.viewport.centerY)
        zooming = scope.launch {
            animate(look.zoom, goal, animationSpec = SMOOTH) { v, _ -> zoomAround(v / look.zoom, spot, Offset.Zero) }
            zoomAround(goal / look.zoom, spot, Offset.Zero)
        }
    }

    fun doubleTap(scope: CoroutineScope, at: Offset) = zoomTo(scope, if (look.zoom > 1.05f) 1f else 2.5f, at)

    private enum class Gesture { NONE, PAN, TURN, ZOOM }

    /**
     * One finger moves a zoomed picture. Two fingers turn or zoom, whichever they do first, and it stays
     * that way until they are lifted: turning can never change the size by accident.
     */
    suspend fun PointerInputScope.gestures(scope: CoroutineScope, tick: () -> Unit) = awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false)
        val slop = viewConfiguration.touchSlop
        var kind = Gesture.NONE
        var turned = 0f
        var zoomed = 1f
        var moved = Offset.Zero
        var free = 0f // the angle the fingers ask for, before the magnet
        do {
            val event = awaitPointerEvent()
            val fingers = event.changes.count { it.pressed }
            val origin = Offset.Zero
            if (fingers >= 2) {
                val turn = event.calculateRotation()
                val zoom = event.calculateZoom()
                val pan = event.calculatePan()
                if (kind == Gesture.NONE || kind == Gesture.PAN) {
                    turned += turn
                    zoomed *= zoom
                    val reach = event.calculateCentroidSize(useCurrent = false)
                    val arc = abs(turned) * PI.toFloat() / 180 * reach
                    val stretch = abs(1 - zoomed) * reach
                    if (max(arc, stretch) > slop) {
                        if (arc >= stretch) {
                            kind = Gesture.TURN
                            turning?.cancel()
                            free = look.angle
                        } else {
                            kind = Gesture.ZOOM
                            zooming?.cancel()
                        }
                    }
                }
                when (kind) {
                    Gesture.TURN -> {
                        val was = look.angle
                        free += turn
                        val now = Geometry.magnet(free)
                        if (now != was && now == Geometry.nearestRightAngle(now)) tick()
                        angleGoal = now
                        shownAngle = Geometry.normalize(now)
                        set(look.copy(angle = now))
                    }
                    Gesture.ZOOM -> zoomAround(zoom, event.calculateCentroid(useCurrent = true) + origin, pan)
                    else -> Unit
                }
                event.changes.forEach { if (it.positionChanged()) it.consume() }
            } else if (fingers == 1 && (kind == Gesture.NONE || kind == Gesture.PAN)) {
                val pan = event.calculatePan()
                moved += pan
                if (kind == Gesture.NONE && moved.getDistance() > slop) { kind = Gesture.PAN; zooming?.cancel() }
                if (kind == Gesture.PAN) {
                    zoomAround(1f, Offset(look.viewport.centerX, look.viewport.centerY), pan)
                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                }
            }
        } while (event.changes.any { it.pressed })
        when (kind) {
            Gesture.TURN -> {
                val right = Geometry.nearestRightAngle(look.angle)
                turnTo(scope, if (abs(look.angle - right) < Geometry.SETTLE) right else look.angle)
            }
            Gesture.ZOOM -> if (look.zoom < 1.08f) zoomTo(scope, 1f, null)
            else -> Unit
        }
    }

    private companion object {
        val SMOOTH = spring<Float>(dampingRatio = 0.9f, stiffness = Spring.StiffnessMediumLow, visibilityThreshold = 0.001f)
        const val MAX_ZOOM = 10f
    }
}
