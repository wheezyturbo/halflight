package io.github.wheezyturbo.halflight

import android.content.Context
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.util.Log
import android.util.Size
import android.view.Surface
import io.github.wheezyturbo.halflight.camera.CameraEngine
import io.github.wheezyturbo.halflight.camera.DeviceProbe
import io.github.wheezyturbo.halflight.camera.FrameInfo
import io.github.wheezyturbo.halflight.camera.Lens
import io.github.wheezyturbo.halflight.camera.SessionSpec
import io.github.wheezyturbo.halflight.camera.Shot
import io.github.wheezyturbo.halflight.camera.Source
import io.github.wheezyturbo.halflight.core.AutoExposure
import io.github.wheezyturbo.halflight.core.CubeLut
import io.github.wheezyturbo.halflight.core.Exposure
import io.github.wheezyturbo.halflight.core.Look
import io.github.wheezyturbo.halflight.core.SensorColor
import io.github.wheezyturbo.halflight.core.SkipWatch
import io.github.wheezyturbo.halflight.core.WhiteBalance
import io.github.wheezyturbo.halflight.gl.Meter
import io.github.wheezyturbo.halflight.gl.RawDeveloper
import io.github.wheezyturbo.halflight.gl.Renderer
import io.github.wheezyturbo.halflight.gl.ViewState
import io.github.wheezyturbo.halflight.record.Clip
import io.github.wheezyturbo.halflight.record.ClipWriter
import io.github.wheezyturbo.halflight.record.Recorder
import io.github.wheezyturbo.halflight.record.SoundInput
import io.github.wheezyturbo.halflight.record.VideoSpec
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Joins the camera, the picture, the recorder and the settings. Everything public here is called on
 * the main thread, and every call out to the screen lands on the main thread too.
 */
class Controller(private val context: Context) : CameraEngine.Listener, Renderer.Listener {
    interface Ui {
        fun onStatus()
        fun onMeter(m: Meter)
        fun onLevels(left: Float, right: Float, clipping: Boolean)
        fun onMessage(text: String)
        fun onClips(clips: List<Clip>)
    }

    private var closed = false

    /** Stays empty once the screen has gone, whoever sets it, so late news can't reach a dead screen. */
    var ui: Ui? = null
        set(v) { field = if (closed) null else v }
    val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    var probe: DeviceProbe.Result = DeviceProbe(context).run()
        private set
    private var probedWithPermission = Permissions.hasCamera(context)

    /** Android hides focus distance and colour measurements until the camera is allowed, so look again then. */
    private fun lookAgain() {
        if (probedWithPermission || !Permissions.hasCamera(context)) return
        probedWithPermission = true
        probe = DeviceProbe(context).run()
        lensList = probe.without(dead)
    }
    val renderer = Renderer(this)
    private val engine = CameraEngine(context, this)
    private val sound = SoundInput(context, { l, r, c -> main.post { ui?.onLevels(l, r, c) } }, { main.post { say("The microphone stopped.") } })

    var settings: Settings = Settings.load(context)
        private set

    // What is really running, which can differ from what was asked for.
    var lens: Lens? = null
        private set
    var source = Source.LOG
        private set
    var size = Size(1920, 1080)
        private set
    var highSpeed = false
        private set
    var streaming = false
        private set
    var measuredFps = 0f
        private set
    var liveIso = 0
        private set
    var liveShutter = 0L
        private set
    var liveKelvin = 0
        private set
    var liveDiopters = 0f
        private set
    var focusState = 0
        private set
    var overBy = 0.0
        private set
    var lastInfo: FrameInfo? = null
        private set
    var heat = 0
        private set
    var torch = false
        private set
    var focusArea: Rect? = null
        private set
    private var punchIn = 1f
    private var punchX = 0.5f
    private var punchY = 0.5f

    var recorder: Recorder? = null
        private set
    var busy = false
        private set
    val recording: Boolean get() = recorder != null

    /** Overrides that the phone check uses. They never reach the saved settings. */
    var privateFolder: File? = null

    private val auto = AutoExposure()
    private var autoIsoNow = 400
    private var autoShutterNow = 20_000_000L
    private val exposures = LongArray(64)
    private val exposureTimes = LongArray(64)
    private var exposureAt = 0
    private var active = false
    private var displayDegrees = 0
    private var customLut: CubeLut? = null
    private val lookLuts = HashMap<String, CubeLut>()
    private var triedSources = mutableSetOf<Source>()
    private var openedAt = 0L
    private var exposedFor = ""

