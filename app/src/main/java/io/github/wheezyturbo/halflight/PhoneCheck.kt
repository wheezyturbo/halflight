package io.github.wheezyturbo.halflight

import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import io.github.wheezyturbo.halflight.camera.DeviceProbe
import io.github.wheezyturbo.halflight.camera.Lens
import io.github.wheezyturbo.halflight.camera.Source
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
    private class Plan(val name: String, val lens: Lens, val apply: (Settings) -> Settings)

    @Volatile private var cancelled = false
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
            lines.append("heat level at the end ${c.heat}\n")
            folder.deleteRecursively()
            onMain { c.change { before }; c.privateFolder = null }
            main.post { onDone(lines.toString()) }
        }, "phone-check").start()
    }

    private fun plans(): List<Plan> = buildList {
        val m = c.probe.main ?: return@buildList
        val base: (Settings) -> Settings = {
            it.copy(lensKey = m.key, res = Res.UHD, fps = 24, source = Source.LOG, codec = Codec.HEVC10, mbps = 100, allIntra = false, slowTo = 0,
                autoIso = true, naturalShutter = true, autoWhite = true, autoFocus = true, steadyElectronic = false, bake = false)
        }
        fun plan(name: String, l: Lens = m, f: (Settings) -> Settings) { add(Plan(name, l) { f(base(it)).copy(lensKey = l.key) }) }
        plan("Main 4K 24 log 10-bit") { it }
        plan("Main 4K 30 log 10-bit") { it.copy(fps = 30) }
        plan("Main 4K 60 log 10-bit") { it.copy(fps = 60, mbps = 150) }
        plan("Main 1080p 60 log") { it.copy(res = Res.FHD, fps = 60, mbps = 60) }
        plan("Main 4K 24 top bitrate") { it.copy(mbps = 400) }
        plan("Main open gate 24") { it.copy(res = Res.GATE) }
        plan("Main 4K 24 white balance set by hand") { it.copy(autoWhite = false, kelvin = 4500) }
        plan("Main 4K 24 electronic steady") { it.copy(steadyElectronic = true) }
        if (m.hlg10) plan("Main 4K 24 10-bit camera") { it.copy(source = Source.HLG10) }
        if (Source.RAW in c.sourcesFor(m, Res.UHD)) {
            plan("Main 4K 24 sensor direct") { it.copy(source = Source.RAW) }
            plan("Main 1080p 30 sensor direct") { it.copy(source = Source.RAW, res = Res.FHD, fps = 30) }
        }
        m.highSpeed.filter { it.size == Res.FHD.size }.maxByOrNull { it.fps }?.let { h -> plan("Main 1080p ${h.fps} slow motion") { it.copy(res = Res.FHD, fps = h.fps) } }
        for (l in c.lenses().filter { it.key != m.key }.take(3)) {
            val r = if (Res.UHD in c.sizesFor(l)) Res.UHD else Res.FHD
            plan("${if (l.front) "Front" else l.label(m)} camera ${r.label} 24 log", l) { it.copy(res = r, mbps = 60) }
        }
    }

    private fun run(p: Plan): String {
        onMain { c.change(p.apply) }
        if (!wait(6000) { c.streaming }) return "the camera didn't start"
        Thread.sleep(1500)
        val got = "${c.source.label}, ${c.size.width}x${c.size.height}"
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
            onMain { c.stopRecording() }
            if (!latch.await(20, TimeUnit.SECONDS)) return "$got, the file never finished"
            val f = made.firstOrNull()?.file ?: return "$got, no file. ${problem.orEmpty()}"
            val file = describe(f)
            f.delete()
            return "$got, asked $ask got %.2f fps, late frames %d, %s, encoder %s%s; ISO %d, shutter %d us, frame %d us, tone curve mode %d%s".format(
                Locale.ROOT, live, dropped, file, r.encoderName, if (r.spec.tenBit) " 10-bit" else "", info?.iso ?: 0, (info?.shutterNs ?: 0) / 1000,
                (info?.frameDurationNs ?: 0) / 1000, info?.tonemapMode ?: -1, problem?.let { "; $it" }.orEmpty(),
            )
        } finally {
            onMain { c.ui = saved }
        }
    }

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
