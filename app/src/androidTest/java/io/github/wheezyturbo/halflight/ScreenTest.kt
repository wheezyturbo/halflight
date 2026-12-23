package io.github.wheezyturbo.halflight

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Opens the app like a person would, presses things, and keeps pictures of every screen. */
@RunWith(AndroidJUnit4::class)
class ScreenTest {
    @get:Rule val allow: GrantPermissionRule = GrantPermissionRule.grant(*Permissions.all)

    @Before fun fresh() { Tools.inst.targetContext.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().clear().putString("res", "HD").commit() }

    private fun all(v: View): Sequence<View> = sequence { yield(v); if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(all(v.getChildAt(i))) }

    private fun MainActivity.find(name: String): View = all(window.decorView).firstOrNull {
        it.visibility == View.VISIBLE && (it.contentDescription?.toString()?.startsWith(name) == true || (it is TextView && it.text.toString() == name))
    } ?: throw AssertionError("no $name on screen")

    private fun MainActivity.tap(name: String) {
        var v: View? = find(name)
        while (v != null && !v.hasOnClickListeners()) v = v.parent as? View
        assertNotNull("$name can't be pressed", v)
        v!!.performClick()
    }

    private fun walk(s: ActivityScenario<MainActivity>, way: String) {
        fun act(f: (MainActivity) -> Unit) = s.onActivity(f)
        fun ready() = Tools.until(15_000, "the camera on screen") { var ok = false; act { ok = it.control.streaming && it.control.liveIso > 0 }; ok }
        ready()
        Thread.sleep(2500)
        Tools.shot("$way-1-main")
        for ((i, d) in listOf("SHUTTER", "ISO", "WHITE", "TINT", "FOCUS", "ZOOM").withIndex()) { act { it.tap(d) }; if (i < 3 || d == "FOCUS") Tools.shot("$way-2-${d.lowercase()}") }
        act { it.tap("Scopes") }; Thread.sleep(300)
        act { it.tap("Focus outline") }
        act { it.tap("Zebra stripes") }
        act { it.tap("Frame guide") }
        Tools.shot("$way-3-helpers")
        act { it.tap("Exposure colours") }
        Tools.shot("$way-4-exposure-colours")
        act { it.tap("Exposure colours"); it.tap("Focus outline"); it.tap("Zoom in to check") }
        Tools.shot("$way-5-loupe")
        act { it.tap("Zoom in to check") }
        act { it.tap("Look") }; Tools.shot("$way-6-looks")
        act { it.tap("Amber Hour") }; Tools.shot("$way-6-looks-amber")
        act { it.tap("Close"); it.tap("Shot ideas") }; Tools.shot("$way-7-ideas")
        act { it.tap("Close"); it.tap("Settings") }; Tools.shot("$way-8-settings")
        act { it.tap("Close") }
        act { it.tap("Record") }
        Thread.sleep(2500)
        Tools.shot("$way-9-recording")
        act { assertTrue(it.control.recording); assertEquals(ActivityInfo.SCREEN_ORIENTATION_LOCKED, it.requestedOrientation); it.tap("Stop recording") }
        Tools.until(10_000, "the clip") { var ok = false; act { ok = !it.control.busy && !it.control.recording }; ok }
        Thread.sleep(800)
        Tools.shot("$way-9-after")
    }

    private fun open(turn: Int, then: (ActivityScenario<MainActivity>) -> Unit) {
        ActivityScenario.launch<MainActivity>(Intent(Tools.inst.targetContext, MainActivity::class.java)).use { s ->
            Tools.inst.uiAutomation.setRotation(turn)
            Thread.sleep(1500)
            Tools.shot("intro-$turn")
            s.onActivity { it.tap("Ready to post") }
            then(s)
            Tools.inst.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_UNFREEZE)
        }
    }

    @Test fun upright() = open(android.app.UiAutomation.ROTATION_FREEZE_0) { walk(it, "upright") }

    @Test fun sideways() = open(android.app.UiAutomation.ROTATION_FREEZE_90) { walk(it, "sideways") }

    @Test fun turning() {
        open(android.app.UiAutomation.ROTATION_FREEZE_0) { s ->
            Thread.sleep(3000)
            Tools.inst.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_90)
            Thread.sleep(2500)
            Tools.shot("turned-90")
            Tools.inst.uiAutomation.setRotation(android.app.UiAutomation.ROTATION_FREEZE_270)
            Thread.sleep(2000)
            Tools.shot("turned-270")
            s.onActivity { assertTrue(it.control.streaming) }
        }
    }

    @Test fun phoneCheckRunsToTheEnd() {
        Tools.inst.targetContext.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putBoolean("introDone", true).putString("res", "HD").commit()
        ActivityScenario.launch(MainActivity::class.java).use { s ->
            Tools.until(15_000, "the camera") { var ok = false; s.onActivity { ok = it.control.streaming }; ok }
            s.onActivity { it.tap("Settings"); it.tap("Check this phone"); it.tap("Start") }
            Thread.sleep(3000)
            Tools.shot("check-running")
            val f = java.io.File(Tools.inst.targetContext.filesDir, "phone-check.txt")
            Tools.until(240_000, "the report") { f.exists() }
            Tools.note("phone-check-full", f.readText())
            Tools.shot("check-done")
            s.onActivity { assertNull(it.control.privateFolder); assertEquals(100, it.control.settings.mbps) }
        }
    }
}
