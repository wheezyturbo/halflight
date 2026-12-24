package io.github.wheezyturbo.halflight

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.wheezyturbo.halflight.camera.DeviceProbe
import io.github.wheezyturbo.halflight.camera.Lens
import io.github.wheezyturbo.halflight.camera.Source
import io.github.wheezyturbo.halflight.core.Exposure
import io.github.wheezyturbo.halflight.core.HalfLog
import io.github.wheezyturbo.halflight.core.Look
import io.github.wheezyturbo.halflight.core.Timecode
import io.github.wheezyturbo.halflight.gl.Meter
import io.github.wheezyturbo.halflight.record.Clip
import io.github.wheezyturbo.halflight.record.SoundInput
import io.github.wheezyturbo.halflight.ui.*
import io.github.wheezyturbo.halflight.update.Updater
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : Activity(), Controller.Ui, SurfaceHolder.Callback, SensorEventListener {
    private enum class Dial(val title: String) {
        SHUTTER("SHUTTER"), ISO("ISO"), BRIGHT("BRIGHT"), WHITE("WHITE"), TINT("TINT"), FOCUS("FOCUS"), ZOOM("ZOOM")
    }

    private var made: Controller? = null
    val control: Controller get() = made!!
    private lateinit var root: FrameLayout
    private lateinit var stage: Stage
    private lateinit var picture: SurfaceView
    private lateinit var overlay: Overlay
    private lateinit var ruler: Ruler
    private lateinit var record: RecordButton
    private lateinit var thumb: ClipThumb
    private lateinit var message: TextView
    private lateinit var sheet: Sheet
    private val chips = LinkedHashMap<Dial, Chip>()
    private val tools = LinkedHashMap<String, IconButton>()
    private lateinit var marks: List<Chip>
    private var dial = Dial.BRIGHT
    private var loupe = false
    private var markA: Float? = null
    private var markB: Float? = null
    private var lastClip: Uri? = null
    private var asked = false
    private var check: PhoneCheck? = null
    private var checkReport: String? = null
    private var intro: View? = null
    private var updates: Updater? = null
    val updater: Updater? get() = updates

    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private val turned = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) = Unit
        override fun onDisplayChanged(id: Int) { made?.setDisplayDegrees(degrees()) }
    }

    @Suppress("DEPRECATION")
    private fun degrees(): Int = when (if (Build.VERSION.SDK_INT >= 30) display?.rotation else windowManager.defaultDisplay.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            else WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        root = FrameLayout(this).apply { setBackgroundColor(Ink.NIGHT) }
        setContentView(root)
        try {
            made = Controller(this)
        } catch (e: Exception) {
            Log.e(TAG, "start", e)
            root.addView(label("Halflight couldn't start on this phone.\n\n${e.message}", 16f).apply { setPadding(dp(32), dp(64), dp(32), dp(32)) })
            return
        }
        build()
        updates = Updater(applicationContext, BuildConfig.UPDATES, { control.recording || control.busy || check != null },
            { ask -> runCatching { startActivity(ask) }.onFailure { Log.w(TAG, "install screen", it) } }, ::onUpdate)
        if (!control.settings.introDone) showIntro()
        findLastClip()
    }

    private fun build() {
        stage = Stage(this)
        picture = SurfaceView(this).apply { holder.addCallback(this@MainActivity); contentDescription = "Viewfinder" }
        overlay = Overlay(this)
        ruler = Ruler(this).apply {
            listener = object : Ruler.Listener {
                override fun onPick(index: Int) = pick(index)
                override fun onAuto() = toggleAuto(dial)
            }
        }
        record = RecordButton(this).apply { setOnClickListener { control.toggleRecording() } }
        thumb = ClipThumb(this).apply { setOnClickListener { playLast() } }
        message = label("", 14f, Ink.TEXT, medium = true).apply {
            gravity = Gravity.CENTER
            background = rounded(Ink.PANEL, dp(14f))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setOnClickListener { visibility = View.GONE }
        }
        sheet = Sheet(this) { refresh() }

        fun tool(key: String, icon: Icon, name: String, teach: String?, tap: () -> Unit) {
            tools[key] = IconButton(this, icon, name).apply {
                setOnClickListener { tap() }
                teach?.let { t -> setOnLongClickListener { teach(t); true } }
            }
        }
        tool("look", Icon.LOOK, "Look", "LOOK") { openLooks() }
        tool("peak", Icon.PEAK, "Focus outline", "PEAK") { control.change { it.copy(peaking = !it.peaking) } }
        tool("zebra", Icon.ZEBRA, "Zebra stripes", "ZEBRA") { control.change { it.copy(zebra = !it.zebra, falseColor = false) } }
        tool("false", Icon.FALSE, "Exposure colours", "FALSE") { control.change { it.copy(falseColor = !it.falseColor, zebra = false) } }
        tool("scope", Icon.SCOPE, "Scopes", null) { control.change { it.copy(scope = Scope.entries[(it.scope.ordinal + 1) % Scope.entries.size]) }; toast(control.settings.scope.label) }
        tool("frame", Icon.FRAME, "Frame guide", null) { control.change { it.copy(guide = Guide.entries[(it.guide.ordinal + 1) % Guide.entries.size]) }; toast("Guide: ${control.settings.guide.label}") }
        tool("loupe", Icon.LOUPE, "Zoom in to check focus", null) { setLoupe(!loupe, 0.5f, 0.5f) }
        tool("torch", Icon.TORCH, "Light", null) { control.setTorch(!control.torch) }

        for (d in Dial.entries) chips[d] = Chip(this, d.title).apply {
            setOnClickListener { if (dial == d && hasAuto(d)) toggleAuto(d) else { dial = d; refresh() } }
            setOnLongClickListener { teach(d.title); true }
        }
        marks = listOf(Chip(this, "MARK A"), Chip(this, "MARK B"))
        marks[0].setOnClickListener { goTo(markA, true) }
        marks[1].setOnClickListener { goTo(markB, false) }
        marks[0].setOnLongClickListener { markA = null; goTo(null, true); true }
        marks[1].setOnLongClickListener { markB = null; goTo(null, false); true }

        stage.picture = picture
        stage.overlay = overlay
        stage.tools = tools.values.toList()
        stage.chips = chips.values.toList()
        stage.ruler = ruler
        stage.record = record
        stage.thumb = thumb
        stage.settings = IconButton(this, Icon.SLIDERS, "Settings", shaded = false).apply { setOnClickListener { openSettings() } }
        stage.ideas = IconButton(this, Icon.IDEA, "Shot ideas", shaded = false).apply { setOnClickListener { openIdeas() } }
        stage.marks = marks
        stage.message = message
        stage.sheet = sheet
        for (v in listOf(picture, overlay) + stage.tools + stage.chips + ruler + record + thumb + stage.settings + stage.ideas + marks + message) stage.addView(v)
        buildLenses()
        stage.addView(sheet)
        root.addView(stage)
        touch()
    }

    private fun buildLenses() {
        val c = control
        stage.lenses.forEach { stage.removeView(it) }
        val at = stage.indexOfChild(message)
        stage.lenses = if (c.lenses().size < 2) emptyList() else c.lenses().map { l ->
            LensButton(this).apply {
                label = l.label(c.probe.main)
                tag = l.key
                setOnClickListener {
                    if (c.recording) toast("Stop recording to change lens.") else { setLoupe(false, 0.5f, 0.5f); markA = null; markB = null; c.change { it.copy(lensKey = l.key) } }
                }
            }
        }
        stage.lenses.forEach { stage.addView(it, at) }
    }

    // Touching the picture

    @SuppressLint("ClickableViewAccessibility")
    private fun touch() {
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!control.settings.autoFocus) { toast("Focus is set by hand. Press A on Focus to tap for focus."); return true }
                val x = e.x / overlay.width
                val y = e.y / overlay.height
                overlay.focus = x to y
                val (u, v) = toSensor(x, y)
                control.focusAt(u, v)
                dial = Dial.FOCUS
                refresh()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean { setLoupe(!loupe, e.x / overlay.width, e.y / overlay.height); return true }
            override fun onLongPress(e: MotionEvent) { if (overlay.focus != null) { overlay.focus = null; control.followFocus(); toast("Focus follows the scene again.") } }
        })
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val l = control.lens ?: return true
                control.change { it.copy(zoom = (it.zoom * d.scaleFactor).coerceIn(1f, minOf(l.zoomMax, MAX_ZOOM).coerceAtLeast(1f))) }
                return true
            }
        })
        overlay.setOnTouchListener { _, e -> pinch.onTouchEvent(e); if (!pinch.isInProgress) taps.onTouchEvent(e); true }
    }

    /** From a place on the screen to the same place on the sensor. */
    private fun toSensor(x: Float, y: Float): Pair<Float, Float> {
        var a = if (control.lens?.front == true) 1 - x else x
        var b = y
        if (loupe) { a = loupeX + (a - 0.5f) / LOUPE; b = loupeY + (b - 0.5f) / LOUPE }
        return when (control.turn()) { 90 -> b to 1 - a; 180 -> 1 - a to 1 - b; 270 -> 1 - b to a; else -> a to b }
    }

    private var loupeX = 0.5f
    private var loupeY = 0.5f

    private fun setLoupe(on: Boolean, x: Float, y: Float) {
        loupe = on
        val half = 0.5f / LOUPE
        loupeX = (if (control.lens?.front == true) 1 - x else x).coerceIn(half, 1 - half)
        loupeY = y.coerceIn(half, 1 - half)
        control.setPunchIn(if (on) LOUPE else 1f, if (on) loupeX else 0.5f, if (on) loupeY else 0.5f)
        refresh()
    }

    // The scale and the row of settings

    private fun hasAuto(d: Dial) = d == Dial.SHUTTER || d == Dial.ISO || d == Dial.WHITE || d == Dial.FOCUS

    private fun toggleAuto(d: Dial) {
        val c = control
        when (d) {
            Dial.SHUTTER -> c.change { it.copy(naturalShutter = !it.naturalShutter, shutterNs = if (!it.naturalShutter) Exposure.naturalShutter(it.fps, it.mainsHz) else it.shutterNs) }
            Dial.ISO -> c.change {
                if (it.autoIso) it.copy(autoIso = false, iso = c.liveIso.takeIf { v -> v > 0 } ?: it.iso,
                    shutterNs = c.liveShutter.takeIf { v -> v > 0 } ?: it.shutterNs, naturalShutter = it.naturalShutter && abs(c.liveShutter - it.shutterNs) < it.shutterNs / 20)
                else it.copy(autoIso = true)
            }
            Dial.WHITE -> c.change { if (it.autoWhite) it.copy(autoWhite = false, kelvin = c.liveKelvin.takeIf { k -> k > 0 }?.let { k -> k / 100 * 100 } ?: it.kelvin, tint = 0) else it.copy(autoWhite = true) }
            Dial.FOCUS -> {
                overlay.focus = null
                c.followFocus()
                c.change { if (it.autoFocus) it.copy(autoFocus = false, diopters = c.liveDiopters) else it.copy(autoFocus = true) }
            }
            else -> Unit
        }
        refresh()
    }

    private fun kelvins() = (20..100).map { it * 100 }
    private fun tints() = (-50..50 step 2).toList()
    private fun focusSteps(l: Lens?): List<Float> = List(61) { (l?.focusReach ?: 0f) * (it / 60f).pow(1.7f) }
    private fun zooms(l: Lens?): List<Float> {
        val top = minOf(l?.zoomMax ?: 1f, MAX_ZOOM)
        return generateSequence(1f) { (it * 1.05f) }.takeWhile { it <= top * 1.001f }.toList().ifEmpty { listOf(1f) }
    }

    private fun distance(d: Float): String = when {
        d < 0.05f -> "Far"
        d < 1f -> "%.1f m".format(Locale.ROOT, 1 / d)
        else -> "${(100 / d).roundToInt()} cm"
    }

    private fun shutters(): List<Long> {
        val l = control.lens
        val s = control.settings
        return Exposure.shutterStops(s.fps, s.mainsHz, l?.shutterMin ?: 100_000, l?.shutterMax ?: 1_000_000_000)
    }

    private fun isos() = control.isoRange().let { Exposure.isoStops(it.first, it.last) }

    private fun pick(i: Int) {
        val c = control
        when (dial) {
            Dial.SHUTTER -> shutters().getOrNull(i)?.let { v -> c.change { it.copy(shutterNs = v, naturalShutter = false) } }
            Dial.ISO -> isos().getOrNull(i)?.let { v -> c.change { it.copy(iso = v, autoIso = false, shutterNs = if (it.autoIso && c.liveShutter > 0) c.liveShutter else it.shutterNs) } }
            Dial.BRIGHT -> c.change { it.copy(evThirds = i - 9) }
            Dial.WHITE -> kelvins().getOrNull(i)?.let { v -> c.change { it.copy(kelvin = v, autoWhite = false) } }
            Dial.TINT -> tints().getOrNull(i)?.let { v -> c.change { it.copy(tint = v, autoWhite = false, kelvin = if (it.autoWhite && c.liveKelvin > 0) c.liveKelvin else it.kelvin) } }
            Dial.FOCUS -> focusSteps(c.lens).getOrNull(i)?.let { v -> overlay.focus = null; c.change { it.copy(diopters = v, autoFocus = false) } }
            Dial.ZOOM -> zooms(c.lens).getOrNull(i)?.let { v -> c.change { it.copy(zoom = v) } }
        }
    }

    private fun goTo(saved: Float?, a: Boolean) {
        val c = control
        val l = c.lens ?: return
        if (!l.manualFocus) return
        if (saved == null) {
            val now = if (c.settings.autoFocus) c.liveDiopters else c.settings.diopters
            if (a) markA = now else markB = now
            toast("Mark ${if (a) "A" else "B"} saved at ${distance(now)}. Tap to glide there, hold to save again.")
        } else c.rackFocus(saved, 900)
        refresh()
    }

    private fun <T> nearest(list: List<T>, by: (T) -> Double): Int = list.indices.minByOrNull { abs(by(list[it])) } ?: 0

    private fun refresh() {
        val c = made ?: return
        val s = c.settings
        val l = c.lens
        val live = c.streaming
        val shutter = if (live && c.liveShutter > 0 && s.autoIso) c.liveShutter else s.shutterNs
        val iso = if (live && c.liveIso > 0 && s.autoIso) c.liveIso else s.iso
        val dist = if (s.autoFocus) (if (c.focusArea != null) "Held" else "Follow") else distance(s.diopters)
        val values = mapOf(
            Dial.SHUTTER to Exposure.shutterLabel(shutter), Dial.ISO to "$iso",
            Dial.BRIGHT to thirds(s.evThirds), Dial.WHITE to "${if (s.autoWhite && c.liveKelvin > 0) c.liveKelvin else s.kelvin}K",
            Dial.TINT to if (s.autoWhite) "0" else "%+d".format(Locale.ROOT, s.tint).replace("+0", "0"), Dial.FOCUS to dist, Dial.ZOOM to "%.1f×".format(Locale.ROOT, s.zoom),
        )
        val fixedFocus = l != null && !l.manualFocus
        for ((d, chip) in chips) chip.show(
            if (d == Dial.FOCUS && fixedFocus) "Fixed" else values.getValue(d),
            when (d) { Dial.SHUTTER -> s.naturalShutter; Dial.ISO -> s.autoIso; Dial.WHITE -> s.autoWhite; Dial.FOCUS -> s.autoFocus && !fixedFocus; else -> false },
            d == dial, alert = d == Dial.SHUTTER && s.autoIso && c.overBy > 0.3 && live,
        )
        val auto = if (hasAuto(dial) && !(dial == Dial.FOCUS && fixedFocus)) "A" else null
        when (dial) {
            Dial.SHUTTER -> shutters().let { v -> ruler.show(dial.title, v.map(Exposure::shutterLabel), nearest(v) { kotlin.math.log2(it.toDouble() / s.shutterNs) }, "", auto, s.naturalShutter) }
            Dial.ISO -> isos().let { v -> ruler.show(dial.title, v.map { "$it" }, nearest(v) { kotlin.math.log2(it.toDouble() / iso.coerceAtLeast(1)) }, "", auto, s.autoIso) }
            Dial.BRIGHT -> ruler.show(dial.title, (-9..9).map(::thirds), s.evThirds + 9, "", null, false)
            Dial.WHITE -> kelvins().let { v -> val k = if (s.autoWhite && c.liveKelvin > 0) c.liveKelvin else s.kelvin; ruler.show(dial.title, v.map { "$it" }, nearest(v) { (it - k).toDouble() }, "", auto, s.autoWhite) }
            Dial.TINT -> tints().let { v -> ruler.show(dial.title, v.map { if (it > 0) "+$it" else "$it" }, nearest(v) { (it - if (s.autoWhite) 0 else s.tint).toDouble() }, "", null, false) }
            Dial.FOCUS -> if (fixedFocus) ruler.show(dial.title, emptyList(), 0, "Fixed", null, false) else {
                val now = if (s.autoFocus) c.liveDiopters else s.diopters
                focusSteps(l).let { v -> ruler.show(dial.title, v.map(::distance), nearest(v) { (it - now).toDouble() }, "", auto, s.autoFocus) }
            }
            Dial.ZOOM -> zooms(l).let { v -> ruler.show(dial.title, v.map { "%.1f×".format(Locale.ROOT, it) }, nearest(v) { (it - s.zoom).toDouble() }, "", null, false) }
        }
        val showMarks = dial == Dial.FOCUS && !fixedFocus && !sheet.isOpen
        marks.forEach { it.visibility = if (showMarks) View.VISIBLE else View.GONE; it.background = it.background ?: rounded(Ink.SHADE, dp(12f)) }
        marks[0].show(markA?.let(::distance) ?: "Save", false, false)
        marks[1].show(markB?.let(::distance) ?: "Save", false, false)

        tools.getValue("look").on = false
        tools.getValue("peak").on = s.peaking
        tools.getValue("zebra").on = s.zebra
        tools.getValue("false").on = s.falseColor
        tools.getValue("scope").on = s.scope != Scope.OFF
        tools.getValue("frame").on = s.guide != Guide.OFF
        tools.getValue("loupe").on = loupe
        tools.getValue("torch").let { it.on = c.torch; it.visibility = if (l?.hasFlash == true) View.VISIBLE else View.GONE }
        if (stage.lenses.size > 1 && stage.lenses.map { it.tag } != c.lenses().map { it.key }) buildLenses()
        stage.lenses.forEach { it.isSelected = it.tag == l?.key }

        record.recording = c.recording
        record.isEnabled = !c.busy
        record.alpha = if (c.busy || (!live && !c.recording)) 0.45f else 1f
        val lock = if (c.recording) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        if (requestedOrientation != lock) requestedOrientation = lock

        overlay.guide = s.guide
        overlay.thirds = s.thirds
        overlay.levelOn = s.level
        overlay.scope = s.scope
        overlay.falseColor = s.falseColor
        overlay.recording = c.recording
        overlay.focusState = c.focusState
        if (!s.autoFocus || c.focusArea == null) overlay.focus = null
        overlay.loupe = loupe
        overlay.micOn = s.sound && Permissions.hasMic(this) && (s.slowTo == 0 || s.slowTo >= s.fps)
        val r = c.recorder
        overlay.timecode = Timecode.of(r?.frames ?: 0, r?.spec?.playbackFps ?: s.fps)
        val resName = if (s.res == Res.GATE) "${c.size.width}×${c.size.height}" else s.res.label
        val slow = if (s.slowTo in 1 until s.fps) " to ${s.slowTo}" else ""
        overlay.format = "$resName  ${s.fps}$slow  ${if (s.bake) Look.byId(s.lookId)?.name ?: "My LUT" else "Log"}"
        overlay.status = (if (c.recording && r != null) "%.1f GB".format(Locale.ROOT, r.bytes / 1e9) else "${c.minutesLeft()} min left") + battery()
        val lit = if (c.overBy > 0.3 && s.autoIso) Exposure.ndFor(c.overBy) else 0
        overlay.warning = when {
            !live -> ""
            r != null && r.dropped > 2 -> "${r.dropped} frames were late"
            c.measuredFps > 1 && c.measuredFps < s.fps * 0.96f && c.openFor > 2500 -> "Camera is giving %.1f of ${s.fps} frames".format(Locale.ROOT, c.measuredFps)
            lit > 0 && s.fastShutter -> "Very bright. An ND$lit filter would keep motion natural."
            lit > 0 -> "Too bright for this shutter. Try an ND$lit filter."
            else -> ""
        }
        overlay.invalidate()
        val a = c.size.width.toFloat() / c.size.height
        stage.aspect = a * s.desqueeze
    }

    private fun thirds(t: Int): String = if (t == 0) "0" else "%+.1f".format(Locale.ROOT, t / 3f)

    private var batteryAt = 0L
    private var batteryText = ""
    private fun battery(): String {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - batteryAt > 20_000 || batteryText.isEmpty()) {
            batteryAt = now
            val p = getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            batteryText = if (p in 1..100) "  $p%" else ""
        }
        return batteryText
    }

    // Messages from the controller

    override fun onStatus() { refresh() }
    override fun onMeter(m: Meter) { overlay.meter(m); if (control.recording || control.settings.autoIso) refresh() }
    override fun onLevels(left: Float, right: Float, clipping: Boolean) = overlay.levels(left, right, clipping)
    override fun onMessage(text: String) = toast(text, 4200)

    override fun onClips(clips: List<Clip>) {
        val c = clips.lastOrNull() ?: return
        lastClip = c.uri
        loadThumb()
    }

    private val hideMessage = Runnable { message.visibility = View.GONE }

    private fun toast(text: String, ms: Long = 2400) {
        message.text = text
        message.visibility = View.VISIBLE
        message.removeCallbacks(hideMessage)
        message.postDelayed(hideMessage, ms)
    }

    // Clips

    private fun findLastClip() {
        Thread {
            runCatching {
                contentResolver.query(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Video.Media._ID),
                    "${MediaStore.Video.Media.OWNER_PACKAGE_NAME}=?", arrayOf(packageName), "${MediaStore.Video.Media.DATE_ADDED} DESC",
                )?.use { if (it.moveToFirst()) Uri.withAppendedPath(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, it.getString(0)) else null }
            }.getOrNull()?.let { u -> runOnUiThread { if (lastClip == null) { lastClip = u; loadThumb() } } }
        }.start()
    }

    private fun loadThumb() {
        val u = lastClip ?: return
        Thread {
            val b = runCatching { contentResolver.loadThumbnail(u, Size(256, 256), null) }.getOrNull()
            runOnUiThread { if (!isDestroyed) thumb.show(b) }
        }.start()
    }

    private fun playLast() {
        val u = lastClip
        if (u == null) { toast("Your clips will show up here and in the gallery, in the Halflight album."); return }
        if (control.recording) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (e: ActivityNotFoundException) { toast("No app here can play videos. The clip is in the gallery.") }
    }

    // Sheets

    private fun teach(key: String) {
        val card = Teach.cards[key] ?: return
        sheet.open("teach", card.title) { note(card.body, Ink.TEXT, 15.5f) }
    }

    private fun openLooks() {
        val c = control
        val s = c.settings
        sheet.open("looks", "Looks") {
            choices("What gets saved", if (s.bake) "The look is in the clip, ready to post." else "The clip is flat log. The look below only shows on this screen, and you add one later in an editor.",
                listOf(Choice("Ready to post", s.bake, !c.recording) { c.change { it.copy(bake = true) }; openLooks() },
                    Choice("Flat log", !s.bake, !c.recording) { c.change { it.copy(bake = false) }; openLooks() }))
            if (!s.bake) onOff("Show the look on screen", null, s.showLook) { v -> c.change { it.copy(showLook = v) }; openLooks() }
            for (l in Look.all) card(l.name, l.blurb, s.lookId == l.id, swatch(l)) { c.change { it.copy(lookId = l.id) }; openLooks() }
            c.customName?.let { n -> card(n, "Your own LUT.", s.lookId == Controller.CUSTOM) { c.change { it.copy(lookId = Controller.CUSTOM) }; openLooks() } }
            action("Bring in a .cube LUT") {
                try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), PICK_LUT) }
                catch (e: ActivityNotFoundException) { toast("This phone has no file picker.") }
            }
            note("Pick one made for Rec.709 output from a log picture. LUTs made for another camera's log will look a little off.")
            action("Save these looks for my editor") { exportLuts() }
            note("Puts .cube files in Download/Halflight. In DaVinci Resolve, CapCut on a computer or Premiere, add one to your log clips to get the same look as here.")
        }
    }

    /** A small made-up scene (sky, skin tones, leaves, a lamp) shown through the look. */
    private fun swatch(l: Look): ImageView {
        val w = 48
        val h = 32
        val px = IntArray(w * h)
        val o = DoubleArray(3)
        for (y in 0 until h) for (x in 0 until w) {
            val fy = y / (h - 1.0)
            val shade = 0.12 + 1.5 * (x / (w - 1.0)).pow(1.8)
            val lamp = 3.6 * Math.exp(-((x - 38.0).pow(2) + (y - 9.0).pow(2)) / 26)
            val (r, g, b) = when {
                fy < 0.5 -> Triple(0.30 * shade, 0.45 * shade, 0.78 * shade)
                fy < 0.75 -> Triple(0.46 * shade, 0.29 * shade, 0.20 * shade)
                else -> Triple(0.13 * shade, 0.24 * shade, 0.08 * shade)
            }
            l.apply(HalfLog.encode(r + lamp), HalfLog.encode(g + lamp * 0.86), HalfLog.encode(b + lamp * 0.6), o)
            px[y * w + x] = (255 shl 24) or ((o[0] * 255).roundToInt() shl 16) or ((o[1] * 255).roundToInt() shl 8) or (o[2] * 255).roundToInt()
        }
        return ImageView(this).apply {
            setImageBitmap(Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888))
            scaleType = ImageView.ScaleType.FIT_XY
            clipToOutline = true
            background = rounded(Ink.LINE, dp(8f))
        }
    }

    private fun exportLuts() {
        Thread {
            val ok = runCatching {
                for (l in Look.all) save("Halflight_${l.name.replace(' ', '_')}.cube", "application/octet-stream", l.toLut().toCube())
                save("Halflight_log_curve.txt", "text/plain", LOG_NOTE)
            }.onFailure { Log.w(TAG, "luts", it) }.isSuccess
            runOnUiThread { toast(if (ok) "Saved ${Look.all.size} looks to Download/Halflight." else "The looks couldn't be saved.", 4000) }
        }.start()
    }

    private fun save(name: String, mime: String, text: String): Uri {
        val v = android.content.ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "Download/Halflight")
        }
        val u = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
        contentResolver.openOutputStream(u, "wt")!!.use { it.write(text.toByteArray()) }
        return u
    }

    private fun openIdeas() {
        sheet.open("ideas", "Shots to try") {
            note("Tap one to set the camera up for it.")
            for (i in Teach.ideas) card(i.title, i.how) {
                if (control.recording) { toast("Stop recording first."); return@card }
                control.change(i.setUp)
                sheet.close()
                toast("Set up for ${i.title.lowercase(Locale.ROOT)}.")
            }
            heading("GOOD TO KNOW")
            note("Hold any control to read what it does.\nWipe the lens before you film. It makes more difference than any setting.\nHold every shot at least five seconds.\nThe volume keys start and stop recording.", Ink.TEXT, 14.5f)
        }
    }

    private fun openSettings() {
        val c = control
        val s = c.settings
        val l = c.lens
        fun set(f: (Settings) -> Settings) { c.change(f); openSettings() }
        sheet.open("settings", "Settings") {
            if (c.recording) note("Recording. The quality settings wait until you stop.", Ink.EMBER)
            val free = !c.recording
            // News about an update goes on top, and otherwise the section stays out of the way.
            val u = updates?.takeIf { it.available }
            val news = u != null && u.state !is Updater.State.Idle && u.state !is Updater.State.Newest
            if (news) updateRows(u!!)
            heading("QUALITY")
            if (l != null) {
                choices("Size", if (s.res == Res.GATE) "Open gate uses more of the sensor's height, so you can crop to upright or wide later." else null,
                    c.sizesFor(l).map { r -> Choice(r.label, r == s.res, free) { set { it.copy(res = r) } } })
                val rates = c.ratesFor(l, s.res)
                choices("Frames a second", "24 looks like film. 60 is for slow motion." + if (rates.any { !it.second }) " This phone doesn't list the ones marked with a star, but may still manage them." else "",
                    rates.map { (f, listed) -> Choice(if (listed) "$f" else "$f*", f == s.fps, free) { set { it.copy(fps = f, slowTo = if (f <= 30) 0 else if (f > 60 && it.slowTo == 0) 24 else it.slowTo) } } })
            }
            if (s.fps > 60) note("At this speed the clip keeps the phone's own picture. Looks, log and hand settings come back at 60 and below.")
            if (s.fps > 30) choices("Play back as", "Slow motion has no sound.", listOf(0, 24, 30).map { v -> Choice(if (v == 0) "Real time" else "Slow, at $v", s.slowTo == v, free) { set { it.copy(slowTo = v) } } })
            choices("File type", "10-bit keeps smoother skies when you change colours later. H.264 opens anywhere.", c.codecs().map { k -> Choice(k.label, k == s.codec, free) { set { it.copy(codec = k) } } })
            val top = c.maxMbps()
            choices("Detail", "Megabits a second. 100 is about 0.75 GB a minute.", (listOf(25, 50, 100, 150).filter { it < top } + top).map { v -> Choice(if (v == top) "$v (most)" else "$v", minOf(s.mbps, top) == v, free) { set { it.copy(mbps = v) } } })
            onOff("Every frame whole", "Scrubs smoothly on a slow computer. Use the highest detail with it.", s.allIntra, free) { v -> set { it.copy(allIntra = v) } }

            heading("PICTURE")
            if (l != null && c.sourcesFor(l).size > 1) choices("Picture from", SOURCE_HELP, c.sourcesFor(l).map { v -> Choice(v.label, v == c.source, free) { set { it.copy(source = v) } } })
            onOff("Phone sharpening", "Off looks more like a film camera.", s.sharpen) { v -> set { it.copy(sharpen = v) } }
            onOff("Clean up grain", "Off keeps natural grain and fine texture.", s.cleanNoise) { v -> set { it.copy(cleanNoise = v) } }
            if (l != null && 1 in l.oisModes) onOff("Steady lens", "The lens moves to cancel hand shake.", s.steadyLens) { v -> set { it.copy(steadyLens = v) } }
            if (l != null && 1 in l.eisModes) onOff("Electronic steady", "Smoother walking shots, with a slightly tighter view.", s.steadyElectronic, free) { v -> set { it.copy(steadyElectronic = v) } }

            heading("LIGHT")
            onOff("Fast shutter in bright light", "When ISO is as low as it goes, the shutter gets faster so the sky isn't lost. Turn it off if you use an ND filter.", s.fastShutter) { v -> set { it.copy(fastShutter = v) } }
            choices("Highest automatic ISO", "Lower means less grain and darker nights.", listOf(800, 1600, 3200, 6400).map { v -> Choice("$v", s.maxAutoIso == v) { set { it.copy(maxAutoIso = v) } } })
            choices("Room lights", "50 Hz in India, Europe and most of Asia. 60 Hz in North America.", listOf(50, 60).map { v -> Choice("$v Hz", s.mainsHz == v) { set { it.copy(mainsHz = v) } } })
            onOff("Hold white balance while recording", "Stops the colour drifting during a shot.", s.holdWhite) { v -> set { it.copy(holdWhite = v) } }

            heading("SOUND")
            onOff("Record sound", if (Permissions.hasMic(this@MainActivity)) null else "Halflight has no microphone permission yet.", s.sound, free) { v ->
                if (v && !Permissions.hasMic(this@MainActivity)) requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), ASK) else set { it.copy(sound = v) }
            }
            if (s.sound) {
                val mics = SoundInput.inputs(this@MainActivity)
                if (mics.size > 1) choices("Microphone", null, listOf(Choice("Automatic", s.micDevice == 0, free) { set { it.copy(micDevice = 0) } }) +
                    mics.distinctBy { SoundInput.name(it) }.map { d -> Choice(SoundInput.name(d), s.micDevice == d.id, free) { set { it.copy(micDevice = d.id) } } })
                choices("Sound style", "Natural leaves the sound alone, which is best for music and editing.", listOf(5 to "Video", 9 to "Natural", 6 to "Voice").map { (v, n) -> Choice(n, s.micSource == v, free) { set { it.copy(micSource = v) } } })
                choices("Boost", "Loud parts should reach yellow, never red.", listOf(-12, -6, 0, 6, 12).map { v -> Choice(if (v > 0) "+$v dB" else "$v dB", s.gainDb == v) { set { it.copy(gainDb = v) } } })
            }

            heading("SCREEN")
            choices("Frame guide", "Shades what a crop would cut off. The clip keeps everything.", Guide.entries.map { v -> Choice(v.label, s.guide == v) { set { it.copy(guide = v) } } })
            onOff("Thirds grid", null, s.thirds) { v -> set { it.copy(thirds = v) } }
            onOff("Level", null, s.level) { v -> set { it.copy(level = v) } }
            choices("Scope", "Shows brightness from black to full. Keep it off the right edge, or off the red line.", Scope.entries.map { v -> Choice(v.label, s.scope == v) { set { it.copy(scope = v) } } })
            choices("Wide-screen lens", "Unsqueezes the view for a clip-on anamorphic lens.", listOf(1f to "None", 1.33f to "1.33×", 1.55f to "1.55×").map { (v, n) -> Choice(n, s.desqueeze == v) { set { it.copy(desqueeze = v) } } })

            heading("THIS PHONE")
            action("Check this phone") { openCheck() }
            note("Records a few seconds in each mode, then shows what your phone really does. Send the result back to get Halflight tuned for it.")

            if (u != null && !news) updateRows(u)

            heading("ABOUT")
            note("Halflight ${BuildConfig.VERSION_NAME}. Free and open source, under the GNU General Public License, version 3 or later. It has no ads and no accounts. " +
                if (updates?.available == true) "It goes online only to look for updates on GitHub, and sends nothing about you or your clips." else "It never goes online.", Ink.TEXT)
        }
    }

    // Updates

    private fun LinearLayout.updateRows(u: Updater) {
        heading("UPDATES")
        val free = !control.recording && !control.busy && check == null
        fun press(text: String, primary: Boolean = false, then: () -> Unit) = action(text, primary) { if (free) then() else toast("Finish recording first.") }
        when (val s = u.state) {
            is Updater.State.Looking -> note("Looking for a newer version.", Ink.TEXT)
            is Updater.State.Newest -> { note("You have the newest version.", Ink.TEXT); press("Look again") { u.look() } }
            is Updater.State.Found -> {
                note("Halflight ${s.note.name} is out. ${s.note.notes}", Ink.TEXT)
                press("Download (${megabytes(s.note.size)})", primary = true) { u.fetch(s.note) }
            }
            is Updater.State.Fetching -> note("Downloading Halflight ${s.note.name}: ${s.percent}%", Ink.TEXT)
            is Updater.State.Ready -> {
                note("Halflight ${s.note.name} is downloaded and checked. Android asks before it installs. Your settings and clips stay.", Ink.TEXT)
                press("Install", primary = true) { u.install(s.note) }
            }
            is Updater.State.Asking -> {
                note("Android is asking about Halflight ${s.note.name}. If it wants permission first, allow Halflight to install apps, then come back.", Ink.TEXT)
                press("Ask again") { u.askAgain() }
            }
            is Updater.State.Failed -> { note(s.why, Ink.EMBER); val n = s.note; press("Try again") { if (n != null) u.fetch(n) else u.look() } }
            is Updater.State.Idle -> press("Look for an update") { u.look() }
        }
        onOff("Look once a day", "Asks GitHub whether there is a newer version when you open the app.", u.byItself) { v -> u.byItself = v; openSettings() }
    }

    private fun megabytes(bytes: Long) = if (bytes < 1_000_000) "${(bytes + 999) / 1000} kB" else "%.1f MB".format(Locale.ROOT, bytes / 1e6)

    private fun onUpdate(s: Updater.State) {
        if (made == null) return
        if (sheet.current == "settings") openSettings()
        else if (s is Updater.State.Found) toast("Halflight ${s.note.name} is out. Get it in Settings.", 4000)
    }

    // Phone check

    private fun openCheck() {
        val report = checkReport
        sheet.open("check", "Phone check") {
            if (check != null) {
                note(checkLine, Ink.TEXT, 16f)
                note("Keep the app open, and the camera pointed at something bright and detailed. The test clips are deleted as it goes.")
                action("Stop") { check?.cancel() }
            } else if (report != null) {
                note("Done. Send this back so Halflight can be tuned to your phone. It holds only camera and video facts.", Ink.TEXT, 15f)
                action("Copy it", primary = true) {
                    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Halflight phone check", report))
                    toast("Copied.")
                }
                action("Share it") { startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report), "Phone check")) }
                action("Run it again") { runCheck() }
                addView(label(report, 11f, Ink.QUIET).apply { typeface = android.graphics.Typeface.MONOSPACE; setPadding(0, dp(18), 0, 0); setTextIsSelectable(true) })
            } else {
                note("This takes about three minutes. Point the back camera at something bright with detail, like a bookshelf or a plant by a window, and prop the phone up. It records short clips in each mode and measures the real frame rate, detail and colour depth. The clips are deleted straight away.", Ink.TEXT, 15f)
                action("Start", primary = true) { runCheck() }
                action("Only show what the phone lists") { checkReport = DeviceProbe.report(control.probe, BuildConfig.VERSION_NAME); openCheck() }
            }
        }
    }

    private var checkLine = ""

    private fun runCheck() {
        if (check != null || control.recording) return
        if (!control.streaming) { toast("The camera isn't ready yet."); return }
        checkLine = "Starting"
        checkReport = null
        check = PhoneCheck(control, File(cacheDir, "check"), { i, n, name -> checkLine = "$i of $n: $name"; if (made != null && sheet.current == "check") openCheck() }, { text ->
            check = null
            checkReport = text
            runCatching { File(filesDir, "phone-check.txt").writeText(text) }
            Thread { runCatching { save("Halflight_phone_check.txt", "text/plain", text) } }.start()
            if (made != null) openCheck()
        }).also { it.start() }
        openCheck()
    }

    // First launch

    private fun showIntro() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(48), dp(28), dp(28))
            addView(label("Halflight", 34f, Ink.TEXT, medium = true))
            addView(label("A film camera for your phone. How do you want your clips?", 17f, Ink.QUIET).apply { setPadding(0, dp(6), 0, dp(14)) })
            card("Ready to post", "The colour look is already in the clip. Start here if you're new.") { finishIntro(true) }
            card("Flat, to colour later", "Saves a grey-looking log clip that keeps more detail for an editor such as DaVinci Resolve.") { finishIntro(false) }
            addView(label("You can change this any time under Looks. Next, your phone asks for the camera and the microphone.", 14f, Ink.QUIET).apply { setPadding(0, dp(18), 0, 0) })
        }
        val scroll = android.widget.ScrollView(this).apply {
            setBackgroundColor(Ink.NIGHT)
            isFillViewport = true
            isClickable = true
            addView(FrameLayout(context).apply { addView(box, FrameLayout.LayoutParams(minOf(dp(560), resources.displayMetrics.widthPixels.coerceAtLeast(dp(320))), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER)) })
        }
        intro = scroll
        root.addView(scroll)
    }

    private fun finishIntro(bake: Boolean) {
        // Social apps and older players handle 8-bit files best. 10 bits help when colouring later.
        control.change { it.copy(introDone = true, bake = bake, codec = if (bake) Codec.HEVC else Codec.HEVC10) }
        intro?.let { root.removeView(it) }
        intro = null
        begin()
    }

    // Lifecycle

    private fun begin() {
        val c = made ?: return
        if (intro != null) return
        if (!Permissions.hasCamera(this)) {
            if (!asked) { asked = true; requestPermissions(Permissions.all, ASK) } else noCamera()
            return
        }
        c.resume(degrees())
        updates?.lookNowAndThen()
    }

    private var plea: View? = null

    private fun noCamera() {
        if (plea != null) return
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Ink.NIGHT)
            setPadding(dp(32), dp(32), dp(32), dp(32))
            isClickable = true
            addView(label("Halflight needs the camera to film.", 20f, Ink.TEXT, medium = true).apply { gravity = Gravity.CENTER })
            action("Open its permissions", primary = true) {
                startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
            }
        }
        plea = box
        root.addView(box)
    }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, results: IntArray) {
        if (made == null) return
        if (code == ASK) { if (Permissions.hasCamera(this)) begin() else noCamera() }
        if (sheet.current == "settings") openSettings()
    }

    override fun onResume() {
        super.onResume()
        val c = made ?: return
        c.ui = this
        hideBars()
        displays.registerDisplayListener(turned, null)
        sensors.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        if (Permissions.hasCamera(this)) plea?.let { root.removeView(it); plea = null }
        begin()
        refresh()
    }

    override fun onPause() {
        made?.let {
            check?.cancel()
            it.pause()
            sensors.unregisterListener(this)
            displays.unregisterDisplayListener(turned)
        }
        super.onPause()
    }

    override fun onDestroy() {
        updates?.close()
        made?.let { it.ui = null; it.release() }
        made = null
        super.onDestroy()
    }

    override fun onWindowFocusChanged(has: Boolean) { super.onWindowFocusChanged(has); if (has) hideBars() }

    override fun onConfigurationChanged(c: Configuration) {
        super.onConfigurationChanged(c)
        made?.setDisplayDegrees(degrees())
        overlay.focus = null
        refresh()
    }

    @Suppress("DEPRECATION")
    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    @Deprecated("Kept for phones without the newer back gesture")
    override fun onBackPressed() {
        if (made != null && sheet.isOpen) { sheet.close(); return }
        @Suppress("DEPRECATION") super.onBackPressed()
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (made != null && intro == null && code in intArrayOf(KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_CAMERA)) {
            if (e.repeatCount == 0) control.toggleRecording()
            return true
        }
        return super.onKeyDown(code, e)
    }

    @Deprecated("The plain Activity class has no newer way")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        val u = data?.data
        if (code != PICK_LUT || result != RESULT_OK || u == null) return
        Thread {
            val text = runCatching {
                contentResolver.openInputStream(u)!!.use { s -> val b = s.readNBytesCompat(MAX_LUT_BYTES + 1); require(b.size <= MAX_LUT_BYTES) { "That file is too big to be a LUT." }; String(b) }
            }
            runOnUiThread {
                try {
                    control.importLut(text.getOrThrow())
                    toast("Added ${control.customName}.")
                    if (sheet.current == "looks") openLooks()
                } catch (e: Exception) { toast(e.message ?: "That file couldn't be read.", 4000) }
            }
        }.start()
    }

    private fun java.io.InputStream.readNBytesCompat(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(65536)
        while (out.size() < max) { val n = read(buf, 0, minOf(buf.size, max - out.size())); if (n < 0) break; out.write(buf, 0, n) }
        return out.toByteArray()
    }

    // The viewfinder's surface

    override fun surfaceCreated(h: SurfaceHolder) = Unit
    override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) { runCatching { control.setScreen(h.surface, w, hh) }.onFailure { Log.e(TAG, "screen", it) } }
    override fun surfaceDestroyed(h: SurfaceHolder) { made?.setScreen(null, 0, 0) }

    // The level

    override fun onSensorChanged(e: SensorEvent) {
        val x = e.values[0]
        val y = e.values[1]
        val z = e.values[2]
        if (abs(z) > 8.5f) { overlay.roll(Float.NaN); return }
        val phone = Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
        // Zero when the phone's current "up" really is up.
        var r = phone - when (degrees()) { 90 -> 90f; 180 -> 180f; 270 -> -90f; else -> 0f }
        while (r > 180) r -= 360
        while (r < -180) r += 360
        overlay.roll(-r)
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) = Unit

    companion object {
        private const val TAG = "Halflight"
        private const val ASK = 1
        private const val PICK_LUT = 2
        private const val LOUPE = 3f
        private const val MAX_ZOOM = 8f
        private const val MAX_LUT_BYTES = 12_000_000
        private const val SOURCE_HELP = "Log in camera is the safe choice. 10-bit HLG gives smoother colour if your phone allows it. Sensor direct skips the phone's processing for the most natural picture, but has more grain, runs hotter and is still a test."
        val LOG_NOTE = """
            HalfLog, the log curve in Halflight clips
            y = 0.127 * log2(x + 0.0405) + 0.6795
            x is scene light, where 0.18 is middle grey and 1.0 is a white wall. y is the value in the file, 0 to 1.
            Colours are Rec.709. The sensor clips at x = 4, which is y = 0.935.
            The .cube files beside this one take HalfLog in and give a normal Rec.709 picture out.
        """.trimIndent()
    }
}
