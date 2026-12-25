package com.trydent.scope

import com.trydent.scope.view.Box
import com.trydent.scope.view.Geometry
import com.trydent.scope.view.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class GeometryTest {
    // Folded, folded and turned, unfolded, tablet.
    private val screens = listOf(Box(0f, 100f, 1080f, 1900f), Box(80f, 0f, 1900f, 1080f), Box(0f, 90f, 2232f, 2200f), Box(0f, 0f, 2300f, 1600f))
    private val angles = (0..720).map { it * 0.5f }

    private fun corners(l: Look): List<Pair<Float, Float>> = Geometry.place(640, 480, l).let { m ->
        listOf(0f to 0f, 640f to 0f, 640f to 480f, 0f to 480f).map { (x, y) -> m.x(x, y) to m.y(x, y) }
    }

    @Test fun wholePictureAlwaysTouchesTheScreenEdges() {
        for (v in screens) for (a in angles) for (mirror in listOf(false, true)) {
            val c = corners(Look(v, a, mirror = mirror))
            val l = c.minOf { it.first }; val r = c.maxOf { it.first }; val t = c.minOf { it.second }; val b = c.maxOf { it.second }
            assertTrue("$v $a", l >= v.left - 0.1f && r <= v.right + 0.1f && t >= v.top - 0.1f && b <= v.bottom + 0.1f)
            assertTrue("$v $a", abs(r - l - v.width) < 0.5f || abs(b - t - v.height) < 0.5f)
        }
    }

    @Test fun fillingLeavesNoGap() {
        for (v in screens) for (a in angles) for (off in listOf(0f, 900f)) {
            var l = Look(v, a, fill = 1f, centerX = off, centerY = -off)
            l = Geometry.clampCenter(640, 480, l).let { (x, y) -> l.copy(centerX = x, centerY = y) }
            val scale = Geometry.baseScale(640, 480, l)
            for ((x, y) in listOf(v.left to v.top, v.right to v.top, v.left to v.bottom, v.right to v.bottom)) {
                val (px, py) = Geometry.toPicture(x - v.centerX, y - v.centerY, l, scale)
                assertTrue("$v $a", abs(px + l.centerX) <= 320.1f && abs(py + l.centerY) <= 240.1f)
            }
        }
    }

    @Test fun placeAndToPictureAgree() {
        for (a in angles) for (mirror in listOf(false, true)) {
            val l = Look(screens[2], a, 3f, 40f, -30f, mirror)
            val m = Geometry.place(640, 480, l)
            val x = m.x(100f, 200f); val y = m.y(100f, 200f)
            val (px, py) = Geometry.toPicture(x - l.viewport.centerX, y - l.viewport.centerY, l, Geometry.baseScale(640, 480, l) * 3f)
            assertEquals(100f, 320 + 40 + px, 0.05f); assertEquals(200f, 240 - 30 + py, 0.05f)
        }
    }

    @Test fun clampingIsStable() {
        for (v in screens) for (a in angles) for (z in listOf(1f, 1.3f, 5f)) for (f in listOf(0f, 1f)) for (mirror in listOf(false, true)) {
            val l = Look(v, a, z, 500f, 400f, mirror, f)
            val (x, y) = Geometry.clampCenter(640, 480, l)
            val (x2, y2) = Geometry.clampCenter(640, 480, l.copy(centerX = x, centerY = y))
            assertEquals(x, x2, 0.05f); assertEquals(y, y2, 0.05f)
        }
        assertEquals(0f to 0f, Geometry.clampCenter(640, 480, Look(screens[0], 0f, 1f, 100f, 100f)).let { abs(it.first) to abs(it.second) })
    }

    @Test fun photosKeepTheCameraResolution() {
        for (v in screens) {
            fun size(a: Float, z: Float = 1f) = Geometry.shot(640, 480, Look(v, a, z)).let { it.width to it.height }
            assertEquals(640 to 480, size(0f)); assertEquals(480 to 640, size(90f)); assertEquals(640 to 480, size(180f)); assertEquals(480 to 640, size(270f))
        }
        // Close-ups are not smaller than the whole picture.
        for (v in screens) for (z in listOf(1f, 3f)) Geometry.shot(640, 480, Look(v, 0f, z, fill = 1f)).let { assertTrue(it.width >= 640 && it.height >= 480) }
        // Straight pictures land exactly on the pixel grid.
        val m = Geometry.shot(640, 480, Look(screens[1], 90f)).place
        assertEquals(480f, m.x(0f, 0f), 0.01f); assertEquals(0f, m.y(0f, 0f), 0.01f)
        assertEquals(0f, m.x(640f, 480f), 0.01f); assertEquals(640f, m.y(640f, 480f), 0.01f)
    }

    @Test fun videoCanvasHoldsWhateverIsVisible() {
        for (a in angles) {
            val l = Look(screens[2], a)
            val m = Geometry.onCanvas(640, 480, l, 1280, 960)
            for ((x, y) in listOf(0f to 0f, 640f to 0f, 640f to 480f, 0f to 480f)) {
                assertTrue("$a", m.x(x, y) in -0.5f..1280.5f && m.y(x, y) in -0.5f..960.5f)
            }
        }
    }

    @Test fun magnetHoldsAndLetsGoSmoothly() {
        assertEquals(90f, Geometry.magnet(92f), 0f); assertEquals(-90f, Geometry.magnet(-87f), 0f); assertEquals(45f, Geometry.magnet(45f), 0f)
        var before = Geometry.magnet(-200f)
        for (i in -2000..2000) { val now = Geometry.magnet(i / 10f); assertTrue(now - before in -0.001f..0.2f); before = now }
        assertEquals(270f, Geometry.normalize(-90f), 0f)
    }
}
