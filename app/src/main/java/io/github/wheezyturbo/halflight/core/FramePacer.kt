package io.github.wheezyturbo.halflight.core

import kotlin.math.roundToLong

/**
 * Puts camera frames on an even grid, so the file has a truly constant frame rate and editors keep
 * picture and sound together. A missing frame is filled by repeating the last one, and counted.
 */
class FramePacer(private val captureFps: Int, private val playbackFps: Int = captureFps) {
    private var first = 0L
    private var lastIndex = -1L
    var dropped = 0L
        private set
    val frames: Long get() = lastIndex + 1

    /** How many times to write this frame. 0 skips it, 2 or more fills a gap before it. */
    fun accept(timestampNs: Long): Int {
        if (lastIndex < 0) {
            first = timestampNs
            lastIndex = 0
            return 1
        }
        val n = ((timestampNs - first).toDouble() * captureFps / Exposure.SECOND).roundToLong()
        if (n <= lastIndex) return 0
        val missing = n - lastIndex - 1
        dropped += missing
        lastIndex = n
        return (missing + 1).coerceAtMost(MAX_REPEAT + 1L).toInt()
    }

    /** File time of the [back]-th frame before the newest one. */
    fun ptsNs(back: Int = 0): Long = (lastIndex - back) * Exposure.SECOND / playbackFps

    companion object { const val MAX_REPEAT = 30 }
}

object Timecode {
    fun of(frames: Long, fps: Int): String {
        val s = frames / fps
        return "%02d:%02d:%02d:%02d".format(java.util.Locale.ROOT, s / 3600, s / 60 % 60, s % 60, frames % fps)
    }
}
