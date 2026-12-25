package com.trydent.scope

import com.trydent.scope.usb.PixelFormat
import com.trydent.scope.usb.VideoMode
import java.io.Closeable
import java.nio.ByteBuffer

/** A picture as it came from the camera. [data] is only valid until the next call to [FrameSource.next]. */
class Frame(val format: PixelFormat, val width: Int, val height: Int, val data: ByteBuffer, val size: Int, val timeNs: Long)

class StreamStats {
    var good = 0L
    var broken = 0L
    var skipped = 0L
    var presses = 0L
    var packetErrors = 0L
    /** USB requests that came back, with or without video. None at all means USB itself is stuck. */
    var transfers = 0L
}

class SourceGone(message: String) : Exception(message)

/** Something that delivers video: a USB scope, or a made-up one in debug builds. Used from one thread. */
interface FrameSource : Closeable {
    val name: String
    /** Best first. */
    val modes: List<VideoMode>
    val stats: StreamStats
    fun start(mode: VideoMode)
    fun stop()
    /** The newest frame, or null if none came in time. Throws [SourceGone] when the camera is unplugged. */
    fun next(timeoutMs: Int): Frame?
}
