package io.github.wheezyturbo.halflight.record

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

data class VideoSpec(
    val mime: String,
    val encoder: String?,
    val size: Size,
    val fps: Int,
    val playbackFps: Int,
    val bitrate: Int,
    val tenBit: Boolean,
    /** Every frame a full picture. Bigger files that scrub smoothly on a weak computer. */
    val allIntra: Boolean,
    /** The camera writes straight into the encoder. The only way to keep up at 120 frames and more. */
    val direct: Boolean = false,
)

/** The phone's video encoder, fed by a surface. */
class VideoEncoder(val spec: VideoSpec, private val writer: ClipWriter, private val onError: (String) -> Unit) {
    private val thread = HandlerThread("video-out").apply { start() }
    private val handler = Handler(thread.looper)
    private val ended = CountDownLatch(1)
    private val codec: MediaCodec
    val surface: Surface
    val name: String get() = codec.name

    init {
        var made: MediaCodec? = null
        try {
            made = if (spec.encoder != null) MediaCodec.createByCodecName(spec.encoder) else MediaCodec.createEncoderByType(spec.mime)
            made.setCallback(Out(), handler)
            made.configure(format(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = made.createInputSurface()
            made.start()
            codec = made
        } catch (e: Exception) {
            made?.release()
            thread.quitSafely()
            throw IllegalStateException("The video encoder turned down these settings", e)
        }
    }

    private fun format() = MediaFormat.createVideoFormat(spec.mime, spec.size.width, spec.size.height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        // Slow motion packs more pictures into each second of the file, so the budget goes with it.
        setInteger(MediaFormat.KEY_BIT_RATE, spec.bitrate)
        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
        setInteger(MediaFormat.KEY_FRAME_RATE, if (spec.direct) spec.fps else spec.playbackFps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, if (spec.allIntra) 0 else 1)
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        setInteger(MediaFormat.KEY_OPERATING_RATE, spec.fps)
        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        if (spec.mime == MediaFormat.MIMETYPE_VIDEO_HEVC) {
            setInteger(MediaFormat.KEY_PROFILE, if (spec.tenBit) CodecProfileLevel.HEVCProfileMain10 else CodecProfileLevel.HEVCProfileMain)
        } else if (spec.mime == MediaFormat.MIMETYPE_VIDEO_AVC) {
            setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.AVCProfileHigh)
        }
    }

    // Frames straight from the camera carry the camera's clock, so they are put on the file's even grid here.
    private var firstUs = -1L
    private var lastIndex = -1L
    @Volatile var directFrames = 0L
        private set
    @Volatile var directMissing = 0L
        private set

    private fun onGrid(info: MediaCodec.BufferInfo) {
        if (firstUs < 0) firstUs = info.presentationTimeUs
        val n = maxOf(lastIndex + 1, Math.round((info.presentationTimeUs - firstUs) * spec.fps / 1e6))
        directMissing += n - lastIndex - 1
        lastIndex = n
        directFrames = n + 1
        info.presentationTimeUs = n * 1_000_000L / spec.playbackFps
    }

    private inner class Out : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, i: Int) = Unit

        override fun onOutputBufferAvailable(c: MediaCodec, i: Int, info: MediaCodec.BufferInfo) {
            try {
                val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                if (!config && info.size > 0) c.getOutputBuffer(i)?.let {
                    if (spec.direct) onGrid(info)
                    writer.write(it, info, true)
                }
                c.releaseOutputBuffer(i, false)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "output after stop", e)
            } catch (e: Exception) {
                Log.e(TAG, "write", e)
                onError(e.message ?: "The file couldn't be written.")
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended.countDown()
        }

        override fun onOutputFormatChanged(c: MediaCodec, f: MediaFormat) {
            try { writer.onFormat(f, true) } catch (e: Exception) {
                Log.e(TAG, "file", e)
                onError(e.message ?: "The file couldn't be made.")
            }
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) {
            Log.e(TAG, "encoder", e)
            ended.countDown()
            onError("The video encoder stopped: ${e.diagnosticInfo}")
        }
    }

    fun askForFullPicture() {
        runCatching { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    /** Call after the last frame has been drawn. Waits for the encoder to finish it. */
    fun finish() {
        val asked = runCatching { codec.signalEndOfInputStream() }.isSuccess
        if (asked && !ended.await(4, TimeUnit.SECONDS)) Log.w(TAG, "the encoder didn't say it was done")
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { surface.release() }
        thread.quitSafely()
    }

    companion object { private const val TAG = "HalflightVideo" }
}
