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
    @Volatile var frames = 0L
        private set
    @Volatile var dropped = 0L
        private set
    val bytes: Long get() = writer.totalBytes
    val encoderName: String = video.name

    init {
        try {
            val heard = sound?.beginTake(writer, bootClock) ?: false
            if (sound != null && !heard) writer.giveUpOnSound()
            renderer.startFile(video.surface, spec.size, spec.tenBit, lut, this)
        } catch (e: Exception) {
            sound?.endTake()
            video.finish()
            writer.close()
            throw e
        }
    }

    override fun accept(timestampNs: Long): Int {
        if (frames == 0L) sound?.setZero(timestampNs)
        val n = pacer.accept(timestampNs)
        frames = pacer.frames
        dropped = pacer.dropped
        return n
    }

    override fun ptsNs(back: Int): Long = pacer.ptsNs(back)

    /** Blocks until the file is safe. Call it off the main thread. */
    fun stop(): List<Clip> {
        runCatching { renderer.stopFile() }
        sound?.endTake()
        video.finish()
        return writer.close()
    }
}
