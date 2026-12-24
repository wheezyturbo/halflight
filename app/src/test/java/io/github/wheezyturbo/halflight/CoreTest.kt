package io.github.wheezyturbo.halflight

import io.github.wheezyturbo.halflight.core.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.log2

class CoreTest {
    @Test fun halflogKeepsItsPromisedValues() {
        assertEquals(0.092, HalfLog.encode(0.0), 0.002)
        assertEquals(0.402, HalfLog.encode(0.18), 0.002)
        assertEquals(0.687, HalfLog.encode(1.0), 0.002)
        assertEquals(0.935, HalfLog.encode(4.0), 0.002)
        var x = 0.0
        while (x < 4) { assertEquals(x, HalfLog.decode(HalfLog.encode(x)), 1e-9); x += 0.013 }
    }

    @Test fun tonemapCurveFollowsHalfLogClosely() {
        for (n in listOf(16, 32, 64, 128)) {
            val p = HalfLog.tonemapPoints(n)
            assertEquals(n * 2, p.size)
            assertEquals(0f, p[0], 0f); assertEquals(1f, p[p.size - 2], 0f)
            for (i in 1 until n) { assertTrue(p[i * 2] > p[i * 2 - 2]); assertTrue(p[i * 2 + 1] > p[i * 2 - 1]) }
            var worst = 0.0
            for (k in 0..4000) {
                val x = k / 4000.0
                val i = (1 until n).first { p[it * 2] >= x }
                val a = p[i * 2 - 2]; val b = p[i * 2]
                val y = p[i * 2 - 1] + (p[i * 2 + 1] - p[i * 2 - 1]) * (x - a) / (b - a)
                worst = maxOf(worst, abs(y - HalfLog.encode(x * HalfLog.CLIP)))
            }
            if (n >= 64) assertTrue("$n points: off by $worst", worst < 5.3 / 255)
        }
    }

    @Test fun tonemapCurveSurvivesACameraThatIgnoresTheSpacing() {
        // The Poco F6 takes the outputs as if the inputs were evenly spaced.
        val p = HalfLog.tonemapPoints(64)
        for (i in 0 until 64) {
            assertEquals(i / 63f, p[i * 2], 1e-6f)
            assertEquals(HalfLog.encode(i / 63.0 * HalfLog.CLIP), p[i * 2 + 1].toDouble(), 1e-5)
        }
    }

    @Test fun updateNotesAreReadStrictly() {
        val good = "code=6\nname=0.6.0\nfile=Halflight-0.6.0.apk\nsize=350000\nsha256=${"ab".repeat(32)}\nmin=29\nnotes=Better = nicer.\nlater=thing\n"
        val n = UpdateNote.parse(good)
        assertEquals(6L, n.code); assertEquals("Halflight-0.6.0.apk", n.file); assertEquals("Better = nicer.", n.notes)
        for ((a, b) in listOf("Halflight-0.6.0.apk" to "../evil.apk", "Halflight-0.6.0.apk" to "a/b.apk", "Halflight-0.6.0.apk" to "a..b.apk", "Halflight-0.6.0.apk" to "x.zip",
            "name=0.6.0" to "name=0.6/../../x", "code=6" to "code=-6", "code=6" to "", "size=350000" to "size=0", "size=350000" to "size=999999999",
            "ab".repeat(32) to "ab".repeat(31), "min=29" to "min=")) {
            assertNotEquals(good, good.replace(a, b))
            assertThrows("$a to $b", IllegalArgumentException::class.java) { UpdateNote.parse(good.replace(a, b)) }
        }
        assertThrows(IllegalArgumentException::class.java) { UpdateNote.parse("<html>not found</html>") }
        assertThrows(IllegalArgumentException::class.java) { UpdateNote.parse(good + "x".repeat(9000)) }
    }

    @Test fun skippingHasToLastBeforeItCounts() {
        val w = SkipWatch(60, 0.03)
        fun stretch(skips: Int): Boolean { var hit = false; for (i in 0 until 60) hit = w.picture(if (i < skips) 1 else 0) || hit; return hit }
        assertFalse(stretch(10)); assertFalse(stretch(1)); assertFalse(stretch(10)); assertTrue(stretch(8))
        w.reset()
        repeat(5) { assertFalse(stretch(1)) }
    }

