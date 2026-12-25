package com.trydent.scope.usb

/** How a camera packs its pictures. Raw YUY2 has no compression artefacts but needs far more USB bandwidth. */
enum class PixelFormat { YUY2, MJPEG }

/** One resolution and frame rate the camera offers. Intervals are in 100 ns, as USB counts them. */
data class VideoMode(
    val format: PixelFormat,
    val formatIndex: Int,
    val frameIndex: Int,
    val width: Int,
    val height: Int,
    val interval: Int,
) {
    /** 0 if the camera does not say. */
    val fps: Float get() = if (interval > 0) 10_000_000f / interval else 0f
    val rawSize: Int get() = width * height * 2
    val key: String get() = "$format ${width}x$height@$interval"
}

/** One alternate setting of the video interface: how much USB time the camera may use. */
data class AltSetting(val number: Int, val endpoint: Int, val isochronous: Boolean, val packet: Int, val bytesPerInterval: Int)

/** What the app needs to know about a USB camera, read from its descriptors. */
data class UvcDevice(
    val uvcVersion: Int,
    val controlInterface: Int,
    val streamInterface: Int,
    val cameraTerminal: Int,
    val cameraControls: Int,
    val buttonEndpoint: Int,
    val buttonPacket: Int,
    val modes: List<VideoMode>,
    val alts: List<AltSetting>,
    val superSpeed: Boolean,
) {
    /** Length of the negotiation block; it grew with each version of the standard. */
    val probeSize: Int get() = when { uvcVersion >= 0x150 -> 48; uvcVersion >= 0x110 -> 34; else -> 26 }

    /** The frame rate can be held in the dark instead of being halved for longer exposures. */
    val canHoldFrameRate: Boolean get() = cameraTerminal != 0 && cameraControls and 0x04 != 0

    /** Best first: smooth video before slide shows, then size, then speed, then no compression. */
    val ranked: List<VideoMode> get() {
        val room = alts.filter { it.isochronous }.maxOfOrNull { it.bytesPerInterval * 8000L }
        return modes
            .filter { it.format != PixelFormat.YUY2 || room == null || it.rawSize * it.fps.toDouble() <= room }
            .sortedWith(
                compareByDescending<VideoMode> { it.fps > 23f }
                    .thenByDescending { it.width * it.height }
                    .thenByDescending { it.fps }
                    .thenBy { it.format != PixelFormat.YUY2 },
            )
    }

    /** The smallest setting that carries [payload] bytes per interval; the largest if none does. */
    fun altFor(payload: Int): AltSetting? =
        alts.filter { payload in 1..it.bytesPerInterval }.minByOrNull { it.bytesPerInterval } ?: alts.maxByOrNull { it.bytesPerInterval }

    companion object {
        private const val VIDEO = 0x0E

        /** Null if the device has no video stream this app can show. */
        fun parse(raw: ByteArray): UvcDevice? {
            fun u8(i: Int) = if (i < raw.size) raw[i].toInt() and 0xFF else 0
            fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
            fun u32(i: Int) = u16(i) or (u16(i + 2) shl 16)

            var version = 0x100
            var control = -1
            var stream = -1
            var terminal = 0
            var controls = 0
            var button = 0
            var buttonPacket = 0
            var superSpeed = false
            val modes = mutableListOf<VideoMode>()
            val alts = mutableListOf<AltSetting>()

            var iface = -1
            var alt = 0
            var subclass = 0
            var format: PixelFormat? = null
            var formatIndex = 0
            var i = 0
            while (i + 2 <= raw.size) {
                val len = u8(i)
                if (len < 2) break
                when (u8(i + 1)) {
                    0x01 -> superSpeed = u16(i + 2) >= 0x300
                    0x04 -> {
                        iface = u8(i + 2)
                        alt = u8(i + 3)
                        subclass = if (u8(i + 5) == VIDEO) u8(i + 6) else 0
                        format = null
                        if (subclass == 1 && control < 0) control = iface
                        if (subclass == 2 && stream < 0) stream = iface
                    }
                    0x05 -> {
                        val address = u8(i + 2)
                        val type = u8(i + 3) and 3
                        val w = u16(i + 4)
                        val packet = w and 0x7FF
                        if (address and 0x80 != 0) when {
                            subclass == 1 && iface == control && type == 3 -> { button = address; buttonPacket = packet }
                            subclass == 2 && iface == stream && (type == 1 || type == 2) -> {
                                val bytes = if (type == 1) packet * (1 + (w shr 11 and 3)) else packet
                                if (bytes > 0) alts += AltSetting(alt, address, type == 1, packet, bytes)
                            }
                        }
                    }
                    // SuperSpeed endpoints state their real budget in a companion descriptor.
                    0x30 -> if (subclass == 2 && iface == stream && alts.lastOrNull()?.let { it.number == alt && it.isochronous } == true) {
                        val bytes = u16(i + 4)
                        if (bytes > 0) alts[alts.lastIndex] = alts.last().copy(bytesPerInterval = bytes)
                    }
                    0x24 -> if (subclass == 1 && iface == control) when (u8(i + 2)) {
                        0x01 -> version = u16(i + 3)
                        0x02 -> if (u16(i + 4) == 0x0201) {
                            terminal = u8(i + 3)
                            for (k in 0 until minOf(u8(i + 14), 3)) controls = controls or (u8(i + 15 + k) shl 8 * k)
                        }
                    } else if (subclass == 2 && iface == stream) when (u8(i + 2)) {
                        0x04 -> {
                            formatIndex = u8(i + 3)
                            val code = String(CharArray(4) { u8(i + 5 + it).toChar() })
                            format = if (code == "YUY2" || code == "YUYV") PixelFormat.YUY2 else null
                        }
                        0x06 -> { formatIndex = u8(i + 3); format = PixelFormat.MJPEG }
                        // Other formats (H.264 and the like) and their frames are left out.
                        0x10, 0x0A, 0x0C, 0x12, 0x13 -> format = null
                        0x05, 0x07 -> format?.let { f ->
                            val width = u16(i + 5)
                            val height = u16(i + 7)
                            val count = u8(i + 25)
                            val intervals = if (count == 0) listOf(u32(i + 26), u32(i + 21)) else List(count) { u32(i + 26 + 4 * it) }
                            if (width in 16..8192 && height in 16..8192) intervals.filter { it in 10_000..100_000_000 }.distinct().forEach {
                                modes += VideoMode(f, formatIndex, u8(i + 3), width, height, it)
                            }
                        }
                    }
                }
                i += len
            }
            if (control < 0 || stream < 0 || modes.isEmpty() || alts.isEmpty()) return null
            return UvcDevice(version, control, stream, terminal, controls, button, buttonPacket, modes.distinctBy { it.key }, alts, superSpeed)
        }
    }
}
