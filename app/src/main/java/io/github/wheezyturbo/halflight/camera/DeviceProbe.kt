package io.github.wheezyturbo.halflight.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.os.Build
import android.util.Log
import android.util.Size
import io.github.wheezyturbo.halflight.core.SensorColor
import kotlin.math.abs

/** Asks the phone what its cameras and video encoders can do, and writes it up in plain text. */
class DeviceProbe(private val context: Context) {
    class Encoder(
        val name: String, val mime: String, val hardware: Boolean, val maxBitrate: Int,
        val tenBit: Boolean, val hdrEditing: Boolean, val modes: List<String>, val fps: Map<Size, Int>, val caps: MediaCodecInfo.VideoCapabilities?,
    )

    class Result(private val all: List<Lens>, val encoders: List<Encoder>, val notes: List<String>) {
        val lenses: List<Lens> = tidy(all)

        /** The normal back camera: the one closest to a phone's usual 24 to 26 mm view. */
        val main: Lens? = lenses.filter { !it.front && it.physicalId == null }.let { back ->
            back.firstOrNull { it.id == "0" } ?: back.minByOrNull { abs(it.eqFocalMm - 25f) }
        }

        /** The lenses again, leaving out ways in that turned out not to work. */
        fun without(dead: Set<String>): List<Lens> = if (dead.isEmpty()) lenses else tidy(all.filter { it.key !in dead })

        fun encoder(mime: String, tenBit: Boolean, size: Size? = null): Encoder? = encoders
            .filter { it.mime == mime && (!tenBit || it.tenBit) && (size == null || it.caps?.isSizeSupported(size.width, size.height) != false) }
            .sortedWith(compareBy({ !it.hardware }, { it.maxBitrate < 20_000_000 }, { it.name.length })).firstOrNull()
    }

    private val manager = context.getSystemService(CameraManager::class.java)

    fun run(): Result {
        val notes = mutableListOf<String>()
        val listed = try { manager.cameraIdList.toList() } catch (e: Exception) { notes += "Camera list failed: ${e.message}"; emptyList() }
        // Some makers leave working cameras off the list, the ultrawide more than any other.
        val hidden = (0..MAX_ID).map { it.toString() }.filter { it !in listed }
        val lenses = mutableListOf<Lens>()
        for (id in listed + hidden) {
            val c = try { manager.getCameraCharacteristics(id) } catch (e: Exception) { continue }
            try {
                val lens = read(id, null, id in listed, c) ?: continue
                lenses += lens
                if (id in listed) for (sub in c.physicalCameraIds) {
                    val pc = try { manager.getCameraCharacteristics(sub) } catch (e: Exception) { continue }
                    read(id, sub, true, pc)?.let { lenses += it }
                }
            } catch (e: Exception) {
                Log.w(TAG, "camera $id unreadable", e)
                notes += "Camera $id couldn't be read: ${e.message}"
            }
        }
        return Result(lenses, encoders(), notes)
    }

