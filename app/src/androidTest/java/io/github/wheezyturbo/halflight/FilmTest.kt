package io.github.wheezyturbo.halflight

import android.graphics.Bitmap
import android.util.Size
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import io.github.wheezyturbo.halflight.camera.DeviceProbe
import io.github.wheezyturbo.halflight.camera.Source
import io.github.wheezyturbo.halflight.gl.Meter
import io.github.wheezyturbo.halflight.record.Clip
import io.github.wheezyturbo.halflight.record.SoundInput
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Films with the phone's camera, then opens the files and checks them. */
@RunWith(AndroidJUnit4::class)
class FilmTest {
    @get:Rule val allow: GrantPermissionRule = GrantPermissionRule.grant(*Permissions.all)

    private lateinit var c: Controller
    private val said = mutableListOf<String>()
    private var clips = emptyList<Clip>()
    private var latch = CountDownLatch(1)
    @Volatile private var meter: Meter? = null
    private val folder get() = File(Tools.inst.targetContext.cacheDir, "film")

    private fun <T> main(f: () -> T): T {
        var r: Result<T>? = null
        Tools.inst.runOnMainSync { r = runCatching(f) }
        return r!!.getOrThrow()
    }

    @Before fun start() {
        Controller.pictureWait = 80_000
        folder.deleteRecursively()
        c = main { Controller(Tools.inst.targetContext) }
        c.privateFolder = folder
        c.ui = object : Controller.Ui {
            override fun onStatus() = Unit
            override fun onMeter(m: Meter) { meter = m }
            override fun onLevels(left: Float, right: Float, clipping: Boolean) = Unit
            override fun onMessage(text: String) { said += text }
            override fun onClips(clips: List<Clip>) { this@FilmTest.clips = clips; latch.countDown() }
        }
    }

    @After fun stop() { Controller.testSize = null; Controller.alwaysDirect = false; main { c.ui = null; c.release() } }

    /** No graphics chip here, so a take holds as many pictures as the machine can manage. */
    private val virtual = android.os.Build.HARDWARE == "ranchu"

    private fun open(change: (Settings) -> Settings) {
        main { c.change { Settings(mbps = 12, codec = Codec.AVC, res = Res.HD, fps = 24).let(change) }; c.resume(0) }
        Tools.until(12_000, "the camera, $said") { c.streaming }
        Tools.until(12_000, "light readings, $said") { meter != null }
        // The virtual phone's camera ignores the log curve. The app notices and starts it again.
        if (virtual && c.source == Source.LOG && c.lens?.logInCamera == true) {
            Tools.until(60_000, "the app to notice the curve is missing, $said") { c.source != Source.LOG && c.streaming }
            meter = null
            Tools.until(30_000, "light readings after that, $said") { meter != null }
        }
    }

    private fun film(ms: Long): File {
        latch = CountDownLatch(1)
        clips = emptyList()
        assertTrue("recording started, $said", main { c.startRecording() })
        Thread.sleep(ms)
        main { c.stopRecording() }
        assertTrue("file finished, $said", latch.await(30, TimeUnit.SECONDS))
        assertEquals("one clip, $said", 1, clips.size)
        return clips[0].file!!
    }

    private class Track(val format: MediaFormat, val times: List<Long>)

    private fun tracks(f: File): Map<String, Track> {
        val x = MediaExtractor()
        x.setDataSource(f.path)
        val out = HashMap<String, Track>()
        for (i in 0 until x.trackCount) {
            val m = x.getTrackFormat(i)
            x.selectTrack(i)
            x.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            val t = mutableListOf<Long>()
            while (x.sampleTrackIndex >= 0) { if (x.sampleTrackIndex == i) t += x.sampleTime; if (!x.advance()) break }
            x.unselectTrack(i)
            out[m.getString(MediaFormat.KEY_MIME)!!.substringBefore('/')] = Track(m, t)
        }
        x.release()
        return out
    }

    private fun frame(f: File, name: String): Bitmap {
        val r = MediaMetadataRetriever()
        r.setDataSource(f.path)
        val b = r.getFrameAtTime(300_000, MediaMetadataRetriever.OPTION_CLOSEST)!!
        r.release()
        Tools.picture(name, b)
        return b
    }

