package io.github.wheezyturbo.halflight

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.util.Size
import androidx.test.platform.app.InstrumentationRegistry
import io.github.wheezyturbo.halflight.camera.Lens
import io.github.wheezyturbo.halflight.core.SensorColor
import java.io.File

object Tools {
    val inst get() = InstrumentationRegistry.getInstrumentation()

    val out: File by lazy {
        val d = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
        (if (d != null) File(d) else inst.targetContext.getExternalFilesDir("tests")!!).apply { mkdirs() }
    }

    fun note(name: String, text: String) {
        Log.i("HalflightTest", "$name: $text")
        File(out, "$name.txt").writeText(text)
        inst.sendStatus(2, Bundle().apply { putString("note", "$name: ${text.take(300)}") })
    }

    fun shot(name: String) {
        inst.waitForIdleSync()
        Thread.sleep(400)
        val b = inst.uiAutomation.takeScreenshot() ?: return
        picture(name, b)
    }

    fun picture(name: String, b: Bitmap) { File(out, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }

    fun until(ms: Long, what: String, ready: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (ready()) return; Thread.sleep(40) }
        if (!ready()) throw AssertionError("Waited too long for $what")
    }

    /** A made-up lens, for tests that need no camera. */
    fun lens(cfa: Int = 0, raw: List<Lens.RawSize> = emptyList(), black: IntArray = IntArray(4) { 64 }, white: Int = 1023) = Lens(
        id = "0", physicalId = null, listed = true, front = false, focalMm = 5f, eqFocalMm = 25f, aperture = 1.6f, hardwareLevel = 3,
        capabilities = setOf(0, 1, 2, 3), isoMin = 50, isoMax = 6400, analogIsoMax = 3200, shutterMin = 20_000, shutterMax = 500_000_000,
        maxFrameDuration = 500_000_000, sizes = listOf(Size(1920, 1080)), minDurations = emptyMap(), rawSizes = raw, highSpeed = emptyList(),
        fpsRanges = listOf(30..30), tonemapModes = setOf(0), tonemapPoints = 64, oisModes = setOf(0), eisModes = setOf(0), nrModes = setOf(0),
        edgeModes = setOf(0), afModes = setOf(0), awbModes = setOf(0), afRegions = 1, hlg10 = false, dynamicRangeNames = emptyList(),
        hlgNeedsRecordingOnly = false, minFocusDiopters = 10f, hyperfocalDiopters = 0f, focusCalibrated = true, sensorColor = SensorColor.GENERIC,
        realtimeClock = true, activeArray = Rect(0, 0, 4096, 3072), sensorOrientation = 90, zoomMin = 1f, zoomMax = 10f, hasFlash = true,
        whiteLevel = white, blackLevel = black, cfa = cfa,
    )
}