    @Test fun looksKeepMiddleGreyAndNeverFold() {
        val o = DoubleArray(3)
        for (l in Look.all) {
            var last = -1.0
            for (i in 0..1000) {
                val y = i / 1000.0
                l.apply(y, y, y, o)
                for (v in o) assertTrue("${l.id} $y gave $v", v.isFinite() && v in 0.0..1.0)
                assertTrue("${l.id} folds at $y", o[1] >= last - 1e-6)
                last = o[1]
            }
            val black = DoubleArray(3).also { l.apply(HalfLog.encode(0.0), HalfLog.encode(0.0), HalfLog.encode(0.0), it) }
            val white = DoubleArray(3).also { l.apply(HalfLog.encode(4.0), HalfLog.encode(4.0), HalfLog.encode(4.0), it) }
            assertTrue("${l.id} black ${black[1]}", black[1] < 0.09)
            assertTrue("${l.id} white ${white[1]}", white[1] > 0.93)
        }
        Look.byId("clean")!!.apply(HalfLog.encode(0.18), HalfLog.encode(0.18), HalfLog.encode(0.18), o)
        for (v in o) assertEquals(0.489, v, 0.004)
        Look.byId("silver")!!.apply(0.6, 0.3, 0.4, o)
        assertEquals(o[0], o[1], 1e-9); assertEquals(o[1], o[2], 1e-9)
    }

    @Test fun cubeFilesSurviveARoundTripAndBadOnesAreRefused() {
        val a = Look.all[1].toLut(17)
        val b = CubeLut.parse(a.toCube())
        assertEquals(17, b.size)
        for (i in a.data.indices) assertEquals(a.data[i], b.data[i], 2e-6f)
        assertEquals("X", CubeLut.parse("\uFEFF# hi\r\nTITLE \"X\"\r\nLUT_3D_SIZE 2\r\n" + "0 0 0\r\n".repeat(8)).title)
        for (bad in listOf("", "hello", "LUT_1D_SIZE 4\n0 0 0", "LUT_3D_SIZE 2\n0 0 0", "LUT_3D_SIZE 2\n" + "0 0 0\n".repeat(9), "LUT_3D_SIZE 900", "0 0 0", "LUT_3D_SIZE 2\n0 x 0", "LUT_3D_SIZE 2\nNaN 0 0")) {
            assertThrows(bad, IllegalArgumentException::class.java) { CubeLut.parse(bad) }
        }
    }

    @Test fun naturalShutterAvoidsFlicker() {
        assertEquals(20_000_000L, Exposure.naturalShutter(24, 50))
        assertEquals(20_000_000L, Exposure.naturalShutter(25, 50))
        assertEquals(20_000_000L, Exposure.naturalShutter(30, 50))
        assertEquals(10_000_000L, Exposure.naturalShutter(50, 50))
        assertEquals(10_000_000L, Exposure.naturalShutter(60, 50))
        assertEquals(16_666_667L, Exposure.naturalShutter(30, 60))
        assertEquals(8_333_333L, Exposure.naturalShutter(60, 60), )
        assertTrue(Exposure.isFlickerSafe(20_000_000, 50)); assertFalse(Exposure.isFlickerSafe(16_666_667, 50))
        for (fps in listOf(24, 25, 30, 50, 60, 120)) for (hz in listOf(50, 60)) {
            assertTrue(Exposure.naturalShutter(fps, hz) <= 1_000_000_000L / fps)
            val s = Exposure.shutterStops(fps, hz, 10_000, 1_000_000_000)
            assertEquals(s, s.sortedDescending()); assertTrue(s.first() <= 1_000_000_000L / fps)
        }
        assertEquals("1/50", Exposure.shutterLabel(20_000_000)); assertEquals("173°", Exposure.angleLabel(20_000_000, 24))
        assertEquals(64, Exposure.ndFor(6.1))
    }

    /** Runs auto exposure against a make-believe camera that answers four frames late. */
    private fun settle(light: Double, limits: AutoExposure.Limits, frames: Int = 200, change: (Int) -> Double = { light }): List<AutoExposure.Setting> {
        val ae = AutoExposure()
        val pipe = ArrayDeque(List(4) { 400.0 * 20_000_000 })
        val out = mutableListOf<AutoExposure.Setting>()
        for (i in 0 until frames) {
            val e = pipe.removeFirst()
            val seen = (change(i) * e).coerceAtMost(4.0)
            val s = ae.next(seen, if (seen >= 3.9) 0.8 else 0.0, e, 0.0, 20_000_000, limits)
            pipe.addLast(s.iso.toDouble() * s.shutter)
            out += s
        }
        return out
    }

    @Test fun autoExposureSettlesWithoutPumping() {
        val lim = AutoExposure.Limits(50, 6400, 20_000, true)
        for (stops in -4..12) {
            val light = 0.16 / (400.0 * 20_000_000) * Math.pow(2.0, stops.toDouble())
            val r = settle(light, lim)
            val end = r.last()
            val level = light * end.iso * end.shutter
            if (end.iso in 51..6399 || end.shutter in 20_001..19_999_999) assertTrue("$stops stops ended at $level", abs(log2(level / 0.162)) < 0.2)
            // Steady at the end: no hunting.
            assertTrue(r.takeLast(30).map { it.iso.toLong() * it.shutter }.toSet().size <= 3)
            if (end.iso > 50) assertEquals("shutter must hold while ISO can still move", 20_000_000L, end.shutter)
        }
        // A step in light is met by a steady climb that never overshoots by more than a fifth of a stop.
        val base = 0.16 / (400.0 * 20_000_000)
        val r = settle(base, lim, 300) { if (it < 100) base else base / 4 }
        val top = r.drop(100).maxOf { it.iso }
        assertTrue("overshot to $top", top < 1600 * 1.18)
        assertTrue(r.last().iso > 1400)
    }

