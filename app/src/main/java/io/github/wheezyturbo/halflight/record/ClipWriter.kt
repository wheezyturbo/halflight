package io.github.wheezyturbo.halflight.record

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/** Where a finished clip lives. */
class Clip(val uri: Uri?, val file: File?, val name: String, val bytes: Long, val frames: Long)

/**
 * Writes sound and picture into MP4 files. A long take is split at about 3.8 GB on a full picture,
 * with nothing lost in between, because older players choke on bigger files and a crash then costs
 * one part rather than the whole take.
 */
class ClipWriter(
    private val context: Context,
    private val baseName: String,
    private val turn: Int,
    private val wantsSound: Boolean,
    /** Set to write to this folder instead of the gallery. Used by the phone check. */
    private val privateFolder: File? = null,
) {
    private class Part(val muxer: MediaMuxer, val pfd: ParcelFileDescriptor?, val uri: Uri?, val file: File?, val name: String) {
        var video = -1
        var audio = -1
        var bytes = 0L
        var startUs = 0L
        var frames = 0L
        var lastAudioUs = -1L
        var lastVideoUs = -1L
    }

    private class Held(val data: ByteBuffer, val info: MediaCodec.BufferInfo, val video: Boolean)

    private var part: Part? = null
    private var number = 0
    private var videoFormat: MediaFormat? = null
    private var audioFormat: MediaFormat? = null
    private val waiting = ArrayDeque<Held>()
    private var closed = false
    val clips = mutableListOf<Clip>()
    var totalBytes = 0L
        private set

    @Synchronized
    fun onFormat(format: MediaFormat, video: Boolean) {
        if (video) videoFormat = format else audioFormat = format
        if (closed || part != null || videoFormat == null || (wantsSound && audioFormat == null)) return
        part = openPart(0L)
        while (waiting.isNotEmpty()) waiting.removeFirst().let { put(it.data, it.info, it.video) }
    }

    /** Called if the microphone fails to start, so the picture isn't held back waiting for it. */
    @Synchronized
    fun giveUpOnSound() {
        if (closed || part != null || videoFormat == null) { soundLost = true; return }
        soundLost = true
        part = openPart(0L)
        while (waiting.isNotEmpty()) waiting.removeFirst().let { if (it.video) put(it.data, it.info, true) }
    }

    private var soundLost = false

    @Synchronized
    fun write(data: ByteBuffer, info: MediaCodec.BufferInfo, video: Boolean) {
        if (closed || info.size == 0) return
        if (part == null) {
            if (video && soundLost && videoFormat != null) part = openPart(0L)
            else {
                val copy = ByteBuffer.allocateDirect(info.size)
                data.position(info.offset)
                data.limit(info.offset + info.size)
                copy.put(data)
                copy.flip()
                waiting.addLast(Held(copy, MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }, video))
                return
            }
        }
        put(data, info, video)
    }

    // Sound is held until the picture has reached the same moment, so both end together and a split
    // between parts falls at the same place in each.
    private val heldSound = ArrayDeque<Held>()
    private var pictureUs = 0L

    private fun letSoundThrough(untilUs: Long) {
        while (heldSound.isNotEmpty() && heldSound.first().info.presentationTimeUs <= untilUs) heldSound.removeFirst().let { store(it.data, it.info, false) }
    }

    private fun put(data: ByteBuffer, info: MediaCodec.BufferInfo, video: Boolean) {
        val now = info.presentationTimeUs
        if (!video) {
            if (now <= pictureUs) { store(data, info, false); return }
            val copy = ByteBuffer.allocate(info.size)
            data.position(info.offset)
            data.limit(info.offset + info.size)
            copy.put(data)
            copy.flip()
            heldSound.addLast(Held(copy, MediaCodec.BufferInfo().apply { set(0, info.size, now, info.flags) }, false))
            return
        }
        val p = part ?: return
        if (p.bytes > SPLIT_BYTES && info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) {
            letSoundThrough(now - 1)
            closePart(p)
            part = openPart(now)
        }
        store(data, info, true)
        pictureUs = maxOf(pictureUs, now)
        letSoundThrough(pictureUs)
    }

    private fun store(data: ByteBuffer, info: MediaCodec.BufferInfo, video: Boolean) {
        val p = part ?: return
        val track = if (video) p.video else p.audio
        if (track < 0) return
        val t = info.presentationTimeUs - p.startUs
        if (t < 0) return
        // The file format needs times that only go up.
        val last = if (video) p.lastVideoUs else p.lastAudioUs
        val time = if (t <= last) last + 1 else t
        if (video) { p.lastVideoUs = time; p.frames++ } else p.lastAudioUs = time
        val i = MediaCodec.BufferInfo().apply { set(info.offset, info.size, time, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) }
        p.muxer.writeSampleData(track, data, i)
        p.bytes += info.size
        totalBytes += info.size
    }

    private fun openPart(startUs: Long): Part {
        number++
        val name = if (number == 1) "$baseName.mp4" else "${baseName}_part$number.mp4"
        var pfd: ParcelFileDescriptor? = null
        var uri: Uri? = null
        var file: File? = null
        val muxer: MediaMuxer
        if (privateFolder != null) {
            privateFolder.mkdirs()
            file = File(privateFolder, name)
            muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } else {
            val v = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/Halflight")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            uri = checkNotNull(context.contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v)) { "The gallery wouldn't make a new video" }
            pfd = checkNotNull(context.contentResolver.openFileDescriptor(uri, "rw")) { "The new video couldn't be opened" }
            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        }
        val p = Part(muxer, pfd, uri, file, name)
        p.startUs = startUs
        muxer.setOrientationHint(turn)
        p.video = muxer.addTrack(videoFormat!!)
        if (wantsSound && !soundLost) audioFormat?.let { p.audio = muxer.addTrack(it) }
        muxer.start()
        return p
    }

    private fun closePart(p: Part) {
        val ok = p.frames > 0 && runCatching { p.muxer.stop() }.onFailure { Log.e(TAG, "closing the file", it) }.isSuccess
        runCatching { p.muxer.release() }
        runCatching { p.pfd?.close() }
        if (ok) {
            p.uri?.let { u ->
                runCatching { context.contentResolver.update(u, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null) }
            }
            clips += Clip(p.uri, p.file, p.name, p.bytes, p.frames)
        } else {
            p.uri?.let { u -> runCatching { context.contentResolver.delete(u, null, null) } }
            p.file?.delete()
        }
    }

    @Synchronized
    fun close(): List<Clip> {
        if (closed) return clips
        closed = true
        waiting.clear()
        letSoundThrough(pictureUs + 40_000)
        heldSound.clear()
        part?.let { closePart(it) }
        part = null
        return clips
    }

    companion object {
        private const val TAG = "HalflightFile"
        private const val SPLIT_BYTES = 3_800_000_000L
    }
}
