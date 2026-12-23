package io.github.wheezyturbo.halflight.record

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.tanh

/**
 * The microphone. It runs whenever the camera does, so the level meters are live before a take and
 * recording can start without a gap.
 */
class SoundInput(
    private val context: Context,
    private val onLevels: (left: Float, right: Float, clipping: Boolean) -> Unit,
    private val onLost: () -> Unit,
) {
    @Volatile var gainDb = 0f
    @Volatile private var running = false
    @Volatile private var take: Take? = null
    private var worker: Thread? = null
    var channels = 2
        private set

    private class Take(val writer: ClipWriter, val boot: Boolean) {
        /** Sensor time of the first picture. Sound before it is thrown away. */
        @Volatile var zeroNs = 0L
        /** When the microphone's first sample was heard, on the camera's clock. */
        var originNs = 0L
        @Volatile var end = false
        val done = java.util.concurrent.CountDownLatch(1)
        var codec: MediaCodec? = null
        var samples = -1L
        var offsetUs = 0L
    }

    /** @param source a MediaRecorder.AudioSource value; [deviceId] picks an external microphone */
    @SuppressLint("MissingPermission")
    fun start(source: Int, deviceId: Int?): Boolean {
        stop()
        val rec = try { open(source, true) ?: open(source, false) ?: open(MediaRecorder.AudioSource.MIC, false) } catch (e: Exception) {
            Log.w(TAG, "microphone", e); null
        } ?: return false
        if (deviceId != null) inputs(context).firstOrNull { it.id == deviceId }?.let { rec.preferredDevice = it }
        channels = rec.channelCount
        try { rec.startRecording() } catch (e: Exception) { rec.release(); return false }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { rec.release(); return false }
        running = true
        worker = Thread({ loop(rec) }, "sound").apply { priority = Thread.MAX_PRIORITY; start() }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun open(source: Int, stereo: Boolean): AudioRecord? {
        val mask = if (stereo) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val min = AudioRecord.getMinBufferSize(RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) return null
        val r = AudioRecord.Builder().setAudioSource(source)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(max(min * 4, RATE / 2)).build()
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return null }
        return r
    }

    fun stop() {
        running = false
        worker?.join(1500)
        worker = null
    }

    /** Starts writing sound. [boot] says which clock the camera uses. */
    fun beginTake(writer: ClipWriter, boot: Boolean): Boolean {
        if (!running) return false
        take = Take(writer, boot)
        return true
    }

    fun setZero(ns: Long) { take?.let { if (it.zeroNs == 0L) it.zeroNs = ns } }

    fun endTake() {
        val t = take ?: return
        t.end = true
        if (running) t.done.await(2, java.util.concurrent.TimeUnit.SECONDS)
        take = null
    }

    /**
     * A moment of sound. [start] counts samples since the microphone opened, and [originNs] is when
     * sample 0 was heard, judged from this piece alone.
     */
    private class Piece(val data: ShortArray, val count: Int, val start: Long, val originNs: Long)

    // The camera's first frame is already a little old when it arrives here. Keeping the last few
    // seconds means its sound is still around, so a clip's sound starts with its picture.
    private val recent = ArrayDeque<Piece>()

    private fun loop(rec: AudioRecord) {
        val chunk = ShortArray(CHUNK * channels)
        val stamp = AudioTimestamp()
        var read = 0L
        var quietReads = 0
        recent.clear()
        try {
            while (running) {
                val n = rec.read(chunk, 0, chunk.size)
                if (n <= 0) {
                    if (n == AudioRecord.ERROR_DEAD_OBJECT || ++quietReads > 50) { onLost(); break }
                    continue
                }
                quietReads = 0
                val frames = n / channels
                read += frames
                level(chunk, n)
                // Time of this chunk's first sample.
                val mono = if (rec.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS)
                    stamp.nanoTime + (read - frames - stamp.framePosition) * 1_000_000_000L / RATE
                else System.nanoTime() - frames * 1_000_000_000L / RATE
                val piece = Piece(chunk.copyOf(), n, read - frames, mono - (read - frames) * 1_000_000_000L / RATE)
                recent.addLast(piece)
                while (recent.size > KEEP) recent.removeFirst()
                val t = take ?: continue
                if (t.done.count == 0L) continue
                try {
                    if (t.samples >= 0) encode(t, piece)
                    else if (t.zeroNs != 0L) {
                        // The clock reading wobbles from piece to piece, but the samples never do. So line
                        // the take up by the middle reading of the last few seconds, and then only count.
                        t.originNs = recent.map { it.originNs }.sorted()[recent.size / 2] +
                            if (t.boot) android.os.SystemClock.elapsedRealtimeNanos() - System.nanoTime() else 0L
                        for (p in recent) encode(t, p)
                    }
                    if (t.end) finish(t)
                } catch (e: Exception) {
                    Log.e(TAG, "sound encoder", e)
                    finish(t)
                    t.writer.giveUpOnSound()
                }
            }
        } finally {
            take?.let { finish(it) }
            runCatching { rec.stop() }
            rec.release()
            running = false
        }
    }

    private fun level(a: ShortArray, n: Int) {
        val g = 10f.pow(gainDb / 20f)
        var l = 0f
        var r = 0f
        var i = 0
        while (i < n) {
            val x = a[i] / 32768f * g
            val y = if (channels == 2) a[i + 1] / 32768f * g else x
            l = max(l, abs(x))
            r = max(r, abs(y))
            if (gainDb != 0f) {
                a[i] = (soft(x) * 32767f).toInt().toShort()
                if (channels == 2) a[i + 1] = (soft(y) * 32767f).toInt().toShort()
            }
            i += channels
        }
        onLevels(db(l), db(r), l > 0.985f || r > 0.985f)
    }

    /** Loud peaks bend instead of breaking when gain pushes them over the top. */
    private fun soft(x: Float): Float {
        val m = abs(x)
        if (m <= 0.8f) return x
        val y = 0.8f + 0.2f * tanh((m - 0.8f) / 0.2f)
        return if (x < 0) -y else y
    }

    private fun db(x: Float) = if (x < 1e-5f) -100f else 20f * log10(x)

    private fun encode(t: Take, p: Piece) {
        val a = p.data
        val n = p.count
        val c = t.codec ?: newCodec().also { t.codec = it }
        var from = 0
        if (t.samples < 0) {
            val early = t.zeroNs - (t.originNs + p.start * 1_000_000_000L / RATE)
            val skip = if (early > 0) (early * RATE / 1_000_000_000L).toInt() else 0
            if (skip * channels >= n) return
            from = skip * channels
            t.samples = 0
            t.offsetUs = if (early < 0) -early / 1000 else 0
            // Useful when a clip's sound starts late: how old the first picture was, and how far back the sound reached.
            val now = if (t.boot) android.os.SystemClock.elapsedRealtimeNanos() else System.nanoTime()
            val reach = t.originNs + recent.first().start * 1_000_000_000L / RATE
            missedMs = t.offsetUs / 1000
            Log.i(TAG, "first picture ${(now - t.zeroNs) / 1_000_000} ms old, sound kept for ${(now - reach) / 1_000_000} ms, gap $missedMs ms")
        }
        while (from < n) {
            val i = c.dequeueInputBuffer(20_000)
            if (i < 0) { drain(t, c, false); continue }
            val b = c.getInputBuffer(i)!!.order(java.nio.ByteOrder.nativeOrder())
            b.clear()
            val count = minOf(n - from, b.remaining() / 2 / channels * channels)
            b.asShortBuffer().put(a, from, count)
            c.queueInputBuffer(i, 0, count * 2, t.offsetUs + t.samples * 1_000_000L / RATE, 0)
            t.samples += count / channels
            from += count
        }
        drain(t, c, false)
    }

    private fun newCodec(): MediaCodec {
        val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, if (channels == 2) 256_000 else 160_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * channels * 4)
        }
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        return c
    }

    private fun drain(t: Take, c: MediaCodec, toEnd: Boolean) {
        val info = MediaCodec.BufferInfo()
        val until = System.nanoTime() + 1_000_000_000L
        while (true) {
            val i = c.dequeueOutputBuffer(info, if (toEnd) 20_000 else 0)
            when {
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> t.writer.onFormat(c.outputFormat, false)
                i >= 0 -> {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) t.writer.write(c.getOutputBuffer(i)!!, info, false)
                    c.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                !toEnd || System.nanoTime() > until -> return
            }
        }
    }

    private fun finish(t: Take) {
        t.codec?.let { c ->
            runCatching {
                val i = c.dequeueInputBuffer(100_000)
                if (i >= 0) {
                    c.queueInputBuffer(i, 0, 0, t.offsetUs + max(t.samples, 0) * 1_000_000L / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    drain(t, c, true)
                }
            }
            runCatching { c.stop() }
            c.release()
        }
        t.codec = null
        t.done.countDown()
    }

    companion object {
        /** How much of the last take's start had no sound, because the picture was older than the sound kept. */
        @Volatile var missedMs = 0L
            private set
        private const val TAG = "HalflightSound"
        const val RATE = 48_000
        private const val CHUNK = 1024
        private const val KEEP = RATE * 4 / CHUNK

        fun inputs(context: Context): List<AudioDeviceInfo> = context.getSystemService(AudioManager::class.java)
            .getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
                it.type in setOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE,
                    AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, 26 /* TYPE_BLE_HEADSET */)
            }

        fun name(d: AudioDeviceInfo): String = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone microphone"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB: ${d.productName}"
            else -> "Bluetooth: ${d.productName}"
        }
    }
}
