package io.github.wheezyturbo.halflight.core

import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

object Exposure {
    const val SECOND = 1_000_000_000L

    fun angleToNs(angle: Double, fps: Int): Long = (SECOND * angle / 360.0 / fps).roundToLong()
    fun nsToAngle(ns: Long, fps: Int): Double = ns * 360.0 * fps / SECOND

    /**
     * Shutter speeds to offer at this frame rate, slowest first. Whole fractions of a second, with
     * the ones that don't flicker under local mains lights always among them.
     */
    fun shutterStops(fps: Int, mainsHz: Int, minNs: Long, maxNs: Long): List<Long> {
        val fractions = sortedSetOf(
            24, 25, 30, 48, 50, 60, 80, 96, 100, 120, 160, 200, 240, 320, 400, 500, 640, 800, 1000,
            1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, fps, fps * 2, fps * 4, mainsHz, mainsHz * 2,
        )
        val longest = minOf(SECOND / fps, maxNs)
        val list = fractions.map { SECOND / it }.filter { it in minNs..longest }.sortedDescending()
        return list.ifEmpty { listOf(longest.coerceAtLeast(minNs)) }
    }

    /** Lamps pulse twice per mains cycle, so exposures that last whole pulses don't band. */
    fun isFlickerSafe(ns: Long, mainsHz: Int): Boolean {
        val pulse = SECOND.toDouble() / (mainsHz * 2)
        val k = ns / pulse
        return k > 0.97 && abs(k - k.roundToInt()) < 0.03
    }

    /**
     * The natural-motion shutter: half the frame time, moved to the nearest length that doesn't
     * flicker when one is close. At 24 frames in a 50 Hz country that is 1/50.
     */
    fun naturalShutter(fps: Int, mainsHz: Int): Long {
        val half = SECOND / (fps * 2)
        val pulse = SECOND.toDouble() / (mainsHz * 2)
        val k = (half / pulse).roundToInt()
        if (k >= 1) {
            val safe = (k * pulse).roundToLong()
            if (safe <= SECOND / fps && abs(log2(safe.toDouble() / half)) < 0.3) return safe
        }
        return half
    }

    fun isoStops(min: Int, max: Int): List<Int> {
        val nice = listOf(
            25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600,
            2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 20000, 25600,
        ).filter { it in min..max }
        val out = nice.toMutableList()
        if (out.isEmpty() || out.first() != min) out.add(0, min)
        if (out.last() != max) out.add(max)
        return out
    }

    fun shutterLabel(ns: Long): String {
        if (ns <= 0) return "?"
        val d = SECOND.toDouble() / ns
        return if (d >= 1.0) "1/${d.roundToInt()}" else "%.1fs".format(java.util.Locale.ROOT, 1 / d)
    }

    fun angleLabel(ns: Long, fps: Int): String {
        val a = nsToAngle(ns, fps)
        return if (a >= 100) "${a.roundToInt()}°" else if (a >= 10) "%.0f°".format(java.util.Locale.ROOT, a)
        else "%.1f°".format(java.util.Locale.ROOT, a)
    }

    /** The neutral density filter that would take this many stops of light away, as shops name it. */
    fun ndFor(stops: Double): Int {
        val names = intArrayOf(2, 4, 8, 16, 32, 64, 128, 256, 1000)
        return names.minByOrNull { abs(log2(it.toDouble()) - stops) } ?: 2
    }
}

/**
 * Auto exposure that keeps the shutter where a filmmaker wants it and moves ISO first. The camera's
 * own auto exposure changes the shutter freely, and that is what makes phone video look jittery.
 *
 * It knows which ISO and shutter each measured frame was shot with, so it works out the right answer
 * directly and only has to ease towards it.
 */
class AutoExposure {
    data class Limits(
        val minIso: Int,
        val maxIso: Int,
        val minShutter: Long,
        /** If true, a scene too bright for the lowest ISO is saved by a faster shutter. */
        val fastShutterAllowed: Boolean,
    )

    data class Setting(val iso: Int, val shutter: Long, val overBy: Double)

    private var current = Double.NaN

    fun reset() { current = Double.NaN }

    /**
     * @param measured mean scene light of the frame, on the HalfLog scale
     * @param clipped share of the frame at sensor clip, 0 to 1
     * @param frameExposure ISO times shutter for the measured frame
     * @param baseShutter the shutter the user wants
     */
    fun next(
        measured: Double, clipped: Double, frameExposure: Double, evComp: Double,
        baseShutter: Long, limits: Limits, speed: Double = 0.18,
    ): Setting {
        val guard = if (clipped > 0.03) -minOf(1.2, log2(1 + (clipped - 0.03) * 12)) else 0.0
        val target = HalfLog.MID_GREY * 0.9 * 2.0.pow(evComp + guard)
        val want = log2(frameExposure * target / measured.coerceIn(0.0008, HalfLog.CLIP))
        val from = if (current.isNaN()) want else current
        val gap = want - from
        val step = when {
            current.isNaN() -> 0.0
            abs(gap) < 0.06 -> 0.0
            abs(gap) > 2.5 -> gap * 0.5
            else -> gap * speed
        }
        current = from + step
        return split(current, want, baseShutter, limits)
    }

    private fun split(ev: Double, want: Double, baseShutter: Long, l: Limits): Setting {
        val total = 2.0.pow(ev)
        val iso = total / baseShutter
        return when {
            iso >= l.minIso -> Setting(iso.roundToInt().coerceAtMost(l.maxIso), baseShutter, 0.0)
                .also { if (iso > l.maxIso) current = log2(l.maxIso.toDouble() * baseShutter) }
            l.fastShutterAllowed -> {
                val s = (total / l.minIso).roundToLong().coerceIn(minOf(l.minShutter, baseShutter), baseShutter)
                Setting(l.minIso, s, log2(baseShutter.toDouble() / s))
            }
            else -> {
                current = log2(l.minIso.toDouble() * baseShutter)
                Setting(l.minIso, baseShutter, (current - want).coerceAtLeast(0.0))
            }
        }
    }
}
