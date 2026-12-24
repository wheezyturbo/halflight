package io.github.wheezyturbo.halflight.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.util.Rational
import android.view.Surface
import io.github.wheezyturbo.halflight.core.Exposure
import io.github.wheezyturbo.halflight.core.HalfLog
import kotlin.math.roundToInt

/** What a camera session is opened with. Changing any of it means opening a new session. */
data class SessionSpec(
    val lens: Lens,
    val source: Source,
    val fps: Int,
    val highSpeed: Boolean,
    val steadyElectronic: Boolean,
    /** Surfaces the camera writes to. The first carries the picture. */
    val surfaces: List<Surface>,
)

/** Settings that can change on any frame. */
data class Shot(
    val manualExposure: Boolean = true,
    val iso: Int = 400,
    /** Brightening by the camera's own processing, where 100 is none. */
    val boost: Int = 100,
    val shutterNs: Long = 20_000_000,
    val evThirds: Int = 0,
    val autoWhite: Boolean = true,
    val lockWhite: Boolean = false,
    val gains: FloatArray? = null,
    val matrix: DoubleArray? = null,
    /** Null means autofocus. */
    val diopters: Float? = null,
    val focusArea: Rect? = null,
    val holdFocus: Boolean = false,
    val zoom: Float = 1f,
    val torch: Boolean = false,
    val steadyLens: Boolean = true,
    val sharpen: Boolean = false,
    val cleanNoise: Boolean = true,
    /** How much work to take off the camera when it can't keep up: 0 none, 1 light noise cleaning, 2 no noise cleaning. */
    val ease: Int = 0,
)

/** What the camera says it did for one frame. */
class FrameInfo(
    val timestamp: Long, val iso: Int, val shutterNs: Long, val frameDurationNs: Long,
    val diopters: Float, val focusing: Boolean, val focused: Boolean,
    val gains: FloatArray?, val matrix: DoubleArray?, val tonemapMode: Int,
    val shading: FloatArray?, val shadingCols: Int, val shadingRows: Int, val black: FloatArray?,
    /** The ISO this frame was asked for, or 0 when the camera chose. */
    val askedIso: Int = 0, val boost: Int = 100,
    val noiseMode: Int = -1,
)

/** Owns the camera. Every camera call happens on its own thread. */
class CameraEngine(context: Context, private val listener: Listener) {
    interface Listener {
        fun onStreaming()
        fun onFrameInfo(info: FrameInfo)
        /** [fatal] means the camera is closed now. */
        fun onCameraError(message: String, fatal: Boolean)
    }

    private val manager = context.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var openId: String? = null
    private var session: CameraCaptureSession? = null
    private var spec: SessionSpec? = null
    private var shot = Shot()
    private var generation = 0
    private var focusTrigger = false
    private var streaming = false
    private var retries = 0

    fun start(newSpec: SessionSpec, newShot: Shot) = handler.post {
        generation++
        shot = newShot
        spec = newSpec
        streaming = false
        retries = 0
        focusTrigger = newShot.focusArea != null
        closeSession()
        if (device != null && openId == newSpec.lens.id) configure(generation, true) else {
            closeDevice()
            open(generation)
        }
    }

    fun update(newShot: Shot) = handler.post {
        if (newShot.focusArea != null && newShot.focusArea != shot.focusArea) focusTrigger = true
        shot = newShot
        if (streaming) submit()
    }