    private val power = context.getSystemService(PowerManager::class.java)
    private val heatListener = PowerManager.OnThermalStatusChangedListener { s ->
        val before = heat
        heat = s
        if (s >= PowerManager.THERMAL_STATUS_SEVERE && before < s) say("The phone is hot and may slow down. Let it rest between takes.")
        ui?.onStatus()
    }

    init {
        power.addThermalStatusListener(context.mainExecutor, heatListener)
        loadCustomLut()
        main.post { if (!closed) loadAnchors() }
    }

    /** Milliseconds since the camera was last opened. */
    val openFor: Long get() = android.os.SystemClock.elapsedRealtime() - openedAt

    // Lifecycle

    fun resume(displayDegrees: Int) {
        this.displayDegrees = displayDegrees
        active = true
        lookAgain()
        open()
        startSound()
    }

    fun pause() {
        if (recording) stopRecording()
        active = false
        streaming = false
        engine.stop()
        sound.stop()
        runCatching { renderer.closeInput() }.onFailure { Log.w(TAG, "closing the picture", it) }
        ui?.onStatus()
    }

    fun release() {
        closed = true
        ui = null
        pause()
        power.removeThermalStatusListener(heatListener)
        io.shutdown()
        io.awaitTermination(6, java.util.concurrent.TimeUnit.SECONDS)
        engine.release()
        renderer.release()
        saveAnchors()
        // The phone check's own settings are never kept.
        if (privateFolder == null) settings.save(context)
    }

    fun setScreen(s: Surface?, w: Int, h: Int) = renderer.setScreen(s, w, h)

    fun setDisplayDegrees(d: Int) { displayDegrees = d; pushView() }

    fun startSound() {
        if (!active) return
        if (!settings.sound || !Permissions.hasMic(context)) { sound.stop(); return }
        sound.gainDb = settings.gainDb.toFloat()
        if (!sound.start(settings.micSource, settings.micDevice.takeIf { it != 0 })) say("The microphone is busy, so clips will be silent.")
    }

    // Choosing what to run

    /** Ways into a lens that the phone describes but won't open. */
    private val dead = mutableSetOf<String>()
    private var worked = mutableSetOf<String>()
    private var lensList = probe.lenses

    fun lenses(): List<Lens> = lensList

    private fun pickLens(): Lens? = lensList.firstOrNull { it.key == settings.lensKey } ?: probe.main ?: lensList.firstOrNull()

    /**
     * Some phones describe a lens that apps can't open. If this one never worked, tries another way
     * into it, and otherwise takes it off the list. Returns false for the ordinary cameras.
     */
    private fun dropLens(l: Lens): Boolean {
        if (l.key in worked || l.key == probe.main?.key || (l.listed && l.physicalId == null)) return false
        dead += l.key
        lensList = probe.without(dead)
        val other = lensList.firstOrNull { it.front == l.front && kotlin.math.abs(it.focalMm - l.focalMm) < 0.05f && kotlin.math.abs(it.eqFocalMm - l.eqFocalMm) < 1.5f }
        if (other == null) say("This phone doesn't let apps use that lens.")
        settings = settings.copy(lensKey = other?.key ?: probe.main?.key ?: "")
        triedSources.clear()
        open()
        return true
    }

    /** Sizes this lens can fill, biggest first. */
    fun sizesFor(l: Lens): List<Res> = Res.entries.filter { outSize(l, it) != null }

    private fun outSize(l: Lens, r: Res): Size? = when {
        l.streamFor(r.size) != null -> r.size
        r == Res.GATE && l.streamFor(Size(1920, 1440)) != null -> Size(1920, 1440)
        r == Res.GATE && l.streamFor(Size(1440, 1080)) != null -> Size(1440, 1080)
        else -> null
    }

    /** Frame rates to offer, each with whether the phone itself lists it. */
    fun ratesFor(l: Lens, r: Res): List<Pair<Int, Boolean>> {
        val out = outSize(l, r) ?: return listOf(30 to true)
        val list = mutableListOf(24 to true, 25 to true, 30 to true)
        val fast = l.manualSensor || l.listsFps(out, 60)
        if (fast && out.width <= 3840 && r != Res.GATE) list += listOf(50 to l.listsFps(out, 50), 60 to l.listsFps(out, 60))
        for (f in listOf(120, 240)) if (l.highSpeedFor(out, f)) list += f to true
        return list
    }

    /** Cameras that list a tone curve but were caught not using it. */
    // Remembered until the phone's software changes, so the camera only has to be caught once.
    private val curveNotes = context.getSharedPreferences("cameras", Context.MODE_PRIVATE)
    private val curveKey = "curve ignored " + android.os.Build.FINGERPRINT
    private val curveIgnored: MutableSet<String> = curveNotes.getStringSet(curveKey, null).orEmpty().toMutableSet()
    private var curveMisses = 0

