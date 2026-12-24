package io.github.wheezyturbo.halflight

import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import io.github.wheezyturbo.halflight.camera.DeviceProbe
import io.github.wheezyturbo.halflight.camera.Lens
import io.github.wheezyturbo.halflight.camera.Source
import io.github.wheezyturbo.halflight.gl.Meter
import io.github.wheezyturbo.halflight.record.Clip
import java.io.File
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Records a few seconds in each useful mode and writes down what really came out. The clips are
 * deleted straight away. The report has no pictures, sound, location or account details in it.
 */
class PhoneCheck(private val c: Controller, private val folder: File, private val onStep: (Int, Int, String) -> Unit, private val onDone: (String) -> Unit) {
    private class Plan(val name: String, val lens: Lens, val ease: Int?, val apply: (Settings) -> Settings)

    @Volatile private var cancelled = false
    /** Share of pictures the camera skipped at 4K 30 with each amount of noise cleaning. */
    private val skipped = HashMap<Int, Double>()
    private val main: Handler = c.main

    fun cancel() { cancelled = true }

    fun start() {
        val before = c.settings
        Thread({
            val lines = StringBuilder(DeviceProbe.report(c.probe, BuildConfig.VERSION_NAME))
            lines.append("\nTEST RECORDINGS\n")
            c.privateFolder = folder
            val plans = plans()
            for ((i, p) in plans.withIndex()) {
                if (cancelled) { lines.append("stopped early\n"); break }
                main.post { onStep(i + 1, plans.size, p.name) }
                val line = runCatching { run(p) }.getOrElse { "failed: ${it.message}" }
                lines.append("  ${p.name}: $line\n")
            }
            onMain { c.forcedEase = null }
            pickEase()?.let { lines.append("  4K 30 will use: $it\n") }
            if (!cancelled) {
                main.post { onStep(plans.size, plans.size, "Focus and colour") }
                lines.append("\nBY HAND\n").append(runCatching { byHand() }.getOrElse { "  failed: ${it.message}\n" })
            }
            lines.append("heat level at the end ${c.heat}\n")
            folder.deleteRecursively()
            onMain { c.change { before }; c.privateFolder = null }
            main.post { onDone(lines.toString()) }
        }, "phone-check").start()
    }

    /** Keeps the cleanest picture that doesn't skip, so the check also sets the app up. */
    private fun pickEase(): String? {
        val usual = skipped[0] ?: return null
        if (skipped.size < 3) return null
        val step = if (usual <= 0.03) 0 else skipped.toSortedMap().entries.firstOrNull { it.value <= 0.03 }?.key ?: Controller.GAVE_UP
        onMain {
            c.change { it.copy(lensKey = c.probe.main?.key ?: it.lensKey, res = Res.UHD, fps = 30, source = Source.LOG) }
            c.rememberEase(step)
        }
        return when (step) { 0 -> "full noise cleaning"; 1 -> "light noise cleaning"; 2 -> "no noise cleaning"; else -> "full noise cleaning, since less didn't help" }
    }

    private fun plans(): List<Plan> = buildList {
        val m = c.probe.main ?: return@buildList
        val base: (Settings) -> Settings = {
            it.copy(lensKey = m.key, res = Res.UHD, fps = 24, source = Source.LOG, codec = Codec.HEVC10, mbps = 100, allIntra = false, slowTo = 0,
                autoIso = true, naturalShutter = true, autoWhite = true, autoFocus = true, steadyElectronic = false, bake = false)
        }
        fun plan(name: String, l: Lens = m, ease: Int? = null, f: (Settings) -> Settings) { add(Plan(name, l, ease) { f(base(it)).copy(lensKey = l.key) }) }
        plan("Main 4K 24 log 10-bit") { it }
        plan("Main 4K 30 log 10-bit", ease = 0) { it.copy(fps = 30) }
        plan("Main 4K 30 log, light noise cleaning", ease = 1) { it.copy(fps = 30) }
        plan("Main 4K 30 log, no noise cleaning", ease = 2) { it.copy(fps = 30) }
        plan("Main 1080p 30 log") { it.copy(res = Res.FHD, fps = 30) }
        plan("Main 4K 60 log 10-bit") { it.copy(fps = 60, mbps = 150) }
        plan("Main 1080p 60 log") { it.copy(res = Res.FHD, fps = 60, mbps = 60) }
        plan("Main 4K 24 top bitrate") { it.copy(mbps = 400) }
        plan("Main open gate 24") { it.copy(res = Res.GATE) }
        plan("Main 4K 24 white balance set by hand") { it.copy(autoWhite = false, kelvin = 4500) }
        plan("Main 4K 24 electronic steady") { it.copy(steadyElectronic = true) }
        if (m.hlg10) {
            plan("Main 4K 24 10-bit camera") { it.copy(source = Source.HLG10) }
            plan("Main 4K 30 10-bit camera") { it.copy(source = Source.HLG10, fps = 30) }
        }
        if (Source.RAW in c.sourcesFor(m, Res.UHD)) {
            plan("Main 4K 24 sensor direct") { it.copy(source = Source.RAW) }
            plan("Main 4K 30 sensor direct") { it.copy(source = Source.RAW, fps = 30) }
            plan("Main 1080p 30 sensor direct") { it.copy(source = Source.RAW, res = Res.FHD, fps = 30) }
        }
        for (h in m.highSpeed.filter { it.size == Res.FHD.size }.sortedBy { it.fps }) plan("Main 1080p ${h.fps} slow motion") { it.copy(res = Res.FHD, fps = h.fps, slowTo = 24) }
        for (l in c.lenses().filter { it.key != m.key }.take(3)) {
            val r = if (Res.UHD in c.sizesFor(l)) Res.UHD else Res.FHD
            plan("${if (l.front) "Front" else l.label(m)} camera ${r.label} 24 log", l) { it.copy(res = r, mbps = 60) }
        }
    }