    /** Closes the camera and waits, so its surfaces can be let go safely. */
    fun stop() {
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post {
            generation++
            closeSession()
            closeDevice()
            spec = null
            done.countDown()
        }
        done.await(2500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    /** Ends the session but keeps the camera open, for a quick change of settings. */
    fun pause() {
        val done = java.util.concurrent.CountDownLatch(1)
        handler.post { generation++; closeSession(); done.countDown() }
        done.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    fun release() {
        stop()
        thread.quitSafely()
    }

    private fun closeSession() {
        streaming = false
        session?.let { s ->
            runCatching { s.stopRepeating() }
            runCatching { s.abortCaptures() }
            runCatching { s.close() }
        }
        session = null
    }

    private fun closeDevice() {
        runCatching { device?.close() }
        device = null
        openId = null
    }

    private fun fail(message: String, e: Exception? = null, fatal: Boolean = true) {
        Log.w(TAG, message, e)
        if (fatal) { closeSession(); closeDevice() }
        listener.onCameraError(message, fatal)
    }

    @SuppressLint("MissingPermission") // The activity asks before it starts the engine.
    private fun open(gen: Int) {
        val id = spec?.lens?.id ?: return
        try {
            manager.openCamera(id, { handler.post(it) }, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != generation) { camera.close(); return }
                    device = camera
                    openId = id
                    configure(gen, true)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (device === camera || gen == generation) {
                        device = null; openId = null; session = null; streaming = false
                        listener.onCameraError("Another app took the camera.", true)
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (gen != generation && device !== camera) return
                    device = null; openId = null; session = null; streaming = false
                    // The camera service often recovers after one fault, so try once more by itself.
                    if (retries++ < 1 && (error == ERROR_CAMERA_DEVICE || error == ERROR_CAMERA_SERVICE || error == ERROR_CAMERA_IN_USE)) {
                        handler.postDelayed({ if (gen == generation) open(gen) }, 600)
                    } else listener.onCameraError("The camera stopped with error $error.", true)
                }
            })
        } catch (e: Exception) {
            fail("The camera wouldn't open: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun configure(gen: Int, withParams: Boolean) {
        val s = spec ?: return
        val d = device ?: return
        try {
            val outputs = s.surfaces.mapIndexed { i, surface ->
                OutputConfiguration(surface).apply {
                    s.lens.physicalId?.let { setPhysicalCameraId(it) }
                    // Keep frame times on the sensor's clock, so each frame can be matched to its settings.
                    if (Build.VERSION.SDK_INT >= 33) timestampBase = OutputConfiguration.TIMESTAMP_BASE_SENSOR
                    if (i == 0 && s.source == Source.HLG10 && Build.VERSION.SDK_INT >= 33) dynamicRangeProfile = DynamicRangeProfiles.HLG10
                }
            }
            val type = if (s.highSpeed) SessionConfiguration.SESSION_HIGH_SPEED else SessionConfiguration.SESSION_REGULAR
            val config = SessionConfiguration(type, outputs, { handler.post(it) }, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(cs: CameraCaptureSession) {
                    if (gen != generation) { runCatching { cs.close() }; return }
                    session = cs
                    streaming = true
                    submit()
                    if (streaming) listener.onStreaming()
                }

                override fun onConfigureFailed(cs: CameraCaptureSession) {
                    if (gen != generation) return
                    if (withParams && !s.highSpeed) configure(gen, false)
                    else listener.onCameraError("This camera turned down ${s.source.label} at ${s.fps} frames.", false)
                }
            })
            // The phone picks its sensor mode while the session starts, so tell it the frame rate now.
            if (withParams && !s.highSpeed) config.sessionParameters = request(d, s).build()
            d.createCaptureSession(config)
        } catch (e: Exception) {
            if (withParams && !s.highSpeed && e !is android.hardware.camera2.CameraAccessException) configure(gen, false)
            else {
                Log.w(TAG, "session", e)
                listener.onCameraError("This camera turned down ${s.source.label} at ${s.fps} frames.", false)
            }
        }
    }

    private fun submit() {
        val s = spec ?: return
        val d = device ?: return
        val cs = session ?: return
        try {
            val b = request(d, s)
            if (cs is CameraConstrainedHighSpeedCaptureSession) {
                cs.setRepeatingBurst(cs.createHighSpeedRequestList(b.build()), callback, handler)
                return
            }
            cs.setRepeatingRequest(b.build(), callback, handler)
            if (focusTrigger) {
                focusTrigger = false
                if (shot.diopters == null && shot.focusArea != null) {
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                    cs.capture(b.build(), callback, handler)
                    b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                    cs.capture(b.build(), callback, handler)
                }
            }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "session closed while updating", e)
        } catch (e: Exception) {
            fail("The camera refused a setting: ${e.message ?: e.javaClass.simpleName}", e, fatal = false)
        }
    }

    private fun fpsRange(l: Lens, fps: Int, autoExposure: Boolean): Range<Int> {
        l.fpsRanges.firstOrNull { it.first == fps && it.last == fps }?.let { return Range(fps, fps) }
        // With manual exposure the frame time sets the rate, and this only steers the sensor mode.
        val fits = l.fpsRanges.filter { it.last >= fps && (!autoExposure || it.first <= fps) }
            .minWithOrNull(compareBy({ it.last }, { -it.first }))
        if (fits != null) return Range(fits.first, fits.last)
        // Not on the phone's list. Several phones, this one included in public builds of Android
        // for it, still run 60 when asked. The frame counter shows if it worked.
        return Range(fps, fps)
    }

    private fun request(d: CameraDevice, s: SessionSpec): CaptureRequest.Builder {
        val l = s.lens
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        s.surfaces.forEach { b.addTarget(it) }
        val manual = shot.manualExposure && l.manualSensor && !s.highSpeed

        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
        b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, if (s.highSpeed) Range(s.fps, s.fps) else fpsRange(l, s.fps, !manual))
        if (manual) {
            val frame = Exposure.SECOND / s.fps
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frame)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, shot.shutterNs.coerceIn(l.shutterMin, minOf(l.shutterMax, frame)))
            b.set(CaptureRequest.SENSOR_SENSITIVITY, shot.iso.coerceIn(l.isoMin, l.isoMax))
            if (l.boostMax > 100 && s.source != Source.RAW) b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, shot.boost.coerceIn(100, l.boostMax))
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, shot.evThirds)
        }
        if (l.hasFlash) b.set(CaptureRequest.FLASH_MODE, if (shot.torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)

        white(b, l, s)
        focus(b, l)

        if (shot.zoom != 1f || l.zoomMin < 1f) {
            if (Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, shot.zoom.coerceIn(l.zoomMin, l.zoomMax))
        }

        if (1 in l.oisModes) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, if (shot.steadyLens) 1 else 0)
        if (l.eisModes.isNotEmpty()) b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, if (s.steadyElectronic && 1 in l.eisModes) 1 else 0)
        if (s.highSpeed) return b

        // Phone sharpening is what gives phone video its hard edges, so it is off unless asked for.
        val edge = if (shot.sharpen) CameraMetadata.EDGE_MODE_FAST else CameraMetadata.EDGE_MODE_OFF
        if (edge in l.edgeModes) b.set(CaptureRequest.EDGE_MODE, edge)
        val nr = when {
            !shot.cleanNoise || shot.ease >= 2 -> listOf(CameraMetadata.NOISE_REDUCTION_MODE_OFF, CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL)
            shot.ease == 1 -> listOf(CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            else -> listOf(CameraMetadata.NOISE_REDUCTION_MODE_FAST)
        }
        nr.firstOrNull { it in l.nrModes }?.let { b.set(CaptureRequest.NOISE_REDUCTION_MODE, it) }

        if (s.source == Source.LOG && l.logInCamera) {
            val p = HalfLog.tonemapPoints(minOf(l.tonemapPoints, 64))
            b.set(CaptureRequest.TONEMAP_MODE, CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE)
            b.set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(p, p, p))
        }
        if (s.source == Source.RAW) b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        return b
    }

    private fun white(b: CaptureRequest.Builder, l: Lens, s: SessionSpec) {
        val g = shot.gains
        val m = shot.matrix
        if (!shot.autoWhite && g != null && m != null && l.manualColor && !s.highSpeed && CameraMetadata.CONTROL_AWB_MODE_OFF in l.awbModes) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(g[0], g[1], g[2], g[3]))
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, ColorSpaceTransform(Array(9) { Rational((m[it] * 10000).roundToInt(), 10000) }))
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, shot.lockWhite)
            if (!s.highSpeed) b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_FAST)
        }
    }

    private fun focus(b: CaptureRequest.Builder, l: Lens) {
        val d = shot.diopters
        when {
            d != null && l.manualFocus -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, d.coerceIn(0f, l.focusReach))
            }
            shot.focusArea != null && CameraMetadata.CONTROL_AF_MODE_AUTO in l.afModes -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                if (l.afRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(MeteringRectangle(shot.focusArea!!, 1000)))
            }
            CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO in l.afModes ->
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            else -> l.afModes.firstOrNull()?.let { b.set(CaptureRequest.CONTROL_AF_MODE, it) }
        }
    }

    private val callback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            val af = result.get(CaptureResult.CONTROL_AF_STATE) ?: 0
            val g = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
            val m = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            val raw = spec?.source == Source.RAW
            val map = if (raw) result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) else null
            listener.onFrameInfo(
                FrameInfo(
                    timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L,
                    iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
                    shutterNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
                    frameDurationNs = result.get(CaptureResult.SENSOR_FRAME_DURATION) ?: 0L,
                    diopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
                    focusing = af == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN || af == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN,
                    focused = af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || af == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED,
                    gains = g?.let { floatArrayOf(it.red, it.greenEven, it.greenOdd, it.blue) },
                    matrix = m?.let { t -> DoubleArray(9) { i -> t.getElement(i % 3, i / 3).toDouble() } },
                    tonemapMode = result.get(CaptureResult.TONEMAP_MODE) ?: -1,
                    shading = map?.let { FloatArray(it.gainFactorCount).also { a -> it.copyGainFactors(a, 0) } },
                    shadingCols = map?.columnCount ?: 0, shadingRows = map?.rowCount ?: 0,
                    black = if (raw) result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) else null,
                    askedIso = if (r.get(CaptureRequest.CONTROL_AE_MODE) == CameraMetadata.CONTROL_AE_MODE_OFF) r.get(CaptureRequest.SENSOR_SENSITIVITY) ?: 0 else 0,
                    boost = (result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100).coerceAtLeast(100),
                    noiseMode = result.get(CaptureResult.NOISE_REDUCTION_MODE) ?: -1,
                ),
            )
        }

        override fun onCaptureFailed(cs: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
            Log.d(TAG, "capture failed ${failure.reason}")
        }
    }

    companion object { private const val TAG = "HalflightCamera" }
}
