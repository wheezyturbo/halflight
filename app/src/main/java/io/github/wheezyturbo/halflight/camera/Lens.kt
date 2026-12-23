package io.github.wheezyturbo.halflight.camera

import android.graphics.Rect
import android.util.Size
import io.github.wheezyturbo.halflight.core.SensorColor
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Where the picture comes from. */
enum class Source(val label: String) {
    /** The camera applies HalfLog itself, before it cuts the picture down to 8 bits. */
    LOG("Log in camera"),

    /** The camera gives a 10-bit HLG picture, turned into HalfLog afterwards. */
    HLG10("10-bit HLG"),

    /** Straight from the sensor. Halflight builds the colour picture itself. */
    RAW("Sensor direct"),

    /** The phone's normal picture, for cameras that allow nothing else. */
    PLAIN("Phone picture"),
}

/** Everything one camera says it can do, read from the phone rather than assumed. */
class Lens(
    val id: String,
    /** Set when this lens can only be reached through a group of cameras. */
    val physicalId: String?,
    val listed: Boolean,
    val front: Boolean,
    val focalMm: Float,
    val eqFocalMm: Float,
    val aperture: Float,
    val hardwareLevel: Int,
    val capabilities: Set<Int>,
    val isoMin: Int,
    val isoMax: Int,
    val analogIsoMax: Int,
    val shutterMin: Long,
    val shutterMax: Long,
    val maxFrameDuration: Long,
    val sizes: List<Size>,
    val minDurations: Map<Size, Long>,
    val rawSizes: List<RawSize>,
    val highSpeed: List<HighSpeed>,
    val fpsRanges: List<IntRange>,
    val tonemapModes: Set<Int>,
    val tonemapPoints: Int,
    val oisModes: Set<Int>,
    val eisModes: Set<Int>,
    val nrModes: Set<Int>,
    val edgeModes: Set<Int>,
    val afModes: Set<Int>,
    val awbModes: Set<Int>,
    val afRegions: Int,
    val hlg10: Boolean,
    val dynamicRangeNames: List<String>,
    val hlgNeedsRecordingOnly: Boolean,
    val minFocusDiopters: Float,
    val hyperfocalDiopters: Float,
    val focusCalibrated: Boolean,
    val sensorColor: SensorColor,
    val realtimeClock: Boolean,
    val activeArray: Rect,
    val sensorOrientation: Int,
    val zoomMin: Float,
    val zoomMax: Float,
    val hasFlash: Boolean,
    val whiteLevel: Int,
    val blackLevel: IntArray,
    val cfa: Int,
    val colourKeys: String = "",
    /** The most the camera's own processing will brighten a picture, where 100 is none. */
    val boostMax: Int = 100,
) {
    class RawSize(val format: Int, val size: Size, val minDuration: Long, val stall: Long)
    class HighSpeed(val size: Size, val fps: Int)

    val key: String get() = if (physicalId == null) id else "$id/$physicalId"

    val manualSensor: Boolean get() = CAP_MANUAL_SENSOR in capabilities && isoMax > isoMin && shutterMax > shutterMin
    val logInCamera: Boolean get() = tonemapModes.contains(TONEMAP_CURVE) && tonemapPoints >= 16
    val manualColor: Boolean get() = CAP_MANUAL_POST in capabilities
    /**
     * The closest focus, in diopters. Some phones list 0 for a lens that plainly focuses, because it
     * offers autofocus. For those this is a guess, and the app checks that the lens really moves.
     */
    val focusReach: Float get() = if (minFocusDiopters > 0f) minFocusDiopters else if (focusUnlisted) 10f else 0f
    val focusUnlisted: Boolean get() = minFocusDiopters <= 0f && AF_AUTO in afModes && AF_OFF in afModes
    val manualFocus: Boolean get() = focusReach > 0f && AF_OFF in afModes

    /** The camera picture that best feeds this output size, or null if there is none. */
    fun streamFor(out: Size): Size? {
        val exact = sizes.firstOrNull { it == out }
        if (exact != null) return exact
        val want = out.width.toDouble() / out.height
        return sizes.filter { it.width >= out.width && it.height >= out.height && abs(it.width.toDouble() / it.height - want) < 0.02 }
            .minByOrNull { it.width.toLong() * it.height }
    }

    fun rawFor(out: Size): RawSize? {
        return rawSizes.filter { it.size.width >= out.width && it.size.height >= out.height && it.size.width <= 4400 }
            .minWithOrNull(compareBy<RawSize>({ !joinsPixels(it, out) && out.width <= 1920 }, { it.stall > 0 }, { it.minDuration }, { it.format != FORMAT_RAW16 }))
    }

    fun highSpeedFor(out: Size, fps: Int): Boolean = highSpeed.any { it.size == out && it.fps >= fps }

    /** What the camera promises at this size. Phones often manage more than they list. */
    fun listsFps(out: Size, fps: Int): Boolean {
        val s = streamFor(out) ?: return false
        val d = minDurations[s] ?: 0L
        val sizeOk = d == 0L || d <= 1_000_000_000L / fps * 101 / 100
        return sizeOk && fpsRanges.any { it.last >= fps }
    }

    /** Short name on the lens button: how wide it is next to the main camera. */
    fun label(main: Lens?): String {
        if (front) return "Front"
        if (main == null || main.eqFocalMm <= 0f || eqFocalMm <= 0f) return "1×"
        val r = eqFocalMm / main.eqFocalMm
        val rounded = if (r < 1f) (r * 10).roundToInt() / 10f else (r * 2).roundToInt() / 2f
        return (if (rounded % 1f == 0f) "%.0f×" else "%.1f×").format(java.util.Locale.ROOT, rounded)
    }

    companion object {
        /** True when each output pixel can be made from its own two by two block of sensor pixels. */
        fun joinsPixels(r: RawSize, out: Size) = r.size.width >= out.width * 2 && r.size.height >= out.height * 2

        const val TONEMAP_CURVE = 0
        const val AF_OFF = 0
        const val AF_AUTO = 1
        const val CAP_MANUAL_SENSOR = 1
        const val CAP_MANUAL_POST = 2
        const val CAP_RAW = 3
        const val FORMAT_RAW16 = 32
        const val FORMAT_RAW10 = 37

        fun eqFocal(focal: Float, w: Float, h: Float): Float {
            val diag = hypot(w, h)
            return if (diag > 0f) focal * 43.27f / diag else 0f
        }
    }
}
