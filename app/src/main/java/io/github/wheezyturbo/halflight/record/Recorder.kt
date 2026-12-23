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
    // The first few frames only get the phone up to speed. The clip starts at this frame.
    @Volatile private var base = 0L
    private val late = java.util.concurrent.CopyOnWriteArrayList<Pair<Long, Long>>()
    private var firstNs = 0L
    private var calm = 0
    private var ready = false

    val frames: Long get() = if (spec.direct) video.directFrames else if (video.started) (paced - base).coerceAtLeast(0) else 0
    val dropped: Long get() = if (spec.direct) video.directMissing else if (!video.started) 0L else late.sumOf { if (it.first >= base) it.second else 0L }

    /** How many frames went by before the clip started. */
    val runUp: Long get() = base

    /** Where the camera should write when it feeds the encoder itself. */
    val surface: android.view.Surface get() = video.surface

    /** Which frames were late, as frame number and how many went missing before it. */
    val lateAt: List<String> get() = late.filter { it.first >= base }.take(12).map { "${it.first - base}:${it.second}" }
    val bytes: Long get() = writer.totalBytes
    val encoderName: String = video.name

    init {
        try {
            val heard = sound?.beginTake(writer, bootClock) ?: false
            if (sound != null && !heard) writer.giveUpOnSound()
            video.onStart = { us ->
                base = Math.round(us * spec.playbackFps / 1e6)
                sound?.setZero(firstNs + base * 1_000_000_000L / spec.fps)
            }
            if (!spec.direct) renderer.startFile(video.surface, spec.size, spec.tenBit, lut, this)
        } catch (e: Exception) {
            sound?.endTake()
            video.finish()
            writer.close()
            throw e
        }
    }

    override fun accept(timestampNs: Long): Int {
        if (paced == 0L) firstNs = timestampNs
        val n = pacer.accept(timestampNs)
        paced = pacer.frames
        if (pacer.dropped > pacedDropped) late += (pacer.frames - 1) to (pacer.dropped - pacedDropped)
        pacedDropped = pacer.dropped
        return n
    }

    override fun drew(ns: Long) {
        if (ready) return
        val frame = 1_000_000_000L / spec.fps
        calm = if (ns < frame * 9 / 10) calm + 1 else 0
        // A phone that never settles still gets its clip, a second in.
        if (calm >= 4 || paced >= spec.fps) {
            ready = true
            // Any of the calm frames may be the one that comes out as a full picture.
            video.keepFrom(pacer.ptsNs(minOf(2, (paced - 1).toInt())) / 1000)
        }
    }

    override fun ptsNs(back: Int): Long = pacer.ptsNs(back)

    /** Blocks until the file is safe. Call it off the main thread. */
    fun stop(): List<Clip> {
        if (!spec.direct) runCatching { renderer.stopFile() }
        // A take shorter than the run-up keeps what it has.
        if (!video.started && paced > 0) video.keepEverything()
        sound?.endTake()
        video.finish()
        return writer.close()
    }
}