    private fun run(p: Plan): String {
        onMain {
            c.change(p.apply)
            // Neighbouring tests can share their settings, so this always starts the camera afresh.
            if (p.ease != null || c.forcedEase != null) c.tryEase(p.ease)
        }
        if (!wait(6000) { c.streaming }) return "the camera didn't start"
        Thread.sleep(1500)
        val got = "${c.source.label}, ${c.size.width}x${c.size.height}"
        val look = look()
        val latch = CountDownLatch(1)
        var made = emptyList<Clip>()
        val saved = c.ui
        var problem: String? = null
        onMain {
            c.ui = object : Controller.Ui by (saved ?: Quiet) {
                override fun onClips(clips: List<Clip>) { made = clips; latch.countDown() }
                override fun onMessage(text: String) { problem = text }
            }
        }
        try {
            if (!wait(20_000) { !c.busy }) return "$got, the last test is still finishing"
            var started = false
            onMain { started = c.startRecording() }
            if (!started) return "$got, recording didn't start. ${problem.orEmpty()}"
            Thread.sleep(3000)
            // An encoder that gives up is swapped for the next one, which takes a moment.
            if (!wait(4000) { c.recorder != null }) return "$got, recording stopped by itself. ${problem.orEmpty()}"
            if ((c.recorder?.frames ?: 0) < c.settings.fps) Thread.sleep(2500)
            val r = c.recorder ?: return "$got, recording stopped by itself. ${problem.orEmpty()}"
            val info = c.lastInfo
            val ask = c.settings.fps
            val dropped = r.dropped
            val live = c.measuredFps
            val shown = r.frames + r.runUp
            p.ease?.let { skipped[it] = c.cameraGaps.toDouble() / (shown + c.cameraGaps).coerceAtLeast(1) }
            val each = if (c.renderer.drawn > 0) c.renderer.drawnNs / c.renderer.drawn / 1_000_000 else 0
            val more = "frames ${r.frames}, run-up ${r.runUp}, late at [${r.lateAt.joinToString(" ")}], camera skipped ${c.cameraGaps}, slowest draw ${c.renderer.slowestMs} ms, usual draw $each ms, arrives after ${c.renderer.arrivedAfterMs} ms, noise mode ${info?.noiseMode}, $look"
            onMain { c.stopRecording() }
            if (!latch.await(20, TimeUnit.SECONDS)) return "$got, the file never finished"
            val f = made.firstOrNull()?.file ?: return "$got, no file. ${problem.orEmpty()}"
            val file = describe(f)
            f.delete()
            // Above 60 the screen shows only some of the pictures, so its rate says nothing about the file.
            val rate = if (r.spec.direct) "pictures in the file ${r.frames}" else "got %.2f fps".format(Locale.ROOT, live)
            return "$got, asked $ask $rate, late frames %d, %s, encoder %s%s; ISO %d, shutter %d us, frame %d us, tone curve mode %d%s".format(
                Locale.ROOT, dropped, file, r.encoderName, if (r.spec.tenBit) " 10-bit" else "", info?.iso ?: 0, (info?.shutterNs ?: 0) / 1000,
                (info?.frameDurationNs ?: 0) / 1000, info?.tonemapMode ?: -1, problem?.let { "; $it" }.orEmpty(),
            ) + "\n    " + more
        } finally {
            onMain { c.ui = saved }
        }
    }

