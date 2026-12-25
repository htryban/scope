package com.trydent.scope

import com.trydent.scope.usb.Jpeg
import com.trydent.scope.usb.PixelFormat
import com.trydent.scope.usb.UvcDevice
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DescriptorTest {
    /** Read from the Klein Tools ET16 (0c45:64ab). */
    private val klein = javaClass.getResource("/klein-et16.hex")!!.readText().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    @Test fun kleinScope() {
        val d = UvcDevice.parse(klein)!!
        assertEquals(0x100, d.uvcVersion); assertEquals(26, d.probeSize)
        assertEquals(0, d.controlInterface); assertEquals(1, d.streamInterface)
        assertEquals(0x87, d.buttonEndpoint); assertEquals(16, d.buttonPacket)
        assertTrue(d.canHoldFrameRate)
        assertEquals(6, d.modes.size)
        assertEquals(11, d.alts.size)
        assertEquals(3060, d.alts.last().bytesPerInterval)
        val best = d.ranked.first()
        assertEquals("YUY2 640x480@333333", best.key)
        assertEquals(PixelFormat.MJPEG, d.ranked[1].format); assertEquals(640, d.ranked[1].width)
    }

    @Test fun picksTheSmallestSettingThatIsEnough() {
        val d = UvcDevice.parse(klein)!!
        assertEquals(1, d.altFor(192)!!.number)
        assertEquals(7, d.altFor(944 + 1)!!.number)
        assertEquals(11, d.altFor(3060)!!.number)
        assertEquals(11, d.altFor(5000)!!.number)
        assertEquals(11, d.altFor(0)!!.number)
    }

    @Test fun damagedDescriptorsDoNotCrash() {
        for (n in klein.indices) UvcDevice.parse(klein.copyOf(n))
        val r = java.util.Random(1)
        repeat(20_000) { UvcDevice.parse(klein.copyOf().also { b -> repeat(3) { b[r.nextInt(b.size)] = r.nextInt().toByte() } }) }
        assertNull(UvcDevice.parse(ByteArray(0)))
    }

    private fun segment(marker: Int, vararg body: Int) = byteArrayOf(-1, marker.toByte(), 0, (body.size + 2).toByte()) + body.map { it.toByte() }

    @Test fun missingHuffmanTablesAreAdded() {
        val start = byteArrayOf(-1, 0xD8.toByte()) + segment(0xE0, 1, 2, 3) + segment(0xDB, 4, 5)
        val scan = segment(0xDA, 1, 1) + byteArrayOf(9, 9, -1, 0xD9.toByte())
        val out = ByteArray(2000)
        val n = Jpeg.complete(start + scan, start.size + scan.size, out)
        assertArrayEquals(start + Jpeg.TABLES + scan, out.copyOf(n))
        val whole = start + segment(0xC4, 1, 2) + scan
        assertArrayEquals(whole, out.copyOf(Jpeg.complete(whole, whole.size, out)))
        assertEquals(0, Jpeg.complete(start + scan, start.size + scan.size, ByteArray(100)))
        val r = java.util.Random(2)
        repeat(20_000) { val b = ByteArray(r.nextInt(60)) { r.nextInt().toByte() }; assertNotNull(Jpeg.complete(b, b.size, out)) }
    }

    @Test fun jpegSize() {
        val sof = segment(0xC0, 8, 0x01, 0xE0, 0x02, 0x80, 1, 2, 3)
        val b = byteArrayOf(-1, 0xD8.toByte()) + segment(0xE0, 1, 2) + segment(0xC4, 1) + sof + ByteArray(10)
        assertEquals(640 to 480, Jpeg.size(b, b.size))
        assertNull(Jpeg.size(b, 12))
    }

    @Test fun supercameraDetails() {
        val b = ByteArray(6 + 98)
        val at = 80
        b[at] = 2; b[at + 1] = 1; b[at + 2] = 4
        b[at + 4] = 4; b[at + 6] = 8; b[at + 8] = 32
        val d = com.trydent.scope.usb.SuperCamera.parseDetails(b)!!
        assertEquals(listOf(4, 8, 32), d.resolutions); assertEquals(1, d.lens); assertEquals(4, d.current)
        assertNull(com.trydent.scope.usb.SuperCamera.parseDetails(ByteArray(50)))
    }
}
