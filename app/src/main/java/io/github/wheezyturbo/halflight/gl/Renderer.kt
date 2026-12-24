package io.github.wheezyturbo.halflight.gl

import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.HardwareBuffer
import android.media.Image
import android.media.ImageReader
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.util.Half
import android.util.Log
import android.util.Size
import android.view.Surface
import io.github.wheezyturbo.halflight.camera.FrameInfo
import io.github.wheezyturbo.halflight.camera.Lens
import io.github.wheezyturbo.halflight.camera.Source
import io.github.wheezyturbo.halflight.core.CubeLut
import io.github.wheezyturbo.halflight.core.HalfLog
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** How the picture is shown on screen. Changing it never touches the file. */
data class ViewState(
    val lut: CubeLut? = null,
    val peaking: Boolean = false,
    val peakColor: Int = 0xFFFF5A3C.toInt(),
    val peakLevel: Float = 0.16f,
    val zebra: Boolean = false,
    val zebraLevel: Float = 0.92f,
    val falseColor: Boolean = false,
    val zoom: Float = 1f,
    val centerX: Float = 0.5f,
    val centerY: Float = 0.5f,
    /** Degrees the sensor picture is turned clockwise to stand upright on the screen. */
    val turn: Int = 90,
    val mirror: Boolean = false,
)

/** Counts for the scopes and the light level of one frame. All in HalfLog. */
class Meter(
    val timestamp: Long,
    val light: Double,
    val clipped: Double,
    val histogram: IntArray,
    /** Brightness counts by column then level. */
    val wave: IntArray,
    val waveR: IntArray,
    val waveG: IntArray,
    val waveB: IntArray,
    /** The same number twice running means the camera sent the same picture twice. */
    val fingerprint: Int = 0,
    /** Extra brightness that was in this picture. */
    val gain: Float = 1f,
) {
    companion object {
        const val COLS = 96
        const val LEVELS = 64
        const val BINS = 128
    }
}

/** A place the finished frames go. The recorder implements it. */
interface FrameSink {
    /** How many times to write the frame taken at this moment. 0 skips it. */
    fun accept(timestampNs: Long): Int
    /** File time for a copy, counted back from the newest. */
    fun ptsNs(back: Int): Long
    /** How long the last frame took to draw and hand over. */
    fun drew(ns: Long)
}

/** Takes frames from the camera and draws them to the screen, the file and the scopes. */
class Renderer(private val listener: Listener) {
    interface Listener {
        fun onMeter(m: Meter)
        fun onRate(fps: Float)
        fun onRenderError(message: String)
    }

