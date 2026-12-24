package io.github.wheezyturbo.halflight.core

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

/**
 * HalfLog, Halflight's own log curve.
 *
 *     y = C * log2(x + K) + D
 *
 * x is scene light on a scale where 0.18 is middle grey and 1.0 is a white wall in the same light.
 * The sensor clips at [CLIP], two stops above that white, so highlights roll off where an ordinary
 * phone picture would already be pure white. The primaries are Rec.709.
 *
 * black 0.092, middle grey 0.402, white 0.687, sensor clip 0.935
 */
object HalfLog {
    const val K = 0.0405
    const val C = 0.127
    const val D = 0.6795

    /** Scene value at which the sensor is full. */
    const val CLIP = 4.0
    const val MID_GREY = 0.18

    private val LN2 = ln(2.0)

    fun encode(x: Double): Double = C * ln(max(x, 0.0) + K) / LN2 + D

    fun decode(y: Double): Double = 2.0.pow((y - D) / C) - K

    /**
     * Points for the camera's own tone curve, as in, out, in, out. The camera feeds it values from 0
     * to 1, where 1 is sensor clip.
     *
     * The points are evenly spaced on the way in. Packing them into the shadows would follow the curve
     * more closely, and Android allows it, but the Poco F6 reads any list as if it were evenly spaced.
     * It turned such a list into a straight line, which left every log clip dark with crushed shadows.
     */
    fun tonemapPoints(maxPoints: Int): FloatArray {
        val n = maxPoints.coerceIn(2, 128)
        val out = FloatArray(n * 2)
        for (i in 0 until n) {
            val x = i.toDouble() / (n - 1)
            out[i * 2] = x.toFloat()
            out[i * 2 + 1] = encode(x * CLIP).toFloat()
        }
        return out
    }

    /** Stops above or below middle grey for a HalfLog value. */
    fun stops(y: Double): Double = ln(max(decode(y), 1e-6) / MID_GREY) / LN2

    /** The same maths for the graphics chip. */
    const val GLSL = """
vec3 halflogEncode(vec3 x) { return 0.127 * log2(max(x, vec3(0.0)) + 0.0405) + 0.6795; }
vec3 halflogDecode(vec3 y) { return exp2((y - 0.6795) / 0.127) - 0.0405; }
"""
}