    fun sourcesFor(l: Lens, r: Res = settings.res): List<Source> = buildList {
        add(if (l.logInCamera && l.key !in curveIgnored) Source.LOG else Source.PLAIN)
        if (l.hlg10) add(Source.HLG10)
        val out = outSize(l, r)
        if (out != null && r != Res.GATE && r != Res.HD && l.physicalId == null && l.rawFor(out) != null && l.manualSensor) add(Source.RAW)
    }

    fun maxMbps(): Int {
        val e = probe.encoder(settings.codec.mime, settings.codec.tenBit) ?: probe.encoder("video/avc", false)
        return ((e?.maxBitrate ?: 100_000_000) / 1_000_000).coerceIn(10, 400)
    }

    private val badCodecs = mutableSetOf<Codec>()

    fun codecs(): List<Codec> = Codec.entries.filter { c -> c !in badCodecs && probe.encoder(c.mime, c.tenBit) != null && (!c.tenBit || renderer.canRecord10) }

    fun isoRange(): IntRange {
        val l = lens ?: return 100..3200
        // Past what the sensor manages, the picture is brightened instead, which costs grain.
        return l.isoMin..maxOf(l.isoMax, MOST_ISO)
    }

    /** The highest ISO each lens really gave, for lenses that stop short of what they list. */
    private val isoCaps = HashMap<String, Int>()
    private var capMisses = 0

    private fun sensorTop(l: Lens): Int = isoCaps["${l.key} ${source.name}"]
        ?: if (source == Source.RAW && l.analogIsoMax > l.isoMin) l.analogIsoMax else l.isoMax

    /** Splits an ISO into what the sensor gives, what the camera's processing adds, and what the drawing adds. */
    private fun split(iso: Int, l: Lens): Triple<Int, Int, Float> {
        val sensor = iso.coerceIn(l.isoMin, maxOf(sensorTop(l), l.isoMin))
        val rest = (iso.toFloat() / sensor).coerceAtLeast(1f)
        val boost = if (source == Source.RAW) 100 else (rest * 100).toInt().coerceIn(100, maxOf(100, l.boostMax))
        return Triple(sensor, boost, (rest * 100 / boost).coerceAtLeast(1f))
    }

    private fun open() {
        if (!active || !Permissions.hasCamera(context)) return
        val l = pickLens()
        if (l == null) { say("This phone shows no usable camera."); return }
        streaming = false
        lens = l
        val res = settings.res.takeIf { outSize(l, it) != null } ?: sizesFor(l).firstOrNull { it == Res.FHD } ?: sizesFor(l).firstOrNull() ?: Res.HD
        size = testSize ?: outSize(l, res) ?: Size(1280, 720)
        val rates = ratesFor(l, res).map { it.first }
        val fps = if (settings.fps in rates) settings.fps else rates.filter { it <= settings.fps }.maxOrNull() ?: 30
        highSpeed = fps > 60
        val can = sourcesFor(l, res)
        source = when {
            highSpeed -> Source.PLAIN
            settings.source in can && settings.source !in triedSources -> settings.source
            else -> can.first()
        }
        if (res != settings.res || fps != settings.fps || l.key != settings.lensKey) {
            settings = settings.copy(res = res, fps = fps, lensKey = l.key)
        }
        if (settings.naturalShutter) settings = settings.copy(shutterNs = Exposure.naturalShutter(fps, settings.mainsHz))
        if (settings.codec !in codecs()) codecs().firstOrNull()?.let { settings = settings.copy(codec = it) }
        auto.reset()
        exposures.fill(0)
        // Carry the exposure over on the same lens, so changing a setting outdoors doesn't flash white.
        autoShutterNow = if (l.key == exposedFor) minOf(autoShutterNow, settings.shutterNs) else settings.shutterNs
        openedAt = android.os.SystemClock.elapsedRealtime()
        skips.reset()
        tooMuch = false
        lastStamp = 0L
        try {
            engine.pause()
            val stream = l.streamFor(size) ?: size
            val surfaces = renderer.openInput(l, source, stream, size)
            pushView()
            session = SessionSpec(l, source, fps, highSpeed, settings.steadyElectronic, surfaces)
            engine.start(session!!, shot())
        } catch (e: Exception) {
            Log.e(TAG, "open", e)
            fallBack(e.message ?: "That setting didn't work.")
        }
        ui?.onStatus()
    }

    private var session: SessionSpec? = null

    // Taking work off a camera that skips pictures

    private val skips = SkipWatch()
    @Volatile private var tooMuch = false
    private val easeKey get() = "ease ${lens?.key} ${size.width}x${size.height} ${settings.fps} ${source.name} " + android.os.Build.FINGERPRINT

