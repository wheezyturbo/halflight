package io.github.wheezyturbo.halflight.core

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.pow

/** What the phone maker measured about one sensor's colour, under two lamps. Matrices are row by row. */
class SensorColor(
    val illuminant1: Double, val illuminant2: Double,
    val color1: DoubleArray, val color2: DoubleArray,
    val forward1: DoubleArray, val forward2: DoubleArray,
    val calibration1: DoubleArray = IDENTITY, val calibration2: DoubleArray = IDENTITY,
) {
    /** False when the phone reports empty matrices, which some do. */
    val usable: Boolean
        get() = listOf(color1, color2, forward1, forward2).all { m -> m.size == 9 && m.any { abs(it) > 1e-3 } && m.all { it.isFinite() } }

    companion object {
        val IDENTITY = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)

        /** A middle-of-the-road phone sensor, for cameras that report nothing. */
        val GENERIC = SensorColor(
            2856.0, 6504.0,
            doubleArrayOf(1.10, -0.35, -0.05, -0.45, 1.30, 0.17, -0.08, 0.22, 0.55),
            doubleArrayOf(0.85, -0.22, -0.10, -0.47, 1.28, 0.21, -0.12, 0.24, 0.56),
            doubleArrayOf(0.66, 0.23, 0.07, 0.27, 0.82, -0.09, 0.03, -0.20, 0.99),
            doubleArrayOf(0.65, 0.16, 0.15, 0.27, 0.78, -0.05, 0.02, -0.12, 0.92),
        )
    }
}

/** Turns a colour temperature and tint into the numbers the camera needs. */
object WhiteBalance {
    /** gains are red, green, green, blue. matrix is row by row and keeps grey grey. */
    class Result(val gains: FloatArray, val matrix: DoubleArray)

    const val MIN_K = 2000
    const val MAX_K = 10000