    private fun check(f: File, name: String, w: Int, h: Int, fps: Int, sound: Boolean): Map<String, Track> {
        val t = tracks(f)
        val v = t.getValue("video")
        assertEquals(w, v.format.getInteger(MediaFormat.KEY_WIDTH)); assertEquals(h, v.format.getInteger(MediaFormat.KEY_HEIGHT))
        val times = v.times.sorted()
        assertTrue("$name has ${times.size} frames", times.size > if (virtual) 5 else fps)
        assertTrue("$name starts at ${times[0]}", times[0] < 1000)
        // Every gap must be one frame long, which is what editors mean by constant.
        val gaps = times.zipWithNext { a, b -> b - a }
        val one = 1_000_000.0 / fps
        assertTrue("$name off the grid ${gaps.toSortedSet()}", gaps.all { abs(it / one - Math.round(it / one)) < 0.01 })
        // This machine is slow enough that its encoder skips now and then.
        // When the camera feeds the encoder nothing fills the gaps, so there it only counts on a real phone.
        val odd = if (virtual && Controller.alwaysDirect) 0 else gaps.count { it > one * 1.5 }
        assertTrue("$name gaps ${gaps.toSortedSet()}", odd <= 1 + gaps.size / 20)
        assertEquals(sound, "audio" in t)
        if (sound) {
            val a = t.getValue("audio")
            // This machine's pictures can be older than the sound kept for them. Then the gap must match.
            assertTrue("sound starts ${a.times[0]}, gap ${SoundInput.missedMs} ms", abs(a.times[0] - SoundInput.missedMs * 1000) < 60_000)
            assertTrue("sound ${a.times.last()} picture ${times.last()}", abs(a.times.last() - times.last()) < 90_000)
        }
        frame(f, name)
        f.copyTo(File(Tools.out, "$name.mp4"), true)
        Tools.note(name, PhoneCheck.describe(f) + ", ${times.size} frames, said $said, iso ${c.liveIso} shutter ${c.liveShutter} tone mode ${c.lastInfo?.tonemapMode} source ${c.source} live ${c.measuredFps}")
        return t
    }

    @Test fun report() { Tools.note("phone-check", DeviceProbe.report(c.probe, "test")); assertTrue(c.probe.lenses.isNotEmpty()) }