    /** Lets the phone check try each step itself. Null leaves it to the app. */
    var forcedEase: Int? = null

    /** How much work the camera has been let off in the mode that is running. */
    val ease: Int get() = forcedEase ?: if (highSpeed || !settings.cleanNoise) 0 else curveNotes.getInt(easeKey, 0).coerceAtLeast(0)

    /** Runs the present mode again with [step]. For the phone check. */
    fun tryEase(step: Int?) { forcedEase = step; open() }

    /** Remembers the step for this mode until the phone's software changes. */
    fun rememberEase(step: Int) { curveNotes.edit().putInt(easeKey, step).apply() }

    /** The camera kept skipping pictures, so it gets less to do from now on in this mode. */
    private fun easeOff() {
        tooMuch = false
        val l = lens ?: return
        if (closed || !active || recording || busy || privateFolder != null || forcedEase != null || !settings.cleanNoise || l.nrModes.size < 3) return
        // Virtual phones skip pictures because they are slow at everything.
        if (RawDeveloper.VIRTUAL) return
        val now = curveNotes.getInt(easeKey, 0)
        if (now == GAVE_UP) return
        val next = now + 1
        // Nothing helped, so go back to the clean picture rather than lose both.
        if (next > 2) { rememberEase(GAVE_UP); open(); return }
        rememberEase(next)
        if (next == 1) say("The camera was skipping frames here, so Halflight cleans up less grain in this mode.")
        open()
    }

    /** Tries a simpler way to get a picture before giving up. */
    private fun fallBack(why: String) {
        val l = lens ?: return
        when {
            source != sourcesFor(l).first() && !highSpeed -> {
                triedSources += source
                say("${source.label} didn't start on this lens, so Halflight went back to ${sourcesFor(l).first().label}.")
                settings = settings.copy(source = sourcesFor(l).first())
                open()
            }
            settings.steadyElectronic -> { settings = settings.copy(steadyElectronic = false); open() }
            settings.fps > 30 -> {
                say("${settings.fps} frames didn't start here, so Halflight went back to 30.")
                settings = settings.copy(fps = 30); open()
            }
            settings.res != Res.FHD && Res.FHD in sizesFor(l) -> {
                say("${settings.res.label} didn't start here, so Halflight went to 1080p.")
                settings = settings.copy(res = Res.FHD); open()
            }
            !dropLens(l) -> say(why)
        }
    }

    /** Applies new settings, restarting only the parts that have to change. */
    fun change(block: (Settings) -> Settings) {
        val old = settings
        var new = block(old)
        if (new == old) return
        if (recording) {
            // These would break the take in progress.
            new = new.copy(lensKey = old.lensKey, res = old.res, fps = old.fps, source = old.source, codec = old.codec, mbps = old.mbps,
                allIntra = old.allIntra, slowTo = old.slowTo, bake = old.bake, lookId = if (old.bake) old.lookId else new.lookId,
                steadyElectronic = old.steadyElectronic, sound = old.sound, micSource = old.micSource, micDevice = old.micDevice)
        }
        if (new.fps != old.fps || new.mainsHz != old.mainsHz) {
            if (new.naturalShutter) new = new.copy(shutterNs = Exposure.naturalShutter(new.fps, new.mainsHz))
            else new = new.copy(shutterNs = minOf(new.shutterNs, Exposure.SECOND / new.fps))
        }
        settings = new
        if (new.lensKey != old.lensKey) { focusArea = null; settings = settings.copy(zoom = 1f) }
        if (new.source != old.source || new.lensKey != old.lensKey || new.res != old.res) triedSources.clear()
        val reopen = new.lensKey != old.lensKey || new.res != old.res || new.fps != old.fps || new.source != old.source || new.steadyElectronic != old.steadyElectronic
        if (reopen) open() else push()
        if (old.autoFocus && !new.autoFocus) checkFocusMoves()
        if (new.sound != old.sound || new.micSource != old.micSource || new.micDevice != old.micDevice) startSound()
        sound.gainDb = new.gainDb.toFloat()
        pushView()
        if (privateFolder == null) settings.save(context)
        ui?.onStatus()
    }

    // Exposure, colour and focus

