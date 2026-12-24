package io.github.wheezyturbo.halflight.core

/**
 * Notices a camera that keeps skipping pictures in a mode it should manage. One bad second can be
 * anything, so it takes two bad stretches in a row.
 */
class SkipWatch(private val stretch: Int = 60, private val limit: Double = 0.03) {
    private var seen = 0
    private var skipped = 0
    private var badRuns = 0

    /** Share of pictures skipped in the last full stretch, or -1 before there is one. */
    var share = -1.0
        private set

    fun reset() { seen = 0; skipped = 0; badRuns = 0; share = -1.0 }

    /** Call for each picture with how many were missing before it. True when the mode is too much. */
    fun picture(missing: Int): Boolean {
        seen++
        skipped += missing
        if (seen < stretch) return false
        share = skipped.toDouble() / (seen + skipped)
        badRuns = if (share > limit) badRuns + 1 else 0
        seen = 0
        skipped = 0
        return badRuns >= 2
    }
}