    @Test fun aReadyToPostClip() {
        open { it }
        Thread.sleep(1500)
        val f = film(3000)
        check(f, "clip-look", 1280, 720, 24, Permissions.hasMic(Tools.inst.targetContext))
        // Held upright with a back camera, the file asks players to turn it by the sensor's angle.
        val r = MediaMetadataRetriever().apply { setDataSource(f.path) }
        assertEquals("${c.lens!!.sensorOrientation}", r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION))
        r.release()
    }

    @Test fun aFlatLogClipInH265() {
        if (Codec.HEVC !in c.codecs()) return
        open { it.copy(bake = false, codec = Codec.HEVC) }
        // The virtual phone says it uses the log curve but doesn't, and the app should notice.
        Thread.sleep(8000)
        Tools.until(20_000, "a picture, $said") { c.streaming }
        val m = meter!!
        val f = film(2500)
        check(f, "clip-log", 1280, 720, 24, true)
        // Flat log has no true black and no pure white.
        val b = frame(f, "clip-log")
        var lo = 255
        var hi = 0
        for (y in 0 until b.height step 8) for (x in 0 until b.width step 8) { val g = b.getPixel(x, y) shr 8 and 255; lo = minOf(lo, g); hi = maxOf(hi, g) }
        Tools.note("log-range", "$lo to $hi, light ${m.light}, clipped ${m.clipped}")
        assertTrue("darkest $lo", lo >= 12); assertTrue("brightest $hi", hi <= 246)
    }

    @Test fun autoExposureHoldsTheShutter() {
        open { it.copy(fastShutter = false) }
        Thread.sleep(3000)
        assertTrue("shutter ${c.liveShutter}", abs(c.liveShutter - 20_000_000L) < 400_000)
        Tools.note("exposure", "iso ${c.liveIso} shutter ${c.liveShutter} light ${meter!!.light} kelvin ${c.liveKelvin}")
    }

    @Test fun settingsByHandReachTheCamera() {
        open { it.copy(autoIso = false, iso = 200, naturalShutter = false, shutterNs = 10_000_000, autoWhite = false, kelvin = 3200) }
        Tools.until(5000, "ISO 200") { abs(c.liveIso - 200) <= 6 && abs(c.liveShutter - 10_000_000L) < 300_000 }
        val warm = c.lastInfo!!.gains
        main { c.change { it.copy(kelvin = 8000, iso = 400) } }
        Tools.until(5000, "ISO 400") { abs(c.liveIso - 400) <= 12 }
        val cool = c.lastInfo!!.gains
        Tools.note("by-hand", "3200K ${warm?.toList()} 8000K ${cool?.toList()}")
        if (c.lens!!.manualColor && warm != null && cool != null) assertTrue(cool[0] / cool[3] > warm[0] / warm[3])
    }

    @Test fun openGateAndFullSize() {
        val l = c.probe.main!!
        for (r in listOf(Res.GATE, Res.FHD, Res.UHD).filter { it in c.sizesFor(l) }) {
            meter = null
            open { it.copy(res = r) }
            val f = film(2500)
            val t = tracks(f).getValue("video")
            assertEquals(c.size.width, t.format.getInteger(MediaFormat.KEY_WIDTH)); assertEquals(c.size.height, t.format.getInteger(MediaFormat.KEY_HEIGHT))
            Tools.note("size-${r.name}", PhoneCheck.describe(f) + ", ${t.times.size} frames, dropped report $said, live ${c.measuredFps}")
            main { c.pause() }
        }
    }

    @Test fun slowMotionStretchesTime() {
        val l = c.probe.main!!
        if (c.ratesFor(l, Res.HD).none { it.first == 60 }) return
        open { it.copy(fps = 60, slowTo = 24) }
        val f = film(if (virtual) 5000 else 2000)
        val t = check(f, "clip-slow", 1280, 720, 24, false)
        assertTrue("ends at ${t.getValue("video").times.last()}", t.getValue("video").times.last() > if (virtual) 400_000 else 2_500_000)
    }

    /** The route that 120 and 240 frames use, tried at an ordinary speed. */
    @Test fun theCameraCanFeedTheEncoderItself() {
        open { it }
        Controller.alwaysDirect = true
        repeat(2) {
            val f = film(5000)
            check(f, "clip-direct", 1280, 720, 24, false)
            // The picture on screen has to come back before the next take.
            meter = null
            Tools.until(20_000, "the picture after a take, $said") { c.streaming && meter != null }
        }
    }

    @Test fun straightFromTheSensor() {
        // Building raw pictures without a graphics chip is very slow, so this films a small one.
        Controller.testSize = Size(480, 272)
        val (l, r) = c.probe.lenses.filter { it.listed }.flatMap { l -> listOf(Res.FHD, Res.UHD).map { l to it } }.firstOrNull { (l, r) -> Source.RAW in c.sourcesFor(l, r) }
            ?: run { Tools.note("sensor-direct", "this phone has no raw picture big enough"); return }
        main { c.change { it.copy(source = Source.RAW, res = r, lensKey = l.key, codec = Codec.AVC, mbps = 12, fps = 24) }; c.resume(0) }
        Tools.until(12_000, "the camera, $said") { c.streaming }
        Thread.sleep(15_000)
        if (meter == null) android.util.Log.w("HalflightTest", "raw after 15 s, drawing at ${c.renderer.where()}")
        Tools.until(60_000, "light readings, $said, live ${c.measuredFps}, drawing at ${c.renderer.where()}") { meter != null }
        val m = meter!!
        Tools.note("sensor-direct", "lens ${l.key} source ${c.source} ${c.size}, said $said, light ${m.light}, clipped ${m.clipped}, iso ${c.liveIso} shutter ${c.liveShutter} live ${c.measuredFps} gains ${c.lastInfo?.gains?.toList()} matrix ${c.lastInfo?.matrix?.toList()}")
        assertEquals("said $said", Source.RAW, c.source)
        assertTrue("light ${m.light}", m.light > 0.001)
        val f = film(6000)
        assertTrue(tracks(f).getValue("video").times.isNotEmpty())
        frame(f, "clip-raw")
    }

    @Test fun everyLensOpens() {
        for (l in c.probe.lenses) {
            meter = null
            open { it.copy(lensKey = l.key) }
            Thread.sleep(500)
            frame(film(1800), "lens-${l.key.replace('/', '-')}")
            main { c.pause() }
        }
    }

    @Test fun leavingInTheMiddleOfATakeKeepsTheClip() {
        open { it }
        latch = CountDownLatch(1)
        assertTrue(main { c.startRecording() })
        Thread.sleep(2000)
        main { c.pause() }
        assertTrue(latch.await(8, TimeUnit.SECONDS))
        // How many frames fit in two seconds depends on the machine. What matters is a file that opens.
        val kept = tracks(clips.single().file!!).getValue("video").times
        assertTrue("only ${kept.size} frames", kept.size > 5)
        // And it can come back.
        meter = null
        main { c.resume(90) }
        Tools.until(12_000, "the camera again") { c.streaming && meter != null }
    }

    @Test fun startAndStopManyTimes() {
        open { it }
        repeat(6) { film(400L + it * 150) }
    }

    @Test fun theGalleryGetsTheClip() {
        c.privateFolder = null
        open { it }
        latch = CountDownLatch(1)
        assertTrue(main { c.startRecording() })
        Thread.sleep(2000)
        main { c.stopRecording() }
        assertTrue(latch.await(10, TimeUnit.SECONDS))
        val u = clips.single().uri!!
        val cr = Tools.inst.targetContext.contentResolver
        cr.query(u, arrayOf("is_pending", "relative_path", "duration", "_size"), null, null, null)!!.use {
            assertTrue(it.moveToFirst()); assertEquals(0, it.getInt(0)); assertEquals("DCIM/Halflight/", it.getString(1)); assertTrue("size ${it.getLong(3)}", it.getLong(3) > if (virtual) 5_000 else 50_000)
        }
        cr.delete(u, null, null)
    }
}