    private fun shot(): Shot {
        val s = settings
        val l = lens
        val white = if (!s.autoWhite && l != null) byHand(l, s) else null
        val parts = if (l != null && !highSpeed) split(if (s.autoIso) autoIsoNow else s.iso.coerceIn(isoRange()), l) else null
        renderer.gain = parts?.third ?: 1f
        return Shot(
            manualExposure = !highSpeed,
            iso = parts?.first ?: 400, boost = parts?.second ?: 100,
            shutterNs = if (s.autoIso) autoShutterNow else s.shutterNs,
            evThirds = s.evThirds,
            autoWhite = s.autoWhite, lockWhite = s.autoWhite && s.holdWhite && recording,
            gains = white?.gains, matrix = white?.matrix,
            diopters = if (s.autoFocus) null else s.diopters,
            focusArea = if (s.autoFocus) focusArea else null,
            zoom = s.zoom, torch = torch, steadyLens = s.steadyLens, sharpen = s.sharpen, cleanNoise = s.cleanNoise, ease = ease,
        )
    }

    /** What auto white balance last chose on each lens that hides its colour measurements. */
    private val anchors = HashMap<String, WhiteBalance.Anchor>()

    // Kept between runs, for people who leave white balance on a number.
    private fun saveAnchors() {
        val e = curveNotes.edit()
        for ((k, a) in anchors) e.putString("white $k", (a.gains.toList() + a.matrix.toList() + a.kelvin).joinToString(" "))
        e.apply()
    }

    private fun loadAnchors() {
        for ((k, v) in curveNotes.all) if (k.startsWith("white ") && v is String) runCatching {
            val n = v.split(" ").map { it.toDouble() }
            anchors[k.removePrefix("white ")] = WhiteBalance.Anchor(FloatArray(4) { n[it].toFloat() }, DoubleArray(9) { n[4 + it] }, n[13].toInt())
        }
    }

    /** The ISO the app is asking for, which the camera may not follow. */
    val askedIso: Int get() = if (settings.autoIso) autoIsoNow else settings.iso

    private fun hidesColour(l: Lens) = l.sensorColor === SensorColor.GENERIC || !l.sensorColor.usable

    private fun byHand(l: Lens, s: Settings): WhiteBalance.Result {
        val a = if (hidesColour(l)) anchors[l.key] else null
        return if (a != null) WhiteBalance.from(a, s.kelvin, s.tint) else WhiteBalance.compute(s.kelvin, s.tint, l.sensorColor)
    }

    private fun push() { if (streaming) engine.update(shot()) }

    fun setTorch(on: Boolean) { torch = on; push(); ui?.onStatus() }

    /** Focus on a spot given in sensor space, 0 to 1 each way. Null goes back to following. */
    fun focusAt(u: Float, v: Float) {
        val l = lens ?: return
        if (!settings.autoFocus) return
        val a = l.activeArray
        val want = size.width.toFloat() / size.height
        val have = a.width().toFloat() / a.height()
        val w = if (have > want) a.height() * want else a.width().toFloat()
        val h = if (have > want) a.height().toFloat() else a.width() / want
        val x = a.left + (a.width() - w) / 2 + u * w
        val y = a.top + (a.height() - h) / 2 + v * h
        val r = (w * 0.06f)
        focusArea = Rect((x - r).toInt().coerceAtLeast(0), (y - r).toInt().coerceAtLeast(0),
            (x + r).toInt().coerceAtMost(a.right - 1), (y + r).toInt().coerceAtMost(a.bottom - 1))
        push()
        ui?.onStatus()
    }

    private val focusStuck = mutableSetOf<String>()

    /** Where the phone never said the lens can be moved by hand, make sure that it did. */
    private fun checkFocusMoves() {
        val l = lens ?: return
        if (!l.focusUnlisted || privateFolder != null) return
        main.postDelayed({
            val want = settings.diopters
            if (lens === l && streaming && !settings.autoFocus && rack == null && kotlin.math.abs(liveDiopters - want) > 0.3f + want * 0.2f && focusStuck.add(l.key)) {
                say("This lens may be ignoring manual focus. Tap the picture to focus instead.")
            }
        }, 1500)
    }

    fun followFocus() { focusArea = null; push(); ui?.onStatus() }

    private var rack: Runnable? = null
    val racking: Boolean get() = rack != null

    /** Moves focus smoothly from where it is to [to], the way a focus puller would. */
    fun rackFocus(to: Float, millis: Long) {
        val l = lens ?: return
        if (!l.manualFocus) return
        rack?.let { main.removeCallbacks(it) }
        val from = if (settings.autoFocus) liveDiopters else settings.diopters
        settings = settings.copy(autoFocus = false, diopters = from)
        val t0 = android.os.SystemClock.uptimeMillis()
        val step = object : Runnable {
            override fun run() {
                val t = ((android.os.SystemClock.uptimeMillis() - t0).toFloat() / millis).coerceIn(0f, 1f)
                val e = t * t * (3 - 2 * t)
                settings = settings.copy(diopters = from + (to - from) * e)
                push()
                ui?.onStatus()
                if (t < 1f) main.postDelayed(this, 25) else rack = null
            }
        }
        rack = step
        main.post(step)
    }