    /** Watches a second of pictures: how bright they are, and whether each one is new. */
    private fun look(): String {
        val seen = java.util.Collections.synchronizedList(mutableListOf<Meter>())
        val saved = c.ui
        onMain {
            c.ui = object : Controller.Ui by (saved ?: Quiet) { override fun onMeter(m: Meter) { seen += m } }
            c.renderer.measureAll = true
        }
        Thread.sleep(1000)
        val detail = c.renderer.detail()
        val raw = c.renderer.rawLevels()
        val part = "sensor ${c.lastInfo?.iso} asked ${c.lastInfo?.askedIso}, processing ${c.lastInfo?.boost}, drawing ${n(c.renderer.gain.toDouble())}"
        onMain { c.renderer.measureAll = false; c.ui = saved }
        val all = seen.toList()
        if (all.size < 2) return "no pictures measured"
        val same = all.zipWithNext().count { (a, b) -> a.fingerprint == b.fingerprint }
        val m = all.last()
        val total = m.histogram.sum()
        fun level(share: Double): Int { var n = 0; for ((i, v) in m.histogram.withIndex()) { n += v; if (n >= total * share) return i * 100 / Meter.BINS }; return 100 }
        return "same picture twice %d of %d, asked ISO %d, light %.4f, levels %d/%d/%d, detail %.1f".format(
            Locale.ROOT, same, all.size, c.askedIso, m.light, level(0.05), level(0.5), level(0.95), detail ?: -1.0) + ", $part" + (raw?.let { ", $it" } ?: "")
    }

    /** Moves focus and white balance by hand and reads back what the camera did. */
    private fun byHand(): String {
        val m = c.probe.main ?: return "  no main camera\n"
        val out = StringBuilder()
        onMain { c.change { it.copy(lensKey = m.key, res = Res.FHD, fps = 30, source = Source.LOG, autoFocus = true, autoWhite = true, slowTo = 0) } }
        if (!wait(6000) { c.streaming }) return "  the camera didn't start\n"
        Thread.sleep(2500)
        fun white() = c.lastInfo.let { i -> "gains ${i?.gains?.joinToString("/") { n(it.toDouble()) }} matrix ${i?.matrix?.joinToString("/") { n(it) }}" }
        out.append("  focus by itself: at ${n(c.liveDiopters.toDouble())}, detail ${n(c.renderer.detail() ?: -1.0)}\n")
        out.append("  white by itself: ${c.liveKelvin}K ${white()}\n")
        if (m.manualFocus) for (d in listOf(0f, 0.5f, 1f, 2f, 4f, 7f, 10f).filter { it <= m.focusReach }) {
            onMain { c.change { it.copy(autoFocus = false, diopters = d) } }
            Thread.sleep(900)
            out.append("  focus asked ${n(d.toDouble())}: at ${n(c.liveDiopters.toDouble())}, detail ${n(c.renderer.detail() ?: -1.0)}\n")
        }
        onMain { c.change { it.copy(autoFocus = true) } }
        // Each step should double the light, whether the sensor, the processing or the drawing does it.
        for (iso in listOf(200, 400, 800, 1600, 3200)) {
            onMain { c.change { it.copy(autoIso = false, iso = iso, naturalShutter = false, shutterNs = 20_000_000) } }
            Thread.sleep(900)
            out.append("  brightness at ISO $iso: ${look()}\n")
        }
        onMain { c.change { it.copy(autoIso = true, naturalShutter = true) } }
        for (k in listOf(3200, 5600, 8000)) {
            onMain { c.change { it.copy(autoFocus = true, autoWhite = false, kelvin = k) } }
            Thread.sleep(700)
            out.append("  white asked ${k}K: ${white()}\n")
        }
        return out.toString()
    }

    private fun n(v: Double) = "%.2f".format(Locale.ROOT, v)

    private object Quiet : Controller.Ui {
        override fun onStatus() = Unit
        override fun onMeter(m: io.github.wheezyturbo.halflight.gl.Meter) = Unit
        override fun onLevels(left: Float, right: Float, clipping: Boolean) = Unit
        override fun onMessage(text: String) = Unit
        override fun onClips(clips: List<Clip>) = Unit
    }

    private fun wait(ms: Long, ready: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (ready()) return true; Thread.sleep(50) }
        return ready()
    }

    private fun onMain(block: () -> Unit) {
        val done = CountDownLatch(1)
        var err: Throwable? = null
        main.post { try { block() } catch (t: Throwable) { err = t }; done.countDown() }
        done.await(15, TimeUnit.SECONDS)
        err?.let { throw it }
    }

    companion object {
        fun describe(f: File): String {
            val x = MediaExtractor()
            try {
                x.setDataSource(f.path)
                var out = ""
                for (i in 0 until x.trackCount) {
                    val t = x.getTrackFormat(i)
                    val mime = t.getString(MediaFormat.KEY_MIME) ?: continue
                    val dur = if (t.containsKey(MediaFormat.KEY_DURATION)) t.getLong(MediaFormat.KEY_DURATION) else 0L
                    if (mime.startsWith("video/")) {
                        out += "%s %dx%d %.1fs %.0f Mbps".format(Locale.ROOT, mime.removePrefix("video/"), t.getInteger(MediaFormat.KEY_WIDTH),
                            t.getInteger(MediaFormat.KEY_HEIGHT), dur / 1e6, if (dur > 0) f.length() * 8.0 / dur else 0.0)
                    } else if (mime.startsWith("audio/")) out += " + sound"
                }
                return out
            } finally { x.release() }
        }
    }
}