    @Test fun autoExposureRespectsAFixedShutter() {
        val r = settle(0.16 / (400.0 * 20_000_000) * 64, AutoExposure.Limits(50, 3200, 20_000, false))
        assertEquals(20_000_000L, r.last().shutter); assertEquals(50, r.last().iso); assertTrue(r.last().overBy > 1.5)
    }

    @Test fun whiteBalanceKeepsGreyGreyAndRisesWithTemperature() {
        var last = 0f
        for (k in 2000..10000 step 100) {
            val w = WhiteBalance.compute(k, 0, SensorColor.GENERIC)
            for (r in 0..2) assertEquals(1.0, w.matrix[r * 3] + w.matrix[r * 3 + 1] + w.matrix[r * 3 + 2], 1e-9)
            assertEquals(1f, w.gains.min(), 1e-4f); assertTrue(w.gains.all { it.isFinite() && it < 12f })
            val ratio = w.gains[0] / w.gains[3]
            assertTrue("$k: $ratio after $last", ratio > last)
            last = ratio
            assertTrue("estimate for $k", abs(WhiteBalance.estimate((w.gains[0] / w.gains[1]).toDouble(), (w.gains[3] / w.gains[1]).toDouble(), SensorColor.GENERIC) - k) <= 75)
        }
        val d65 = WhiteBalance.whiteXyz(6504.0, 0)
        assertEquals(0.9505, d65[0], 0.004); assertEquals(1.0888, d65[2], 0.01)
        val a = WhiteBalance.whiteXyz(2856.0, 0)
        assertEquals(1.0985, a[0], 0.01); assertEquals(0.3558, a[2], 0.01)
        // Plus is magenta (less green), minus is green.
        val g = { t: Int -> WhiteBalance.compute(5000, t, SensorColor.GENERIC).gains.let { it[1] / (it[0] * it[3]) } }
        assertTrue(g(30) < g(0)); assertTrue(g(-30) > g(0))
    }

    @Test fun brokenColourDataFallsBack() {
        val z = DoubleArray(9)
        // With a starting point from auto balance, asking for the same temperature changes nothing.
        val auto = WhiteBalance.Anchor(floatArrayOf(2.1f, 1f, 1f, 1.7f), SensorColor.IDENTITY, 5200)
        for (i in 0..3) assertEquals(auto.gains[i], WhiteBalance.from(auto, 5200, 0).gains[i], 1e-3f)
        val warm = WhiteBalance.from(auto, 8000, 0).gains
        assertTrue(warm[0] / warm[3] > 2.1f / 1.7f)
        val w = WhiteBalance.compute(5000, 0, SensorColor(2856.0, 6504.0, z, z, z, z))
        assertTrue(w.gains.all { it.isFinite() })
    }

    @Test fun pacerMakesAnEvenGrid() {
        val p = FramePacer(24)
        val d = 1_000_000_000.0 / 24
        val rnd = java.util.Random(4)
        var writes = 0
        for (i in 0 until 2400) {
            if (i == 100 || i == 101 || i == 900) continue
            writes += p.accept(7_000_000_000L + (i * d + rnd.nextGaussian() * 2_000_000).toLong())
        }
        assertEquals(2400L, p.frames); assertEquals(3L, p.dropped); assertEquals(2400, writes)
        assertEquals(2399 * 1_000_000_000L / 24, p.ptsNs())
        // A 60 frame camera feeding a 24 frame file keeps two frames in five.
        val q = FramePacer(24)
        var kept = 0
        for (i in 0 until 600) kept += q.accept((i * 1e9 / 60).toLong())
        assertEquals(240.0, kept.toDouble(), 1.0); assertEquals(0L, q.dropped)
        val s = FramePacer(120, 24)
        for (i in 0 until 120) s.accept((i * 1e9 / 120).toLong())
        assertEquals(119 * 1_000_000_000L / 24, s.ptsNs())
    }

    @Test fun timecodeAndMains() {
        assertEquals("00:01:01:05", Timecode.of(24L * 61 + 5, 24))
        assertEquals(50, Settings.mainsFor("US", "Asia/Kolkata")); assertEquals(60, Settings.mainsFor("GB", "America/New_York"))
        assertEquals(60, Settings.mainsFor("US", "UTC")); assertEquals(50, Settings.mainsFor("IN", "UTC"))
    }
}