    private val thread = HandlerThread("render", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    private lateinit var egl: Egl
    var canRecord10 = false
        private set

    // Input
    private var source = Source.LOG
    private var lens: Lens? = null
    private var streamSize = Size(1920, 1080)
    private var outSize = Size(1920, 1080)
    private var texture: SurfaceTexture? = null
    private var textureId = 0
    private var inputSurface: Surface? = null
    private var idle: ImageReader? = null
    private var reader: ImageReader? = null
    // Raw pictures are taken from the camera on their own thread, so a slow draw never makes the
    // camera wait for an empty buffer.
    private val intake = HandlerThread("raw-intake").apply { start() }
    private val intakeHandler = Handler(intake.looper)
    private val rawQueue = ArrayDeque<Image>()
    private var raw: RawDeveloper? = null
    private var input = Shaders.Input.CAMERA_LOG
    private var programs = HashMap<String, Program>()
    @Volatile private var generation = 0

    // Outputs
    private var screen: EGLSurface? = null
    private var screenSize = 0 to 0
    private var file: EGLSurface? = null
    private var fileTen = false
    private var fileSize = Size(0, 0)
    private var fileLut: CubeLut? = null
    private var sink: FrameSink? = null
    @Volatile private var view = ViewState()

    private val luts = LinkedHashMap<CubeLut, Int>()
    private var meterFbo = 0
    private var meterTex = 0
    private val pbo = IntArray(2)
    private val pboTime = LongArray(2)
    private val pboGain = FloatArray(2) { 1f }
    private var pboAt = 0
    private var frames = 0L
    private var rateFrom = 0L
    private var rateCount = 0
    private var lastScreen = 0L

    init {
        val ready = CountDownLatch(1)
        var failure: Throwable? = null
        handler.post {
            try {
                egl = Egl()
                canRecord10 = egl.canRecord10
                setUpMeter()
            } catch (t: Throwable) { failure = t }
            ready.countDown()
        }
        ready.await()
        failure?.let { thread.quitSafely(); throw IllegalStateException(it.message, it) }
    }

    private fun <T> onGl(block: () -> T): T {
        if (Thread.currentThread() === thread) return block()
        var out: Result<T>? = null
        val done = CountDownLatch(1)
        handler.post { out = runCatching(block); done.countDown() }
        if (!done.await(8, TimeUnit.SECONDS)) {
            Log.w(TAG, "drawing is stuck at " + where())
            error("Drawing is stuck")
        }
        return out!!.getOrThrow()
    }

    /** What the drawing thread is doing right now, for the log. */
    fun where(): String = thread.stackTrace.take(12).joinToString(" < ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }

    /** Sets up for a camera picture and returns the surfaces the camera should write to. */
    fun openInput(lens: Lens, source: Source, stream: Size, out: Size): List<Surface> = onGl {
        closeInput()
        generation++
        this.lens = lens
        this.source = source
        streamSize = stream
        outSize = out
        val gen = generation
        rateFrom = 0
        val made = makeInput(lens, source, stream, out, gen)
        program("preview")
        program("meter")
        made
    }

    private fun makeInput(lens: Lens, source: Source, stream: Size, out: Size, gen: Int): List<Surface> =
        if (source == Source.RAW) {
            val rs = checkNotNull(lens.rawFor(out)) { "This lens gives no raw picture" }
            input = Shaders.Input.TEXTURE_LOG
            raw = RawDeveloper(lens, rs, out)
            // One being drawn, two waiting, one arriving, one spare.
            val r = ImageReader.newInstance(rs.size.width, rs.size.height, rs.format, 5)
            r.setOnImageAvailableListener({ if (gen == generation) takeRaw(it, gen) }, intakeHandler)
            reader = r
            // Some cameras won't stream raw by itself, so a small ordinary picture runs beside it.
            val s = lens.sizes.firstOrNull { it == Size(1280, 720) } ?: lens.sizes.last { it.width >= 640 }
            val i = ImageReader.newInstance(s.width, s.height, ImageFormat.PRIVATE, 3, HardwareBuffer.USAGE_GPU_SAMPLED_IMAGE)
            i.setOnImageAvailableListener({ runCatching { it.acquireLatestImage()?.close() } }, intakeHandler)
            idle = i
            listOf(r.surface, i.surface)
        } else {
            textureId = Gl.external()
            input = when (source) {
                Source.HLG10 -> if (hasYuvTarget()) Shaders.Input.CAMERA_HLG_YUV else Shaders.Input.CAMERA_HLG
                Source.LOG -> if (lens.logInCamera) Shaders.Input.CAMERA_LOG else Shaders.Input.CAMERA_PLAIN
                else -> Shaders.Input.CAMERA_PLAIN
            }
            texture = SurfaceTexture(textureId).apply {
                setDefaultBufferSize(stream.width, stream.height)
                setOnFrameAvailableListener({ if (gen == generation) cameraFrame(it) }, handler)
            }
            inputSurface = Surface(texture)
            listOf(inputSurface!!)
        }

    private fun hasYuvTarget() = GLES30.glGetString(GLES30.GL_EXTENSIONS).orEmpty().contains("GL_EXT_YUV_target")

    fun closeInput() = onGl {
        generation++
        lastTex = 0
        inputSurface?.release(); inputSurface = null
        texture?.setOnFrameAvailableListener(null)
        texture?.release(); texture = null
        synchronized(rawQueue) { while (rawQueue.isNotEmpty()) rawQueue.removeFirst().close() }
        idle?.close(); idle = null
        reader?.close(); reader = null
        raw?.release(); raw = null
        if (textureId != 0) GLES30.glDeleteTextures(1, intArrayOf(textureId), 0)
        textureId = 0
    }

    fun setScreen(surface: Surface?, w: Int, h: Int) = onGl {
        screen?.let { egl.drop(it) }
        screen = null
        if (surface != null && surface.isValid) {
            screen = egl.window(surface, false).also { egl.neverWait(it) }
            screenSize = w to h
        }
    }

    fun setView(v: ViewState) { view = v }

    fun startFile(surface: Surface, size: Size, tenBit: Boolean, lut: CubeLut?, sink: FrameSink) = onGl {
        stopFile()
        // Everything slow happens before the first frame counts, so a take starts without a stumble.
        egl.rest()
        program("record")
        lut?.let { lutTexture(it) }
        file = egl.window(surface, tenBit)
        // Fail here, before recording is announced, if this pairing doesn't work on the phone.
        val ok = egl.use(file!!, tenBit)
        if (ok && lastTex != 0) {
            // The first drawing in a new size and colour depth is slow, because the graphics driver
            // finishes its work on the shader then. Do that now, without sending anything to the file.
            val from = System.nanoTime()
            fileSize = size
            fileLut = lut
            repeat(3) { recordPicture(lastTex, lastTarget, tenBit) }
            GLES30.glFinish()
            Log.i(TAG, "warming up took ${(System.nanoTime() - from) / 1_000_000} ms")
        }
        egl.rest()
        if (!ok) { egl.drop(file!!); file = null; error("10-bit drawing isn't available") }
        fileTen = tenBit
        fileSize = size
        fileLut = lut
        this.sink = sink
    }

    fun stopFile() {
        stopping = true
        onGl {
            stopping = false
            sink = null
            file?.let { egl.drop(it) }
            file = null
        }
    }

    // Lets a stop cut short a run of repeated frames that a slow encoder is still taking.
    @Volatile private var stopping = false

    fun onFrameInfo(info: FrameInfo) { if (source == Source.RAW) handler.post { raw?.info(info) } }

    fun release() {
        runCatching {
            onGl {
                closeInput()
                stopFile()
                screen?.let { egl.drop(it) }
                screen = null
                programs.values.forEach { it.release() }
                programs.clear()
                egl.release()
            }
        }
        thread.quitSafely()
        intake.quitSafely()
    }

    private fun cameraFrame(t: SurfaceTexture) {
        try {
            egl.rest()
            t.updateTexImage()
            arrivedAfterMs = (android.os.SystemClock.elapsedRealtimeNanos() - t.timestamp) / 1_000_000
            draw(t.timestamp, textureId, GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        } catch (e: Exception) { broken(e) }
    }

    /** Runs on the intake thread. If drawing falls behind, the oldest waiting picture goes. */
    private fun takeRaw(r: ImageReader, gen: Int) {
        val image = try { r.acquireNextImage() } catch (e: Exception) { null } ?: return
        synchronized(rawQueue) {
            if (gen != generation) { image.close(); return }
            if (rawQueue.size >= 2) rawQueue.removeFirst().close()
            rawQueue.addLast(image)
        }
        handler.post { if (gen == generation) rawFrame() }
    }

    private fun rawFrame() {
        val image = synchronized(rawQueue) { rawQueue.removeFirstOrNull() } ?: return
        try {
            egl.rest()
            val ts = image.timestamp
            val from = System.nanoTime()
            val tex = image.use { i -> (raw ?: return).develop(i) }
            draw(ts, tex, GLES30.GL_TEXTURE_2D)
            if (frames <= 4) Log.i(TAG, "raw picture $frames took ${(System.nanoTime() - from) / 1_000_000} ms")
        } catch (e: Exception) { broken(e) }
    }

    private var complained = false
    private fun broken(e: Exception) {
        Log.e(TAG, "frame", e)
        if (!complained) { complained = true; listener.onRenderError(e.message ?: "The picture couldn't be drawn.") }
    }

    private fun program(kind: String): Program = programs.getOrPut("$kind-$input") {
        Program(Shaders.VERTEX, when (kind) {
            "record" -> Shaders.record(input)
            "preview" -> Shaders.preview(input)
            else -> Shaders.meter(input)
        })
    }

    /** Extra brightness on top of what the sensor gives. */
    @Volatile var gain = 1f

    /** The part of the camera picture that matches the shape of the file. */
    private fun crop(p: Program) {
        val s = if (source == Source.RAW) outSize else streamSize
        val a = s.width.toFloat() / s.height
        val b = outSize.width.toFloat() / outSize.height
        val w = if (a > b) b / a else 1f
        val h = if (a > b) 1f else a / b
        p.set("uCrop", (1 - w) / 2, (1 - h) / 2, w, h)
        p.set("uGain", gain)
    }

    private fun bind(tex: Int, target: Int, p: Program) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(target, tex)
        p.set("uTex", 0)
    }

    private fun lut(p: Program, l: CubeLut?) {
        p.set("uUseLut", l != null)
        p.set("uLut", 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexture(l ?: PLAIN_LUT))
        p.set("uLutSize", (l ?: PLAIN_LUT).size.toFloat())
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun recordPicture(tex: Int, target: Int, tenBit: Boolean) {
        val p = program("record")
        p.use()
        GLES30.glViewport(0, 0, fileSize.width, fileSize.height)
        crop(p)
        p.set("uTurn", 0)
        p.set("uMirror", false)
        p.set("uView", 0.5f, 0.5f, 1f, 0f)
        p.set("uDither", if (tenBit) 1f / 1023f else 1f / 255f)
        bind(tex, target, p)
        lut(p, fileLut)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    // The newest picture, for warming up a take.
    private var lastTex = 0
    private var lastTarget = 0

    /** Longest time one recorded picture took to draw and hand over, for the phone check. */
    @Volatile var slowestMs = 0L

    /** Total drawing time and number of recorded pictures, for the phone check. */
    @Volatile var drawnNs = 0L
    @Volatile var drawn = 0

    /** How long after the sensor read it the newest picture reached the app, in milliseconds. */
    @Volatile var arrivedAfterMs = 0L
        private set

    /** Measures every picture instead of one in three. For the phone check only. */
    @Volatile var measureAll = false

    private var detailWanted: java.util.concurrent.CompletableFuture<Double>? = null

    /** The sensor's own numbers from the next raw picture, or null when there is none. */
    fun rawLevels(): String? {
        val r = raw ?: return null
        val f = java.util.concurrent.CompletableFuture<String>()
        r.levelsWanted = f
        return runCatching { f.get(2, TimeUnit.SECONDS) }.getOrNull()
    }

    /** How much fine detail the middle of the picture holds, at full size. Waits for the next picture. */
    fun detail(): Double? {
        val f = java.util.concurrent.CompletableFuture<Double>()
        handler.post { detailWanted = f }
        return runCatching { f.get(2, TimeUnit.SECONDS) }.getOrNull()
    }

    private fun measureDetail(tex: Int, target: Int): Double {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, meterFbo)
        GLES30.glViewport(0, 0, MW, MH)
        val p = program("meter")
        p.use()
        crop(p)
        p.set("uTurn", 0)
        p.set("uMirror", false)
        p.set("uView", 0.5f, 0.5f, outSize.height.toFloat() / MH, 0f)
        p.set("uTexel", 0f, 0f)
        bind(tex, target, p)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        val b = ByteBuffer.allocateDirect(MW * MH * 4)
        GLES30.glReadPixels(0, 0, MW, MH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, b)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        fun g(x: Int, y: Int) = b.get((y * MW + x) * 4 + 1).toInt() and 255
        var sum = 0L
        for (y in 1 until MH - 1) for (x in 1 until MW - 1) sum += kotlin.math.abs(4 * g(x, y) - g(x - 1, y) - g(x + 1, y) - g(x, y - 1) - g(x, y + 1))
        return sum.toDouble() / ((MW - 2) * (MH - 2))
    }

    private fun draw(ts: Long, tex: Int, target: Int) {
        frames++
        lastTex = tex
        lastTarget = target
        countRate(ts)
        // The file comes first, so a slow screen can never cost a recorded frame.
        val f = file
        val k = sink
        if (f != null && k != null) {
            val copies = k.accept(ts)
            val from = System.nanoTime()
            for (i in copies - 1 downTo 0) {
                if (stopping) break
                if (!egl.use(f, fileTen)) error("The recorder's surface was lost")
                recordPicture(tex, target, fileTen)
                egl.time(f, k.ptsNs(i))
                if (!egl.swap(f)) Log.w(TAG, "the encoder didn't take a frame")
            }
            egl.rest()
            val took = System.nanoTime() - from
            slowestMs = maxOf(slowestMs, took / 1_000_000)
            drawnNs += took
            drawn++
            k.drew(took)
        }

        if (measureAll || frames % 3 == 0L || frames < 3) meter(ts, tex, target)
        detailWanted?.let { f -> detailWanted = null; f.complete(measureDetail(tex, target)) }

        // At 60 frames and up the screen gets at most 60, which is all it needs.
        val now = System.nanoTime()
        val s = screen
        if (s != null && now - lastScreen > 14_000_000) {
            lastScreen = now
            val v = view
            if (egl.use(s)) {
                val p = program("preview")
                p.use()
                GLES30.glViewport(0, 0, screenSize.first, screenSize.second)
                crop(p)
                p.set("uTurn", v.turn)
                p.set("uMirror", v.mirror)
                p.set("uView", v.centerX, v.centerY, v.zoom, 0f)
                val across = if (v.turn % 180 == 0) screenSize.first else screenSize.second
                val step = maxOf(1f / streamSize.width, 1f / (across * v.zoom))
                p.set("uTexel", step, step * streamSize.width / streamSize.height)
                p.set("uPeaking", v.peaking)
                val c = v.peakColor
                p.set("uPeakColor", (c shr 16 and 255) / 255f, (c shr 8 and 255) / 255f, (c and 255) / 255f)
                p.set("uPeakLevel", v.peakLevel)
                p.set("uZebra", v.zebra && !v.falseColor)
                p.set("uZebraLevel", v.zebraLevel)
                p.set("uFalse", v.falseColor)
                p.set("uStripe", maxOf(4f, screenSize.second / 160f))
                bind(tex, target, p)
                lut(p, v.lut)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
                egl.swap(s)
            }
            egl.rest()
        }
        if (frames == 5L) Gl.checkError("frame")
    }

    private fun countRate(ts: Long) {
        if (rateFrom == 0L) { rateFrom = ts; rateCount = 0; return }
        rateCount++
        val span = ts - rateFrom
        if (span >= 1_000_000_000L) {
            listener.onRate(rateCount * 1e9f / span)
            rateFrom = ts
            rateCount = 0
        }
    }

    // Scopes

    private fun setUpMeter() {
        meterTex = Gl.texture(GLES30.GL_TEXTURE_2D, GLES30.GL_NEAREST)
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_RGBA8, MW, MH)
        val f = IntArray(1)
        GLES30.glGenFramebuffers(1, f, 0)
        meterFbo = f[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, meterFbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, meterTex, 0)
        GLES30.glGenBuffers(2, pbo, 0)
        for (b in pbo) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, b)
            GLES30.glBufferData(GLES30.GL_PIXEL_PACK_BUFFER, MW * MH * 4, null, GLES30.GL_STREAM_READ)
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun meter(ts: Long, tex: Int, target: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, meterFbo)
        GLES30.glViewport(0, 0, MW, MH)
        val p = program("meter")
        p.use()
        crop(p)
        val v = view
        // Drawn the way the user sees it, so the left of the waveform is the left of the screen.
        p.set("uTurn", v.turn)
        p.set("uMirror", v.mirror)
        p.set("uView", 0.5f, 0.5f, 1f, 0f)
        p.set("uTexel", 1f / MW, 1f / MH)
        bind(tex, target, p)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)

        // Ask for this picture now and read the one asked for last time, so drawing never waits.
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[pboAt])
        GLES30.glReadPixels(0, 0, MW, MH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, 0)
        pboTime[pboAt] = ts
        pboGain[pboAt] = gain
        pboAt = 1 - pboAt
        if (pboTime[pboAt] != 0L) {
            GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, pbo[pboAt])
            val m = GLES30.glMapBufferRange(GLES30.GL_PIXEL_PACK_BUFFER, 0, MW * MH * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            if (m != null) {
                val bytes = ByteArray(MW * MH * 4)
                m.get(bytes)
                GLES30.glUnmapBuffer(GLES30.GL_PIXEL_PACK_BUFFER)
                listener.onMeter(count(bytes, pboTime[pboAt], pboGain[pboAt]))
            }
        }
        GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    // LUTs