    // The view

    fun lookLut(): CubeLut? = if (settings.lookId == CUSTOM) customLut else Look.byId(settings.lookId)?.let { l -> lookLuts.getOrPut(l.id) { l.toLut() } }

    fun setPunchIn(zoom: Float, x: Float, y: Float) { punchIn = zoom; punchX = x; punchY = y; pushView() }

    /** Clockwise turn that puts the sensor picture upright for the way the phone is held. */
    fun turn(): Int {
        val l = lens ?: return 90
        return if (l.front) (l.sensorOrientation + displayDegrees) % 360 else (l.sensorOrientation - displayDegrees + 360) % 360
    }

    private fun pushView() {
        val s = settings
        renderer.setView(
            ViewState(
                lut = if ((s.bake || s.showLook) && !highSpeed) lookLut() else null,
                peaking = s.peaking, zebra = s.zebra, falseColor = s.falseColor,
                zoom = punchIn, centerX = punchX, centerY = punchY, turn = turn(), mirror = lens?.front == true,
            ),
        )
    }

    fun importLut(text: String) {
        customLut = CubeLut.parse(text)
        File(context.filesDir, "custom.cube").writeText(text)
        change { it.copy(lookId = CUSTOM) }
        pushView()
    }

    val customName: String? get() = customLut?.title

    private fun loadCustomLut() {
        val f = File(context.filesDir, "custom.cube")
        if (f.exists()) customLut = runCatching { CubeLut.parse(f.readText()) }.getOrNull()
    }

    // Recording