    fun compute(kelvin: Int, tint: Int, sensor: SensorColor): Result {
        val s = if (sensor.usable) sensor else SensorColor.GENERIC
        val k = kelvin.coerceIn(MIN_K, MAX_K).toDouble()
        val white = whiteXyz(k, tint)
        val t = blend(k, s)
        val cm = mix(s.color1, s.color2, t)
        val cc = mix(s.calibration1, s.calibration2, t)
        val n = mul(mul3(cc, cm), white)
        for (i in 0..2) n[i] = n[i].coerceAtLeast(0.02)
        val g = doubleArrayOf(1 / n[0], 1 / n[1], 1 / n[2])
        val low = g.min()
        val gains = floatArrayOf((g[0] / low).toFloat(), (g[1] / low).toFloat(), (g[1] / low).toFloat(), (g[2] / low).toFloat())
        val m = mul3(XYZ50_TO_709, mix(s.forward1, s.forward2, t))
        // Make every row add up to one, so a balanced grey stays exactly grey.
        for (r in 0..2) {
            val sum = m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2]
            if (abs(sum) > 0.1) for (c in 0..2) m[r * 3 + c] /= sum
        }
        return Result(gains, m)
    }

    /**
     * For cameras that keep their colour measurements to themselves. Starts from what the camera's own
     * auto balance chose for a scene and moves from there, so at that temperature nothing changes.
     */
    fun from(anchor: Anchor, kelvin: Int, tint: Int): Result {
        val here = compute(kelvin, tint, SensorColor.GENERIC).gains
        val there = compute(anchor.kelvin, 0, SensorColor.GENERIC).gains
        val g = FloatArray(4) { anchor.gains[it] * here[it] / there[it] }
        val low = g.min().coerceAtLeast(0.01f)
        for (i in g.indices) g[i] = g[i] / low
        return Result(g, anchor.matrix)
    }

    /** What auto balance did: its gains, its colour matrix, and the temperature those gains suggest. */
    class Anchor(val gains: FloatArray, val matrix: DoubleArray, val kelvin: Int)

    /** The colour temperature the camera's own auto balance has landed on, from its gains. */
    fun estimate(redOverGreen: Double, blueOverGreen: Double, sensor: SensorColor): Int {
        val want = redOverGreen / blueOverGreen
        var lo = MIN_K
        var hi = MAX_K
        // Red gain over blue gain grows steadily with colour temperature.
        repeat(16) {
            val mid = (lo + hi) / 2
            val g = compute(mid, 0, sensor).gains
            if (g[0] / g[3] < want) lo = mid else hi = mid
        }
        return ((lo + hi) / 2 + 25) / 50 * 50
    }

    private fun blend(k: Double, s: SensorColor): Double {
        val a = 1 / s.illuminant1
        val b = 1 / s.illuminant2
        return if (abs(a - b) < 1e-9) 0.0 else ((1 / k - a) / (b - a)).coerceIn(0.0, 1.0)
    }

    /** White of the given temperature as XYZ with Y = 1. Tint moves it towards green or magenta. */
    internal fun whiteXyz(k: Double, tint: Int): DoubleArray {
        var (x, y) = locus(k)
        if (tint != 0) {
            // Step across the curve of whites in the 1960 uv diagram, where equal steps look equal.
            val (u, v) = toUv(x, y)
            val (x2, y2) = locus(k * 1.01)
            val (u2, v2) = toUv(x2, y2)
            val len = hypot(u2 - u, v2 - v)
            val d = tint * 0.0003
            val nu = u + d * (v2 - v) / len
            val nv = v - d * (u2 - u) / len
            val den = 2 * nu - 8 * nv + 4
            x = 3 * nu / den
            y = 2 * nv / den
        }
        return doubleArrayOf(x / y, 1.0, (1 - x - y) / y)
    }

    private fun toUv(x: Double, y: Double): Pair<Double, Double> {
        val d = -2 * x + 12 * y + 3
        return 4 * x / d to 6 * y / d
    }

    /** Lamps below 4000 K, daylight above 5000 K, and a blend between the two. */
    private fun locus(k: Double): Pair<Double, Double> {
        if (k <= 4000) return planck(k)
        val (dx, dy) = daylight(k)
        if (k >= 5000) return dx to dy
        val (px, py) = planck(k)
        val t = (k - 4000) / 1000
        return px + (dx - px) * t to py + (dy - py) * t
    }

    private fun daylight(k: Double): Pair<Double, Double> {
        val x = if (k <= 7000) -4.6070e9 / k.pow(3) + 2.9678e6 / k.pow(2) + 0.09911e3 / k + 0.244063
        else -2.0064e9 / k.pow(3) + 1.9018e6 / k.pow(2) + 0.24748e3 / k + 0.237040
        return x to -3.0 * x * x + 2.87 * x - 0.275
    }

    private fun planck(k: Double): Pair<Double, Double> {
        val x = if (k <= 4000) -0.2661239e9 / k.pow(3) - 0.2343589e6 / k.pow(2) + 0.8776956e3 / k + 0.179910
        else -3.0258469e9 / k.pow(3) + 2.1070379e6 / k.pow(2) + 0.2226347e3 / k + 0.240390
        val y = when {
            k <= 2222 -> -1.1063814 * x.pow(3) - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            k <= 4000 -> -0.9549476 * x.pow(3) - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x.pow(3) - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }
        return x to y
    }

    private val XYZ50_TO_709 = doubleArrayOf(
        3.1338561, -1.6168667, -0.4906146,
        -0.9787684, 1.9161415, 0.0334540,
        0.0719453, -0.2289914, 1.4052427,
    )

    private fun mix(a: DoubleArray, b: DoubleArray, t: Double) = DoubleArray(9) { a[it] + (b[it] - a[it]) * t }

    private fun mul(m: DoubleArray, v: DoubleArray) =
        DoubleArray(3) { m[it * 3] * v[0] + m[it * 3 + 1] * v[1] + m[it * 3 + 2] * v[2] }

    private fun mul3(a: DoubleArray, b: DoubleArray) = DoubleArray(9) {
        val r = it / 3
        val c = it % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

}
