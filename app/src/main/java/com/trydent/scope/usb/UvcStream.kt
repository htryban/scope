package com.trydent.scope.usb

import java.nio.ByteBuffer

/** The native packet reader, see src/main/c/uvcstream.c. */
internal object UvcStream {
    init { System.loadLibrary("scope") }

    /**
     * A handle, or a negative errno. [exact] is the size of a raw frame, 0 for MJPEG. [sideEndpoint] is
     * the button of a standard camera, or the second channel of a supercamera ([vendor]). [small]: other request size, for controllers that stall.
     */
    @JvmStatic external fun open(
        fd: Int, endpoint: Int, isochronous: Boolean, packet: Int, payload: Int,
        exact: Int, capacity: Int, sideEndpoint: Int, sidePacket: Int, vendor: Boolean, small: Boolean,
    ): Long
    @JvmStatic external fun buffer(handle: Long, index: Int): ByteBuffer

    /** Index of the buffer with the newest frame, -1 if none came in time, -2 once the camera is gone. */
    @JvmStatic external fun next(handle: Long, timeoutMs: Int, out: LongArray): Int
    @JvmStatic external fun clearHalt(fd: Int, endpoint: Int): Int
    @JvmStatic external fun close(handle: Long)
}