    fun freeBytes(): Long = runCatching { StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(0L)

    fun minutesLeft(): Int = ((freeBytes() - RESERVE).coerceAtLeast(0) / (settings.mbps * 1_000_000L / 8 * 60)).toInt()

    fun toggleRecording() { if (recording) stopRecording() else startRecording() }

    fun startRecording(): Boolean {
        if (recording || busy) return false
        val l = lens
        if (!streaming || l == null) { say("The camera isn't ready yet."); return false }
        if (freeBytes() < RESERVE) { say("There isn't enough free space to record."); return false }
        val s = settings
        val playback = if (s.slowTo in 1 until s.fps) s.slowTo else s.fps
        // Slow motion has no usable sound.
        val withSound = s.sound && playback == s.fps && !highSpeed && !alwaysDirect && Permissions.hasMic(context)
        val name = "HL_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + "_${s.fps}p" + if (s.bake) "" else "_LOG"
        val turn = turn()
        var problem = "The encoder didn't start."
        // From the best choice down to one every phone can do.
        // Above 60 frames only the camera itself can feed the encoder fast enough, and it sends 8 bits.
        val direct = highSpeed || alwaysDirect
        slowestReset()
        for (codec in (if (direct) listOf(Codec.HEVC, Codec.AVC) else listOf(s.codec, Codec.HEVC, Codec.AVC).distinct())) {
            if (codec !in codecs() && codec != Codec.AVC) continue
            val enc = probe.encoder(codec.mime, codec.tenBit, size)
            if (enc == null && codec != Codec.AVC) continue
            val spec = VideoSpec(codec.mime, enc?.name, size, s.fps, playback, minOf(s.mbps * 1_000_000L * (if (direct) s.fps / playback else 1), (enc?.maxBitrate ?: Int.MAX_VALUE).toLong()).toInt(), codec.tenBit, s.allIntra, direct)
            val writer = ClipWriter(context, name, turn, withSound, privateFolder)
            try {
                recorder = Recorder(renderer, if (withSound) sound else null, writer, spec, if (s.bake) lookLut() else null, l.realtimeClock) { m ->
                    main.post { broke(codec, m) }
                }
                if (direct) feedEncoder(recorder!!.surface)
                else if (codec != s.codec) say("${s.codec.label} didn't start, so this clip is ${codec.label}.")
                push()
                watch()
                ui?.onStatus()
                return true
            } catch (e: Exception) {
                Log.w(TAG, "encoder ${codec.label}", e)
                problem = e.message ?: problem
                writer.close()
            }
        }
        say(problem)
        return false
    }

    private fun slowestReset() { renderer.slowestMs = 0L; renderer.drawnNs = 0L; renderer.drawn = 0; cameraGaps = 0; lastStamp = 0L }

    /** Restarts the camera with the encoder as a second place to write. Null goes back to the screen alone. */
    private fun feedEncoder(surface: Surface?) {
        val s = session ?: return
        engine.pause()
        engine.start(if (surface == null) s else s.copy(surfaces = s.surfaces + surface), shot())
    }

    /** Pictures the camera itself skipped in this take, going by its own clock. */
    @Volatile var cameraGaps = 0
        private set
    private var lastStamp = 0L

    /** An encoder stopped by itself. If it never wrote anything, the take starts over with the next one. */
    private fun broke(codec: Codec, why: String) {
        val r = recorder ?: return
        val early = r.bytes == 0L && codec != Codec.AVC
        if (early) badCodecs += codec else say(why)
        stopRecording(startAgain = early)
    }

    private fun watch() {
        main.postDelayed({
            if (recording) {
                if (freeBytes() < RESERVE / 2) { say("Storage is nearly full, so recording stopped."); stopRecording() } else watch()
            }
        }, 2000)
    }

    fun stopRecording() = stopRecording(startAgain = false)

    private fun stopRecording(startAgain: Boolean) {
        val r = recorder ?: return
        recorder = null
        busy = true
        push()
        ui?.onStatus()
        val dropped = r.dropped
        val frames = r.frames
        val direct = r.spec.direct
        val work = Runnable {
            // The camera must let go of the encoder before the encoder closes.
            if (direct) engine.pause()
            val clips = runCatching { r.stop() }.onFailure { Log.e(TAG, "stop", it) }.getOrDefault(emptyList())
            main.post {
                busy = false
                if (direct && active) feedEncoder(null)
                if (startAgain && active) { startRecording(); return@post }
                if (clips.isEmpty()) say("That clip came out empty, so nothing was saved.")
                else if (dropped > 0 && dropped * 200 > frames) say("$dropped of $frames frames were late. Try a lower size or frame rate.")
                ui?.onClips(clips)
                if (tooMuch) easeOff()
                ui?.onStatus()
            }
        }
        // When the app is closing, the file must be finished before the camera goes away.
        if (io.isShutdown) work.run() else io.submit(work).also { if (!active) runCatching { it.get() } }
    }

    // Reports from the camera and the renderer, on their own threads

    override fun onStreaming() {
        main.post {
            streaming = true
            lens?.let { worked += it.key }
            push()
            watchForPicture()
            ui?.onStatus()
        }
    }

    private var lastPictureAt = 0L

    /** Some phones accept a mode and then send nothing, so a silent mode counts as one that failed. */
    private fun watchForPicture() {
        val opened = openedAt
        main.postDelayed({
            if (active && streaming && openedAt == opened && lastPictureAt < opened) {
                Log.w(TAG, "no picture after $pictureWait ms from ${source.label}, drawing at ${renderer.where()}")
                streaming = false
                fallBack("The camera opened but sent no picture. Close other camera apps and try again.")
                ui?.onStatus()
            }
        }, pictureWait)
    }

    override fun onFrameInfo(info: FrameInfo) {
        renderer.onFrameInfo(info)
        synchronized(exposures) {
            exposures[exposureAt] = info.iso * info.shutterNs / 100 * info.boost
            exposureTimes[exposureAt] = info.timestamp
            exposureAt = (exposureAt + 1) % exposures.size
        }
        var missing = 0
        if (lastStamp != 0L && info.frameDurationNs > 0 && info.timestamp - lastStamp > info.frameDurationNs * 3 / 2) {
            cameraGaps++
            missing = ((info.timestamp - lastStamp + info.frameDurationNs / 2) / info.frameDurationNs - 1).toInt().coerceIn(1, 60)
        }
        // The first moments after opening are always rough, and say nothing about the mode.
        if (!highSpeed && openFor > 1500 && !tooMuch && skips.picture(missing)) {
            tooMuch = true
            main.post { if (!recording) easeOff() }
        }
        lastStamp = info.timestamp
        lastInfo = info
        liveIso = if (highSpeed) info.iso else (info.iso * info.boost / 100f * renderer.gain).toInt()
        if (info.askedIso > info.iso * 1.08f && info.iso > 0) {
            // Give the camera time to catch up before deciding that this is as far as it goes.
            if (++capMisses == 12) main.post { lens?.let { isoCaps["${it.key} ${source.name}"] = info.iso; push() } }
        } else capMisses = 0
        liveShutter = info.shutterNs
        liveDiopters = info.diopters
        focusState = if (info.focused) 2 else if (info.focusing) 1 else 0
        if (source == Source.LOG && info.tonemapMode > 0) {
            if (++curveMisses == 20) main.post { ignoresCurve() }
        } else curveMisses = 0
        val g = info.gains
        val l = lens
        if (g != null && l != null && settings.autoWhite && g[1] > 0) {
            // Working this out takes a search, so a few times a second is plenty.
            if (whiteCount++ % 15 == 0) {
                val k = WhiteBalance.estimate((g[0] / g[1]).toDouble(), (g[3] / g[1]).toDouble(), l.sensorColor)
                liveKelvin = k
                val m = info.matrix
                if (m != null && hidesColour(l)) main.post { if (settings.autoWhite && lens === l) anchors[l.key] = WhiteBalance.Anchor(g.copyOf(), m.copyOf(), k) }
            }
        }
    }

    private fun ignoresCurve() {
        if (source != Source.LOG) return
        lens?.let { curveIgnored += it.key }
        curveNotes.edit().putStringSet(curveKey, curveIgnored.toSet()).apply()
        Log.w(TAG, "the log curve isn't in the picture")
        say("This lens ignores the log curve, so Halflight makes the log picture itself.")
        if (!recording) open()
    }

    private var tooDark = 0

    /**
     * Some cameras say they used the curve and didn't. The curve lifts black to 0.09, so a picture
     * with darker parts than half of that can't have been through it.
     */
    private fun checkCurve(m: Meter) {
        if (source != Source.LOG || recording || lens?.logInCamera != true) { tooDark = 0; return }
        val deep = m.histogram.take(Meter.BINS / 22).sum()
        tooDark = if (deep * 100 > m.histogram.sum()) tooDark + 1 else 0
        if (tooDark == 5) { tooDark = 0; ignoresCurve() }
    }

    private var whiteCount = 0

    override fun onCameraError(message: String, fatal: Boolean) {
        main.post {
            streaming = false
            if (!active) return@post
            if (fatal) {
                if (recording) stopRecording()
                if (lens?.let { dropLens(it) } != true) say(message)
            } else if (recorder?.spec?.direct == true) {
                // The camera wouldn't feed the encoder at this speed. The picture on screen comes back by itself.
                say("${settings.fps} frames didn't start here. Try 60, played back slowly.")
                streaming = true
                stopRecording()
            } else fallBack(message)
            ui?.onStatus()
        }
    }

    override fun onMeter(m: Meter) {
        val e = synchronized(exposures) {
            // The frame's own settings if they are known, or else the ones from a few frames back.
            val i = exposureTimes.indices.minByOrNull { kotlin.math.abs(exposureTimes[it] - m.timestamp) } ?: 0
            if (kotlin.math.abs(exposureTimes[i] - m.timestamp) < 2_000_000) exposures[i]
            else exposures[(exposureAt - 4 + exposures.size) % exposures.size]
        }
        main.post {
            lastPictureAt = android.os.SystemClock.elapsedRealtime()
            checkCurve(m)
            if (settings.autoIso && streaming && !highSpeed && e > 0) expose(m, (e * m.gain.toDouble()).toLong())
            ui?.onMeter(m)
        }
    }

    private fun expose(m: Meter, frameExposure: Long) {
        val l = lens ?: return
        val s = settings
        val range = isoRange()
        val top = s.maxAutoIso.coerceIn(range.first, range.last)
        // Settle fast just after opening, then gently, so a take never pumps.
        val fresh = android.os.SystemClock.elapsedRealtime() - openedAt < 1500
        val next = auto.next(m.light, m.clipped, frameExposure.toDouble(), s.evThirds / 3.0, s.shutterNs,
            AutoExposure.Limits(range.first, top, l.shutterMin, s.fastShutter), if (fresh) 0.6 else if (recording) 0.10 else 0.18)
        overBy = next.overBy
        exposedFor = l.key
        if (next.iso != autoIsoNow || next.shutter != autoShutterNow) {
            autoIsoNow = next.iso
            autoShutterNow = next.shutter
            push()
        }
    }

    override fun onRate(fps: Float) { measuredFps = fps; main.post { ui?.onStatus() } }
    override fun onRenderError(message: String) { main.post { say("The picture couldn't be drawn. $message") } }

    private fun say(text: String) { Log.i(TAG, text); ui?.onMessage(text) }

    companion object {
        private const val TAG = "Halflight"
        const val CUSTOM = "custom"
        private const val RESERVE = 400_000_000L
        /** Long enough for a phone, and stretched by tests on machines with no graphics chip. */
        var pictureWait = 6000L
        /** Automatic ISO still stops at the setting. This is as far as anyone can turn it by hand. */
        private const val MOST_ISO = 6400
        /** No step helped this mode. */
        const val GAVE_UP = -1
        /** Lets tests film a tiny picture on machines with no graphics chip. */
        var testSize: Size? = null
        /** Lets tests try the slow motion route on a camera that has no slow motion. */
        var alwaysDirect = false
    }
}
