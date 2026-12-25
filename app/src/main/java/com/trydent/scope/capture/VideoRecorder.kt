package com.trydent.scope.capture

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.util.Log
import com.trydent.scope.view.Geometry
import com.trydent.scope.view.Look
import com.trydent.scope.view.Renderer
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToInt

/** Records what the renderer shows as an H.264 MP4. One object per recording. */
class VideoRecorder(private val context: Context, private val gallery: Gallery, private val renderer: Renderer) {
    private val thread = HandlerThread("scope-video").apply { start() }
    private val ended = CountDownLatch(1)
    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var file: ParcelFileDescriptor? = null
    private var uri: Uri? = null
    private var track = -1
    private var frames = 0
    @Volatile var error: Exception? = null
        private set

    /** Called once if recording breaks off by itself, for example because storage is full. */
    var onBroken: () -> Unit = {}

    fun start(srcW: Int, srcH: Int, fps: Float, look: Look) {
        try {
            val format = format(srcW, srcH, if (fps > 0) fps else 30f, look)
            val w = format.getInteger(MediaFormat.KEY_WIDTH)
            val h = format.getInteger(MediaFormat.KEY_HEIGHT)
            val target = gallery.create(video = true).also { uri = it }
            val fd = context.contentResolver.openFileDescriptor(target, "rw")?.also { file = it } ?: throw IOException("The video file could not be opened")
            muxer = MediaMuxer(fd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val c = MediaCodec.createEncoderByType(MIME).also { codec = it }
            c.setCallback(Output(), Handler(thread.looper))
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = c.createInputSurface()
            c.start()
            if (!renderer.setEncoder(surface, w, h)) throw IOException("The encoder could not be connected")
            Log.i(TAG, "recording ${w}x$h at $fps fps")
        } catch (e: Exception) {
            renderer.setEncoder(null, 0, 0)
            close()
            uri?.let(gallery::discard)
            throw e
        }
    }

    /** Finishes the file. Blocks for a moment. Null if there is nothing worth keeping. */
    fun stop(): Capture? {
        renderer.setEncoder(null, 0, 0)
        val c = codec
        if (error == null && c != null) {
            runCatching { c.signalEndOfInputStream() }
            if (!ended.await(4, TimeUnit.SECONDS)) Log.w(TAG, "the encoder never finished")
        }
        close()
        val u = uri ?: return null
        if (frames == 0) { gallery.discard(u); return null }
        gallery.publish(u)
        return Capture(u, true, gallery.thumbnail(u))
    }

    private fun close() {
        // The encoder's callbacks end before the muxer goes away.
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        thread.quitSafely()
        runCatching { thread.join(1000) }
        runCatching { if (track >= 0 && frames > 0) muxer?.stop() }.onFailure { Log.e(TAG, "closing the file", it) }
        runCatching { muxer?.release() }
        runCatching { file?.close() }
    }

    private inner class Output : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            val m = muxer ?: return
            if (track < 0) { track = m.addTrack(format); m.start() }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            try {
                val data = codec.getOutputBuffer(index)
                val setup = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (data != null && info.size > 0 && !setup && track >= 0 && error == null) {
                    muxer!!.writeSampleData(track, data, info)
                    frames++
                }
                codec.releaseOutputBuffer(index, false)
            } catch (e: Exception) {
                fail(e)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended.countDown()
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) = fail(e)

        private fun fail(e: Exception) {
            if (error != null) return
            Log.e(TAG, "recording", e)
            error = e
            ended.countDown()
            onBroken()
        }
    }

    private companion object {
        const val TAG = "ScopeVideo"
        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        fun format(srcW: Int, srcH: Int, fps: Float, look: Look): MediaFormat {
            // Small pictures are doubled: H.264 keeps only a quarter of the color, and turned pictures stay crisp.
            val up = if (min(srcW, srcH) < 720) 2f else 1f
            val shot = Geometry.shot(srcW, srcH, look, up)
            val video = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .firstOrNull { it.isEncoder && MIME in it.supportedTypes }?.getCapabilitiesForType(MIME)?.videoCapabilities
            var w = shot.width.toFloat(); var h = shot.height.toFloat()
            val step = maxOf(2, video?.widthAlignment ?: 16, video?.heightAlignment ?: 16)
            fun even(v: Float) = ((v / step).roundToInt() * step).coerceAtLeast(160)
            while (video != null && !video.isSizeSupported(even(w), even(h)) && min(w, h) > 200) { w *= 0.75f; h *= 0.75f }
            return MediaFormat.createVideoFormat(MIME, even(w), even(h)).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, (even(w) * even(h) * fps * 0.22f).toInt().coerceIn(4_000_000, 40_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps.roundToInt().coerceAtLeast(1))
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }
    }
}