    private fun read(id: String, physical: String?, listed: Boolean, c: CameraCharacteristics): Lens? {
        val facing = c.get(CC.LENS_FACING) ?: return null
        val caps = c.get(CC.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
        // 0 is BACKWARD_COMPATIBLE. Without it a camera only gives depth or similar.
        if (0 !in caps) return null
        val map = c.get(CC.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty().sortedByDescending { it.width.toLong() * it.height }
        val focal = c.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
        val phys = c.get(CC.SENSOR_INFO_PHYSICAL_SIZE)
        val iso = c.get(CC.SENSOR_INFO_SENSITIVITY_RANGE)
        val exp = c.get(CC.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val active = c.get(CC.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 1, 1)
        val raw = mutableListOf<Lens.RawSize>()
        if (Lens.CAP_RAW in caps) for (f in intArrayOf(ImageFormat.RAW_SENSOR, ImageFormat.RAW10)) {
            for (s in map.getOutputSizes(f).orEmpty()) {
                raw += Lens.RawSize(f, s, runCatching { map.getOutputMinFrameDuration(f, s) }.getOrDefault(0L), runCatching { map.getOutputStallDuration(f, s) }.getOrDefault(0L))
            }
        }
        val fast = mutableListOf<Lens.HighSpeed>()
        if (HIGH_SPEED_CAP in caps) for (s in map.highSpeedVideoSizes.orEmpty()) {
            for (r in map.getHighSpeedVideoFpsRangesFor(s)) if (r.lower == r.upper) fast += Lens.HighSpeed(s, r.upper)
        }
        var hlg = false
        var hlgAlone = false
        val dr = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) c.get(CC.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)?.let { p ->
            for (v in p.supportedProfiles) dr += DR_NAMES[v] ?: "0x${v.toString(16)}"
            hlg = DynamicRangeProfiles.HLG10 in p.supportedProfiles
            if (hlg) hlgAlone = DynamicRangeProfiles.STANDARD !in p.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10) &&
                p.getProfileCaptureRequestConstraints(DynamicRangeProfiles.HLG10).isNotEmpty()
        }
        val black = c.get(CC.SENSOR_BLACK_LEVEL_PATTERN)
        val zoom = if (Build.VERSION.SDK_INT >= 30) c.get(CC.CONTROL_ZOOM_RATIO_RANGE) else null
        return Lens(
            id = id, physicalId = physical, listed = listed,
            front = facing == CC.LENS_FACING_FRONT,
            focalMm = focal,
            eqFocalMm = if (phys != null) Lens.eqFocal(focal, phys.width, phys.height) else 0f,
            aperture = c.get(CC.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f,
            hardwareLevel = c.get(CC.INFO_SUPPORTED_HARDWARE_LEVEL) ?: 2,
            capabilities = caps,
            isoMin = iso?.lower ?: 0, isoMax = iso?.upper ?: 0,
            analogIsoMax = c.get(CC.SENSOR_MAX_ANALOG_SENSITIVITY) ?: 0,
            shutterMin = exp?.lower ?: 0L, shutterMax = exp?.upper ?: 0L,
            maxFrameDuration = c.get(CC.SENSOR_INFO_MAX_FRAME_DURATION) ?: 0L,
            sizes = sizes,
            minDurations = sizes.associateWith { runCatching { map.getOutputMinFrameDuration(SurfaceTexture::class.java, it) }.getOrDefault(0L) },
            rawSizes = raw, highSpeed = fast,
            fpsRanges = c.get(CC.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES).orEmpty().map { it.lower..it.upper },
            tonemapModes = c.get(CC.TONEMAP_AVAILABLE_TONE_MAP_MODES)?.toSet() ?: emptySet(),
            tonemapPoints = c.get(CC.TONEMAP_MAX_CURVE_POINTS) ?: 0,
            oisModes = c.get(CC.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toSet() ?: emptySet(),
            eisModes = c.get(CC.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toSet() ?: emptySet(),
            nrModes = c.get(CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet() ?: emptySet(),
            edgeModes = c.get(CC.EDGE_AVAILABLE_EDGE_MODES)?.toSet() ?: emptySet(),
            afModes = c.get(CC.CONTROL_AF_AVAILABLE_MODES)?.toSet() ?: emptySet(),
            awbModes = c.get(CC.CONTROL_AWB_AVAILABLE_MODES)?.toSet() ?: emptySet(),
            afRegions = c.get(CC.CONTROL_MAX_REGIONS_AF) ?: 0,
            hlg10 = hlg, dynamicRangeNames = dr, hlgNeedsRecordingOnly = hlgAlone,
            minFocusDiopters = c.get(CC.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
            hyperfocalDiopters = c.get(CC.LENS_INFO_HYPERFOCAL_DISTANCE) ?: 0f,
            focusCalibrated = (c.get(CC.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) ?: 0) > 0,
            sensorColor = color(c),
            boostMax = c.get(CC.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)?.upper ?: 100,
            colourKeys = listOf("colour1" to CC.SENSOR_COLOR_TRANSFORM1, "colour2" to CC.SENSOR_COLOR_TRANSFORM2, "forward1" to CC.SENSOR_FORWARD_MATRIX1,
                "forward2" to CC.SENSOR_FORWARD_MATRIX2, "calibration1" to CC.SENSOR_CALIBRATION_TRANSFORM1).joinToString(" ") { (n, k) ->
                val m = runCatching { c.get(k) }.getOrNull()
                n + if (m == null) " none" else " " + (0..8).joinToString(",") { i -> "%.2f".format(java.util.Locale.ROOT, m.getElement(i % 3, i / 3).toDouble()) }
            },
            realtimeClock = c.get(CC.SENSOR_INFO_TIMESTAMP_SOURCE) == CC.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
            activeArray = active,
            sensorOrientation = c.get(CC.SENSOR_ORIENTATION) ?: 90,
            zoomMin = zoom?.lower ?: 1f,
            zoomMax = zoom?.upper ?: (c.get(CC.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f),
            hasFlash = c.get(CC.FLASH_INFO_AVAILABLE) == true,
            whiteLevel = c.get(CC.SENSOR_INFO_WHITE_LEVEL) ?: 1023,
            blackLevel = if (black != null) IntArray(4).also { black.copyTo(it, 0) } else IntArray(4) { 64 },
            cfa = c.get(CC.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0,
        )
    }

    private fun color(c: CameraCharacteristics): SensorColor {
        fun m(k: CC.Key<ColorSpaceTransform>): DoubleArray? = c.get(k)?.let { t ->
            DoubleArray(9) { i -> t.getElement(i % 3, i / 3).toDouble() }
        }
        val c1 = m(CC.SENSOR_COLOR_TRANSFORM1)
        val f1 = m(CC.SENSOR_FORWARD_MATRIX1)
        if (c1 == null || f1 == null) return SensorColor.GENERIC
        return SensorColor(
            kelvinOf(c.get(CC.SENSOR_REFERENCE_ILLUMINANT1)), kelvinOf(c.get(CC.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 21),
            c1, m(CC.SENSOR_COLOR_TRANSFORM2) ?: c1, f1, m(CC.SENSOR_FORWARD_MATRIX2) ?: f1,
            m(CC.SENSOR_CALIBRATION_TRANSFORM1) ?: SensorColor.IDENTITY, m(CC.SENSOR_CALIBRATION_TRANSFORM2) ?: SensorColor.IDENTITY,
        )
    }

    private fun kelvinOf(illuminant: Int?): Double = when (illuminant) {
        1, 4, 9 -> 5500.0
        2, 14 -> 4200.0
        3, 17 -> 2856.0
        10, 21 -> 6504.0
        11, 22 -> 7504.0
        12 -> 6430.0
        13, 23 -> 5003.0
        15 -> 3450.0
        18 -> 4874.0
        19 -> 6774.0
        20 -> 5503.0
        24 -> 3200.0
        else -> 6504.0
    }

    private fun encoders(): List<Encoder> {
        val out = mutableListOf<Encoder>()
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder) continue
            for (mime in info.supportedTypes) {
                if (mime != "video/avc" && mime != "video/hevc" && mime != "video/av01") continue
                try {
                    val caps = info.getCapabilitiesForType(mime)
                    val v = caps.videoCapabilities ?: continue
                    val profiles = caps.profileLevels.map { it.profile }.toSet()
                    val ten = when (mime) {
                        "video/hevc" -> CodecProfileLevel.HEVCProfileMain10 in profiles
                        "video/av01" -> CodecProfileLevel.AV1ProfileMain10 in profiles
                        else -> false
                    }
                    val e = caps.encoderCapabilities
                    val modes = buildList {
                        if (e?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true) add("VBR")
                        if (e?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR) == true) add("CBR")
                        if (e?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CQ) == true) add("CQ")
                    }
                    val fps = PROBE_SIZES.filter { v.isSizeSupported(it.width, it.height) }
                        .associateWith { v.getSupportedFrameRatesFor(it.width, it.height).upper.toInt() }
                    val hdrEdit = Build.VERSION.SDK_INT >= 33 && caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing)
                    out += Encoder(info.name, mime, info.isHardwareAccelerated, v.bitrateRange.upper, ten, hdrEdit, modes, fps, v)
                } catch (e: Exception) {
                    Log.w(TAG, "encoder ${info.name} unreadable", e)
                }
            }
        }
        return out
    }

    companion object {
        private const val TAG = "Halflight"
        private const val MAX_ID = 63
        private const val HIGH_SPEED_CAP = 9
        private val PROBE_SIZES = listOf(Size(3840, 2160), Size(1920, 1080), Size(3264, 2448))
        private val DR_NAMES = mapOf(1L to "standard", 2L to "HLG10", 4L to "HDR10", 8L to "HDR10+", 16L to "Dolby Vision 10-bit ref", 64L to "Dolby Vision 10-bit OEM")

        /** Keeps one entry per real lens. A lens that opens on its own beats one inside a group. */
        private fun tidy(all: List<Lens>): List<Lens> {
            val out = mutableListOf<Lens>()
            val order = compareBy<Lens>({ it.physicalId != null }, { !it.listed }, { it.id.toIntOrNull() ?: 99 })
            for (l in all.sortedWith(order)) {
                val seen = out.any { it.front == l.front && abs(it.focalMm - l.focalMm) < 0.05f && abs(it.eqFocalMm - l.eqFocalMm) < 1.5f }
                // A macro or depth helper camera with a tiny picture isn't a lens to film with.
                val big = l.sizes.any { it.width >= 1280 && it.height >= 720 }
                if (!seen && big) out += l
            }
            return out.sortedWith(compareBy({ it.front }, { it.eqFocalMm }))
        }

        fun report(r: Result, appVersion: String): String = buildString {
            append("HALFLIGHT PHONE CHECK\n")
            append("App $appVersion\n")
            append("Phone ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), chip ${if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE}\n")
            append("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), build ${Build.DISPLAY}\n")
            for (l in r.lenses) {
                append("\nCAMERA ${l.key}${if (l.listed) "" else " (hidden)"}: ${if (l.front) "front" else "back"}, ")
                append("%.0f mm equivalent, f/%.2f\n".format(java.util.Locale.ROOT, l.eqFocalMm, l.aperture))
                append("  level ${LEVELS[l.hardwareLevel] ?: l.hardwareLevel}, capabilities ${l.capabilities.sorted().joinToString(" ")}\n")
                append("  ISO ${l.isoMin} to ${l.isoMax} (analog to ${l.analogIsoMax}), shutter ${l.shutterMin} to ${l.shutterMax} ns\n")
                append("  frame rates ${l.fpsRanges.joinToString(" ") { "${it.first}-${it.last}" }}\n")
                append("  sizes ")
                append(l.sizes.filter { it.width >= 1280 }.joinToString(" ") { s ->
                    val d = l.minDurations[s] ?: 0L
                    "${s.width}x${s.height}" + if (d > 0) "@${1_000_000_000L / d}" else ""
                })
                append("\n  raw ").append(if (l.rawSizes.isEmpty()) "none" else l.rawSizes.joinToString(" ") {
                    "${if (it.format == 32) "16bit" else "10bit"} ${it.size.width}x${it.size.height}@${if (it.minDuration > 0) 1_000_000_000L / it.minDuration else 0} stall ${it.stall / 1_000_000}ms"
                })
                append("\n  slow motion ").append(if (l.highSpeed.isEmpty()) "none" else l.highSpeed.joinToString(" ") { "${it.size.width}x${it.size.height}@${it.fps}" })
                append("\n  tone curve modes ${l.tonemapModes.sorted()} points ${l.tonemapPoints}, log in camera ${yes(l.logInCamera)}\n")
                append("  10-bit camera ${yes(l.hlg10)} ${l.dynamicRangeNames.joinToString(", ")}\n")
                append("  lens steady ${yes(1 in l.oisModes)}, electronic steady modes ${l.eisModes.sorted()}\n")
                append("  noise modes ${l.nrModes.sorted()}, sharpening modes ${l.edgeModes.sorted()}\n")
                append("  focus modes ${l.afModes.sorted()}, closest ${l.minFocusDiopters} diopters, calibrated ${yes(l.focusCalibrated)}, tap areas ${l.afRegions}\n")
                append("  zoom ${l.zoomMin} to ${l.zoomMax}, colour data ${yes(l.sensorColor.usable && l.sensorColor !== SensorColor.GENERIC)}, clock ${if (l.realtimeClock) "realtime" else "unknown"}, turned ${l.sensorOrientation}\n")
                append("  sensor levels black ${l.blackLevel.joinToString("/")} white ${l.whiteLevel}, pattern ${l.cfa}, processing gain up to ${l.boostMax}, colour keys ${l.colourKeys}\n")
            }
            append("\nVIDEO ENCODERS\n")
            for (e in r.encoders) {
                append("  ${e.name}: ${e.mime.removePrefix("video/")}, ${if (e.hardware) "hardware" else "software"}, up to ${e.maxBitrate / 1_000_000} Mbps, 10-bit ${yes(e.tenBit)}, ${e.modes.joinToString("/")}, ")
                append(e.fps.entries.joinToString(" ") { "${it.key.width}x${it.key.height}@${it.value}" }).append("\n")
            }
            for (n in r.notes) append("note: $n\n")
        }

        private val LEVELS = mapOf(0 to "limited", 1 to "full", 2 to "legacy", 3 to "level 3", 4 to "external")
        private fun yes(b: Boolean) = if (b) "yes" else "no"
    }
}
