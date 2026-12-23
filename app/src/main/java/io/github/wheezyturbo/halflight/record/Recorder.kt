package io.github.wheezyturbo.halflight.record

import io.github.wheezyturbo.halflight.core.CubeLut
import io.github.wheezyturbo.halflight.core.FramePacer
import io.github.wheezyturbo.halflight.gl.FrameSink
import io.github.wheezyturbo.halflight.gl.Renderer

/** One take, from the first frame to the finished file. */
class Recorder(
    private val renderer: Renderer,
    private val sound: SoundInput?,
    private val writer: ClipWriter,
    val spec: VideoSpec,
    lut: CubeLut?,
    bootClock: Boolean,
    onError: (String) -> Unit,
) : FrameSink {
    private val pacer = FramePacer(spec.fps, spec.playbackFps)
    private val video = VideoEncoder(spec, writer, onError)
    @Volatile private var paced = 0L
    @Volatile private var pacedDropped = 0L
    val frames: Long get() = if (spec.direct) video.directFrames else paced
    val dropped: Long get() = if (spec.direct) video.directMissing else pacedDropped

    /** Where the camera should write when it feeds the encoder itself. */
    val surface: android.view.Surface get() = video.surface

    /** Which frames were late, as frame number and how many went missing before it. */
    val lateAt = java.util.concurrent.CopyOnWriteArrayList<String>()
    val bytes: Long get() = writer.totalBytes
    val encoderName: String = video.name

    init {
        try {
            val heard = sound?.beginTake(writer, bootClock) ?: false
            if (sound != null && !heard) writer.giveUpOnSound()
            if (!spec.direct) renderer.startFile(video.surface, spec.size, spec.tenBit, lut, this)
        } catch (e: Exception) {
            sound?.endTake()
            video.finish()
            writer.close()
            throw e
        }
    }

    override fun accept(timestampNs: Long): Int {
        if (paced == 0L) sound?.setZero(timestampNs)
        val n = pacer.accept(timestampNs)
        paced = pacer.frames
        if (pacer.dropped > pacedDropped && lateAt.size < 12) lateAt += "${pacer.frames}:${pacer.dropped - pacedDropped}"
        pacedDropped = pacer.dropped
        return n
    }

    override fun ptsNs(back: Int): Long = pacer.ptsNs(back)

    /** Blocks until the file is safe. Call it off the main thread. */
    fun stop(): List<Clip> {
        if (!spec.direct) runCatching { renderer.stopFile() }
        sound?.endTake()
        video.finish()
        return writer.close()
    }
}