    private fun lutTexture(l: CubeLut): Int = luts[l] ?: run {
        if (luts.size > 6) luts.entries.first().let { GLES30.glDeleteTextures(1, intArrayOf(it.value), 0); luts.remove(it.key) }
        val t = Gl.texture(GLES30.GL_TEXTURE_3D, GLES30.GL_LINEAR)
        val n = l.size
        val buf = ByteBuffer.allocateDirect(n * n * n * 8).order(ByteOrder.nativeOrder())
        val s = buf.asShortBuffer()
        val one = Half.toHalf(1f)
        var i = 0
        while (i < l.data.size) {
            s.put(Half.toHalf(l.data[i])).put(Half.toHalf(l.data[i + 1])).put(Half.toHalf(l.data[i + 2])).put(one)
            i += 3
        }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F, n, n, n, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, buf)
        luts[l] = t
        t
    }

    companion object {
        private const val TAG = "HalflightGl"
        const val MW = 192
        const val MH = 108
        private val PLAIN_LUT = CubeLut("Plain", 2, FloatArray(24) { i ->
            val e = i / 3
            when (i % 3) { 0 -> (e and 1).toFloat(); 1 -> (e shr 1 and 1).toFloat(); else -> (e shr 2 and 1).toFloat() }
        })

        private val DECODE = DoubleArray(256) { maxOf(HalfLog.decode(it / 255.0), 0.0) }
        private val CLIP_CODE = ((HalfLog.encode(HalfLog.CLIP * 0.94)) * 255).toInt()

        /** Turns the tiny picture into scope counts and one light reading, weighted to the middle. */
        fun count(b: ByteArray, ts: Long, gain: Float = 1f): Meter {
            val hist = IntArray(Meter.BINS)
            val w = IntArray(Meter.COLS * Meter.LEVELS)
            val wr = IntArray(Meter.COLS * Meter.LEVELS)
            val wg = IntArray(Meter.COLS * Meter.LEVELS)
            val wb = IntArray(Meter.COLS * Meter.LEVELS)
            var sum = 0.0
            var weight = 0.0
            var clip = 0
            var i = 0
            for (y in 0 until MH) {
                val dy = (y + 0.5) / MH * 2 - 1
                for (x in 0 until MW) {
                    val r = b[i].toInt() and 255
                    val g = b[i + 1].toInt() and 255
                    val bl = b[i + 2].toInt() and 255
                    i += 4
                    val l = (r * 54 + g * 183 + bl * 19) shr 8
                    hist[l * Meter.BINS / 256]++
                    val col = x * Meter.COLS / MW * Meter.LEVELS
                    w[col + l * Meter.LEVELS / 256]++
                    wr[col + r * Meter.LEVELS / 256]++
                    wg[col + g * Meter.LEVELS / 256]++
                    wb[col + bl * Meter.LEVELS / 256]++
                    val dx = (x + 0.5) / MW * 2 - 1
                    val k = 1.0 / (0.35 + dx * dx + dy * dy)
                    sum += k * DECODE[l]
                    weight += k
                    if (maxOf(r, g, bl) >= CLIP_CODE) clip++
                }
            }
            return Meter(ts, sum / weight, clip.toDouble() / (MW * MH), hist, w, wr, wg, wb, b.contentHashCode(), gain)
        }
    }
}
