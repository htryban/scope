package com.trydent.scope.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import com.trydent.scope.Frame
import com.trydent.scope.FrameSource
import com.trydent.scope.SourceGone
import com.trydent.scope.StreamStats
import java.io.IOException
import java.nio.ByteBuffer

/**
 * The "Geek szitman supercamera" family: cheap scopes made for the UseePlus and Sup-Anesok apps. They
 * don't follow the USB video standard but send JPEGs in packets of their own.
 *
 * Protocol facts from the public notes of hbens/geek-szitman-supercamera (CC0), pbkhrv/supercamera-webcam
 * and naorunaoru/szitcam. Commands go to the video interface: bb aa, code, 00, data (00 if none).
 * Older firmware: 05 starts, 06 stops, one resolution. Newer: 05 asks for details, 06 starts, 08 stops,
 * 0b picks a resolution.
 */
class SuperCamera private constructor(
    private val connection: UsbDeviceConnection,
    private val video: UsbInterface,
    private val side: UsbInterface?,
    override val name: String,
) : FrameSource {
    private val input = video.endpoint(UsbConstants.USB_DIR_IN)!!
    private val output = video.endpoint(UsbConstants.USB_DIR_OUT)!!
    private val sideInput = side?.endpoint(UsbConstants.USB_DIR_IN)
    private var details: Details? = null
    private var newer = false

    override var modes: List<VideoMode> = emptyList()
        private set
    override val stats = StreamStats()
    private var mode: VideoMode? = null
    private var handle = 0L
    private var buffers = emptyList<ByteBuffer>()
    private val out = LongArray(8)

    /** What newer firmware tells about itself. Resolutions are the camera's own codes. */
    data class Details(val lens: Int, val current: Int, val resolutions: List<Int>)

    private fun command(code: Int, vararg data: Int): Boolean {
        val head = byteArrayOf(0xBB.toByte(), 0xAA.toByte(), code.toByte(), 0)
        val bytes = head + if (data.isEmpty()) byteArrayOf(0) else data.map { it.toByte() }.toByteArray()
        val n = connection.bulkTransfer(output, bytes, bytes.size, 500)
        Log.i(TAG, "command %02x: $n".format(code))
        return n == bytes.size
    }

    /** Listens for up to [ms]; true once video arrives. Keeps the details if the camera sends them. */
    private fun listen(ms: Int): Boolean {
        val b = ByteArray(16384)
        val end = System.nanoTime() + ms * 1_000_000L
        while (System.nanoTime() < end) {
            val n = connection.bulkTransfer(input, b, b.size, 100)
            if (n < 5 || b[0] != 0xAA.toByte() || b[1] != 0xBB.toByte()) continue
            when (b[2].toInt()) {
                5 -> { details = parseDetails(b.copyOf(n)); Log.i(TAG, "details $details") }
                7, 10 -> return true
            }
        }
        return false
    }

    private fun begin() {
        if (!connection.setInterface(video)) throw IOException("The scope's video channel was refused")
        UvcStream.clearHalt(connection.fileDescriptor, output.address)
        // It ignores a start while it still runs for an app that was closed without a stop.
        if (newer) command(0x08) else command(0x06)
        Thread.sleep(200)
        val b = ByteArray(16384)
        for (i in 0 until 50) if (connection.bulkTransfer(input, b, b.size, 20) <= 0) break
        if (newer) { command(0x06); return }
        if (!command(0x05)) throw IOException("The scope does not answer")
        if (listen(700)) return
        if (details != null) {
            newer = true
            command(0x06)
            if (listen(700)) return
        }
        // What the vendor's own app says first, as an answer to the scope's search for an iPhone.
        side?.endpoint(UsbConstants.USB_DIR_OUT)?.let { connection.bulkTransfer(it, HELLO, HELLO.size, 300) }
        command(if (newer) 0x06 else 0x05)
        if (!listen(1500)) throw IOException("The scope is connected but sends no picture")
    }

    private fun run() {
        val h = UvcStream.open(
            connection.fileDescriptor, input.address, false, input.maxPacketSize, 0, 0, MAX_FRAME,
            sideInput?.address ?: 0, sideInput?.maxPacketSize ?: 0, true, false,
        )
        if (h in -4095L..0L) throw IOException("USB transfer failed (${-h})")
        handle = h
        buffers = List(3) { UvcStream.buffer(h, it) }
    }

    /** The scope doesn't say what it sends, so the first picture has to tell. */
    private fun discover() {
        begin()
        run()
        val end = System.nanoTime() + 3_000_000_000L
        var size: Pair<Int, Int>? = null
        while (size == null && System.nanoTime() < end) {
            val f = next(200) ?: continue
            val b = ByteArray(f.size).also { f.data.get(it) }
            size = Jpeg.size(b, b.size)
        }
        val (w, h) = size ?: throw IOException("The scope is connected but sends no picture")
        val now = VideoMode(PixelFormat.MJPEG, 1, 0, w, h, 0)
        val others = details?.takeIf { newer }?.resolutions.orEmpty().mapNotNull { code -> SIZES[code]?.let { (a, b) -> VideoMode(PixelFormat.MJPEG, 1, code, a, b, 0) } }
        modes = (others.ifEmpty { listOf(now) }).sortedByDescending { it.width * it.height }
        mode = modes.firstOrNull { it.width == w && it.height == h } ?: now
        Log.i(TAG, "sends ${w}x$h, offers ${modes.map { "${it.width}x${it.height}" }}")
    }

    override fun start(mode: VideoMode) {
        if (handle != 0L && this.mode == mode) return
        stop()
        begin()
        if (mode.frameIndex > 0) { command(0x0B, 2, details?.lens ?: 0, mode.frameIndex and 0xFF, mode.frameIndex shr 8); Thread.sleep(300) }
        run()
        this.mode = mode
    }

    override fun next(timeoutMs: Int): Frame? {
        if (handle == 0L) return null
        val i = UvcStream.next(handle, timeoutMs, out)
        stats.good = out[2]
        stats.broken = out[3]
        stats.skipped = out[4]
        stats.presses = out[5]
        stats.packetErrors = out[6]
        stats.transfers = out[7]
        if (i == -2) throw SourceGone("unplugged")
        if (i < 0) return null
        val data = buffers[i]
        data.clear().limit(out[0].toInt())
        return Frame(PixelFormat.MJPEG, mode?.width ?: 0, mode?.height ?: 0, data, out[0].toInt(), out[1])
    }

    override fun stop() {
        if (handle == 0L) return
        buffers = emptyList()
        UvcStream.close(handle)
        handle = 0
        mode = null
        command(if (newer) 0x08 else 0x06)
    }

    override fun close() {
        stop()
        connection.releaseInterface(video)
        side?.let(connection::releaseInterface)
        connection.close()
    }

    companion object {
        private const val TAG = "ScopeUsb"
        private const val MAX_FRAME = 4 shl 20
        private val HELLO = byteArrayOf(-1, 0x55, -1, 0x55, 0xEE.toByte(), 0x10)
        private val SIZES = mapOf(
            1 to (320 to 240), 2 to (480 to 480), 4 to (640 to 480), 8 to (1280 to 720), 16 to (1280 to 960),
            32 to (1920 to 1080), 64 to (1920 to 1440), 128 to (2592 to 1944), 256 to (3840 to 2160),
        )

        private fun UsbInterface.endpoint(direction: Int): UsbEndpoint? =
            (0 until endpointCount).map(::getEndpoint).firstOrNull { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == direction }

        fun isCamera(d: UsbDevice): Boolean =
            d.manufacturerName == "Geek szitman" || d.vendorId == 0x2CE3 && d.productId == 0x3828 || d.vendorId == 0x0329 && d.productId == 0x2022

        /** Reply 05: from byte 6 version, 16 bytes each of vendor, product and firmware, then the capabilities. */
        fun parseDetails(b: ByteArray): Details? {
            fun u8(i: Int) = b[i].toInt() and 0xFF
            fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
            val at = 6 + 1 + 48 + 1 + 8 + 16
            if (b.size < at + 20) return null
            return Details(u8(at + 1), u16(at + 2), List(8) { u16(at + 4 + 2 * it) }.filter { it in SIZES }.distinct())
        }

        fun open(manager: UsbManager, device: UsbDevice): SuperCamera {
            val all = (0 until device.interfaceCount).map(device::getInterface).filter { it.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC }
            // The video interface is the one that has to be switched on; its idle setting has no endpoints.
            val video = all.firstOrNull { it.alternateSetting == 1 && it.endpoint(UsbConstants.USB_DIR_IN) != null && it.endpoint(UsbConstants.USB_DIR_OUT) != null }
                ?: throw IOException("This kind of scope is not supported yet")
            val side = all.firstOrNull { it.id != video.id && it.endpoint(UsbConstants.USB_DIR_IN) != null }
            val connection = manager.openDevice(device) ?: throw IOException("Android could not open the scope")
            try {
                for (i in listOfNotNull(side, video)) if (!connection.claimInterface(i, true)) throw IOException("Another app is using the scope")
                return SuperCamera(connection, video, side, "USB scope").apply { discover() }
            } catch (e: Exception) {
                connection.close()
                throw e
            }
        }
    }
}
