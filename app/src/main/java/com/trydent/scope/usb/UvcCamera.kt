package com.trydent.scope.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import com.trydent.scope.Frame
import com.trydent.scope.FrameSource
import com.trydent.scope.SourceGone
import com.trydent.scope.StreamStats
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Any camera that follows the USB video class standard, which covers practically every USB scope. */
class UvcCamera private constructor(
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val info: UvcDevice,
) : FrameSource {
    override val name: String = device.productName?.trim()?.ifEmpty { null } ?: "USB camera"
    override val modes: List<VideoMode> = info.ranked
    override val stats = StreamStats()

    private var handle = 0L
    private var mode: VideoMode? = null
    private var buffers = emptyList<ByteBuffer>()
    private val out = LongArray(8)

    private fun usbInterface(id: Int, alt: Int): UsbInterface? =
        (0 until device.interfaceCount).map(device::getInterface).firstOrNull { it.id == id && it.alternateSetting == alt }

    private fun claim() {
        for (id in listOf(info.controlInterface, info.streamInterface)) {
            // true: take it from the kernel's own driver if that got there first.
            val i = usbInterface(id, 0)
            if (i == null || !connection.claimInterface(i, true)) throw IOException("Interface $id is in use")
        }
    }

    private fun request(set: Boolean, code: Int, value: Int, index: Int, data: ByteArray): Int =
        connection.controlTransfer(if (set) 0x21 else 0xA1, code, value, index, data, data.size, 1000)

    private fun negotiate(mode: VideoMode): ByteBuffer {
        val block = ByteBuffer.allocate(info.probeSize).order(ByteOrder.LITTLE_ENDIAN)
        block.putShort(0, 1) // keep the frame interval, adjust the rest
        block.put(2, mode.formatIndex.toByte())
        block.put(3, mode.frameIndex.toByte())
        block.putInt(4, mode.interval)
        fun set(selector: Int) = request(true, SET_CUR, selector shl 8, info.streamInterface, block.array())
        fun get() = request(false, GET_CUR, PROBE shl 8, info.streamInterface, block.array())
        if (set(PROBE) < 0) throw IOException("The camera refused ${mode.key}")
        // Twice, like every desktop driver: the first answer holds the camera's limits, the second settles on them.
        if (get() >= 24) {
            if (set(PROBE) >= 0) get()
        }
        if (block.get(2).toInt() != mode.formatIndex || block.get(3).toInt() != mode.frameIndex) throw IOException("The camera switched ${mode.key} to another mode")
        if (set(COMMIT) < 0) throw IOException("The camera refused to start ${mode.key}")
        return block
    }

    private var small = false
    private var stalled = false

    /** USB itself stopped, not just the picture: use the other request size next time. */
    fun markStalled() { stalled = true }

    override fun start(mode: VideoMode) {
        stop()
        stats.transfers = 0
        val idle = usbInterface(info.streamInterface, 0) ?: throw IOException("No video interface")
        connection.setInterface(idle)
        val block = negotiate(mode)
        val frameSize = block.getInt(18)
        val payload = block.getInt(22)
        val alt = info.altFor(payload) ?: throw IOException("No video endpoint")
        if (alt.isochronous || alt.number != 0) {
            val active = usbInterface(info.streamInterface, alt.number) ?: throw IOException("No setting ${alt.number}")
            if (!connection.setInterface(active)) throw IOException("Setting ${alt.number} was refused")
        }
        val exact = if (mode.format == PixelFormat.YUY2) mode.rawSize else 0
        val capacity = if (exact > 0) exact else maxOf(frameSize.coerceIn(0, MAX_FRAME), mode.rawSize)
        Log.i(TAG, "start ${mode.key} payload=$payload frame=$frameSize $alt interval=${block.getInt(4)}")
        val h = UvcStream.open(
            connection.fileDescriptor, alt.endpoint, alt.isochronous,
            if (alt.isochronous) alt.bytesPerInterval else alt.packet,
            if (payload > 0) payload else alt.bytesPerInterval,
            exact, capacity, info.buttonEndpoint, info.buttonPacket, false, small,
        )
        if (h in -4095L..0L) throw IOException("USB transfer failed (${-h})")
        handle = h
        buffers = List(3) { UvcStream.buffer(h, it) }
        this.mode = mode
    }

    /** Keeps the full frame rate in the dark (true), or lets the camera slow down for a brighter picture. */
    fun holdFrameRate(hold: Boolean): Boolean {
        if (!info.canHoldFrameRate) return false
        val index = info.cameraTerminal shl 8 or info.controlInterface
        val before = ByteArray(1)
        val read = request(false, GET_CUR, AE_PRIORITY shl 8, index, before)
        val set = request(true, SET_CUR, AE_PRIORITY shl 8, index, byteArrayOf(if (hold) 0 else 1))
        Log.i(TAG, "auto exposure priority was ${before[0]} ($read), set to ${if (hold) 0 else 1}: $set")
        return set >= 0
    }

    override fun next(timeoutMs: Int): Frame? {
        val m = mode ?: return null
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
        return Frame(m.format, m.width, m.height, data, out[0].toInt(), out[1])
    }

    override fun stop() {
        if (handle == 0L) return
        buffers = emptyList()
        UvcStream.close(handle)
        if (stalled) { small = !small; stalled = false }
        handle = 0
        mode = null
        usbInterface(info.streamInterface, 0)?.let(connection::setInterface)
    }

    override fun close() {
        stop()
        for (id in listOf(info.streamInterface, info.controlInterface)) usbInterface(id, 0)?.let(connection::releaseInterface)
        connection.close()
    }

    companion object {
        private const val TAG = "ScopeUsb"
        private const val SET_CUR = 0x01
        private const val GET_CUR = 0x81
        private const val PROBE = 1
        private const val COMMIT = 2
        private const val AE_PRIORITY = 3
        private const val MAX_FRAME = 64 shl 20

        fun isCamera(d: UsbDevice): Boolean = (0 until d.interfaceCount).any {
            val i = d.getInterface(it)
            i.interfaceClass == UsbConstants.USB_CLASS_VIDEO && i.interfaceSubclass == 2
        }

        fun open(manager: UsbManager, device: UsbDevice): UvcCamera {
            val connection = manager.openDevice(device) ?: throw IOException("Android could not open the camera")
            try {
                val info = UvcDevice.parse(connection.rawDescriptors ?: ByteArray(0)) ?: throw IOException("This camera has no video format the app can show")
                Log.i(TAG, "%04x:%04x %s".format(device.vendorId, device.productId, info))
                return UvcCamera(device, connection, info).apply { claim() }
            } catch (e: Exception) {
                connection.close()
                throw e
            }
        }
    }
}
