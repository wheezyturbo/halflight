package io.github.wheezyturbo.halflight.core

import kotlin.math.max
import kotlin.math.pow

/**
 * A finished look, described by a few numbers and turned into a 3D LUT that takes HalfLog in and
 * gives a normal Rec.709 picture out. All looks here were made for this app.
 */
data class Look(
    val id: String,
    val name: String,
    val blurb: String,
    val exposure: Double = 0.0,
    val contrast: Double = 1.18,
    val saturation: Double = 1.0,
    val lift: Double = 0.0,
    val shadowTint: Rgb = Rgb(1.0, 1.0, 1.0),
    val highlightTint: Rgb = Rgb(1.0, 1.0, 1.0),
    val balance: Rgb = Rgb(1.0, 1.0, 1.0),
    val skinWarmth: Double = 0.0,
    val whitePoint: Double = 1.0,
) {
    data class Rgb(val r: Double, val g: Double, val b: Double)

    /** One HalfLog colour in, one display colour out, both 0 to 1. */
    fun apply(r: Double, g: Double, b: Double, out: DoubleArray) {
        val gain = 2.0.pow(exposure)
        var lr = max(HalfLog.decode(r), 0.0) * gain * balance.r
        var lg = max(HalfLog.decode(g), 0.0) * gain * balance.g
        var lb = max(HalfLog.decode(b), 0.0) * gain * balance.b

        // Saturation around luminance, easing off in the brightest parts so lights go to white.
        val y = LR * lr + LG * lg + LB * lb
        val hot = smooth(1.2, HalfLog.CLIP, y)
        val sat = saturation * (1.0 - 0.75 * hot)
        lr = max(y + (lr - y) * sat, 0.0)
        lg = max(y + (lg - y) * sat, 0.0)
        lb = max(y + (lb - y) * sat, 0.0)

        // Split tone: tint shadows and highlights by brightness, leaving middle grey alone.
        val sh = 1.0 - smooth(0.0, 0.16, y)
        val hi = smooth(0.22, 1.4, y)
        lr *= mix(1.0, shadowTint.r, sh) * mix(1.0, highlightTint.r, hi)
        lg *= mix(1.0, shadowTint.g, sh) * mix(1.0, highlightTint.g, hi)
        lb *= mix(1.0, shadowTint.b, sh) * mix(1.0, highlightTint.b, hi)

        // A little warmth only where a colour already looks like skin (red over green over blue).
        if (skinWarmth != 0.0) {
            val m = max(lr, max(lg, lb))
            if (m > 1e-6 && lr > lg && lg > lb) {
                val w = skinWarmth * ((lr - lb) / m).coerceIn(0.0, 1.0)
                lr *= 1.0 + 0.10 * w
                lb *= 1.0 - 0.12 * w
            }
        }

        out[0] = finish(lr)
        out[1] = finish(lg)
        out[2] = finish(lb)
    }

    private fun finish(x: Double): Double {
        val t = tone(x) * whitePoint
        val v = t.coerceIn(0.0, 1.0).pow(1.0 / 2.4)
        return (lift + v * (1.0 - lift)).coerceIn(0.0, 1.0)
    }

    // Tone curve with a set contrast that keeps middle grey in place and brings CLIP to white.
    // Form from Timothy Lottes, "Advanced Techniques and Optimization of HDR Color Pipelines".
    private val ta = contrast
    private val td = 0.977
    private val hm = HalfLog.CLIP.pow(ta)
    private val mi = HalfLog.MID_GREY.pow(ta)
    private val den = (hm.pow(td) - mi.pow(td)) * HalfLog.MID_GREY
    private val tb = (-mi + hm * HalfLog.MID_GREY) / den
    private val tc = (hm.pow(td) * mi - hm * mi.pow(td) * HalfLog.MID_GREY) / den

    internal fun tone(x: Double): Double {
        val z = x.coerceIn(0.0, HalfLog.CLIP).pow(ta)
        return z / (z.pow(td) * tb + tc)
    }

    fun toLut(size: Int = 33): CubeLut {
        val data = FloatArray(size * size * size * 3)
        val o = DoubleArray(3)
        var i = 0
        for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
            apply(r / (size - 1.0), g / (size - 1.0), b / (size - 1.0), o)
            data[i++] = o[0].toFloat()
            data[i++] = o[1].toFloat()
            data[i++] = o[2].toFloat()
        }
        return CubeLut("Halflight $name (HalfLog to Rec.709)", size, data)
    }

    companion object {
        private const val LR = 0.2126
        private const val LG = 0.7152
        private const val LB = 0.0722

        private fun mix(a: Double, b: Double, t: Double) = a + (b - a) * t
        private fun smooth(e0: Double, e1: Double, x: Double): Double {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0.0, 1.0)
            return t * t * (3 - 2 * t)
        }

        val all = listOf(
            Look("clean", "Clean", "True to life. The safe choice."),
            Look(
                "amber", "Amber Hour", "Warm light, cooler shadows. Good near sunset.",
                contrast = 1.24, saturation = 1.06,
                shadowTint = Rgb(0.88, 0.99, 1.10), highlightTint = Rgb(1.07, 1.0, 0.86),
                balance = Rgb(1.03, 1.0, 0.95), skinWarmth = 0.5,
            ),
            Look(
                "blue", "Blue Hour", "Cool and quiet. Good for dusk and rain.",
                contrast = 1.20, saturation = 0.88,
                shadowTint = Rgb(0.82, 0.97, 1.20), highlightTint = Rgb(0.97, 1.0, 1.04),
                balance = Rgb(0.95, 1.0, 1.07),
            ),
            Look(
                "faded", "Faded Print", "Soft blacks and gentle colour, like an old photo.",
                contrast = 1.08, saturation = 0.80, lift = 0.075,
                shadowTint = Rgb(0.98, 1.02, 0.98), highlightTint = Rgb(1.04, 1.01, 0.92),
                whitePoint = 0.93,
            ),
            Look(
                "neon", "Night Market", "Deep blacks, rich colour. Good for street lights.",
                contrast = 1.38, saturation = 1.22,
                shadowTint = Rgb(0.90, 0.96, 1.16), highlightTint = Rgb(1.04, 0.99, 0.98),
            ),
            Look("silver", "Silver", "Black and white with strong contrast.", contrast = 1.34, saturation = 0.0),
        )

        fun byId(id: String?): Look? = all.firstOrNull { it.id == id }
    }
}
