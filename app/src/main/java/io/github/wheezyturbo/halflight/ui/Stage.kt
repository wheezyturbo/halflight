package io.github.wheezyturbo.halflight.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import kotlin.math.roundToInt

/**
 * Places the picture and the controls. Held sideways, the picture fills the height and the controls
 * sit under the right thumb. Held upright, the picture is on top and the controls are below it.
 */
@SuppressLint("ViewConstructor")
class Stage(context: Context) : ViewGroup(context) {
    lateinit var picture: View
    lateinit var overlay: Overlay
    lateinit var tools: List<View>
    lateinit var chips: List<View>
    lateinit var ruler: Ruler
    lateinit var record: View
    lateinit var thumb: View
    lateinit var settings: View
    lateinit var ideas: View
    lateinit var marks: List<View>
    lateinit var message: View
    lateinit var sheet: Sheet
    var lenses: List<View> = emptyList()

    /** Width over height of the picture when the phone is on its side. */
    var aspect = 16f / 9
        set(v) { if (field != v) { field = v; requestLayout() } }

    val wide: Boolean get() = width >= height
    private val safe = Rect()

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val i = insets.getInsets(WindowInsets.Type.displayCutout() or WindowInsets.Type.systemBars())
            safe.set(i.left, i.top, i.right, i.bottom)
        } else insets.displayCutout?.let { safe.set(it.safeInsetLeft, it.safeInsetTop, it.safeInsetRight, it.safeInsetBottom) }
        requestLayout()
        return insets
    }

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), MeasureSpec.getSize(h))

    private fun View.put(x: Float, y: Float, w: Float, h: Float) {
        measure(MeasureSpec.makeMeasureSpec(w.roundToInt(), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(h.roundToInt(), MeasureSpec.EXACTLY))
        layout(x.roundToInt(), y.roundToInt(), x.roundToInt() + measuredWidth, y.roundToInt() + measuredHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = (r - l).toFloat()
        val h = (b - t).toFloat()
        if (w >= h) sideways(w, h) else upright(w, h)
        sheet.shape(w >= h, if (w >= h) safe.right else safe.bottom)
        sheet.put(0f, 0f, w, h)
    }

    private fun sideways(w: Float, h: Float) {
        val rail = dp(172f)
        val left = safe.left.toFloat()
        val room = w - left - safe.right - rail
        var pw = h * aspect
        var ph = h
        if (pw > room) { pw = room; ph = pw / aspect }
        val px = left + ((room - pw) / 2).coerceAtLeast(0f)
        val py = (h - ph) / 2
        picture.put(px, py, pw, ph)
        overlay.topPad = 0f
        overlay.bottomPad = dp(56f)
        overlay.leftPad = dp(48f)
        overlay.put(px, py, pw, ph)

        val tool = minOf(dp(46f), (ph - dp(70f)) / tools.size)
        tools.forEachIndexed { i, v -> v.put(px + dp(4f), py + dp(8f) + i * tool, dp(46f), tool) }
        val cw = minOf(dp(84f), (pw - dp(60f)) / chips.size)
        val cx = px + (pw - cw * chips.size) / 2 + dp(20f)
        chips.forEachIndexed { i, v -> v.put(cx + i * cw, py + ph - dp(54f), cw, dp(50f)) }

        val rx = w - safe.right - rail
        ruler.upright = true
        ruler.put(rx, 0f, dp(84f), h)
        val bx = rx + dp(88f)
        val bw = rail - dp(92f)
        val rec = dp(78f)
        settings.put(bx + (bw - dp(48f)) / 2, dp(8f), dp(48f), dp(48f))
        ideas.put(bx + (bw - dp(48f)) / 2, dp(58f), dp(48f), dp(48f))
        record.put(bx + (bw - rec) / 2, h / 2 - rec / 2, rec, rec)
        val lh = dp(40f)
        val lw = dp(50f)
        thumb.put(bx + (bw - dp(56f)) / 2, h - dp(66f), dp(56f), dp(56f))
        // Lens buttons sit in the corner of the picture nearest the thumb.
        lenses.forEachIndexed { i, v -> v.put(px + pw - (lenses.size - i) * lw - dp(10f), py + ph - dp(100f), lw, lh) }
        marks.forEachIndexed { i, v -> v.put(px + pw - (marks.size - i) * dp(96f) - dp(10f), py + ph - dp(150f), dp(90f), dp(42f)) }
        message.put(px + dp(110f), py + dp(64f), pw - dp(290f), dp(64f))
    }

    private fun upright(w: Float, h: Float) {
        val top = safe.top.toFloat()
        val controls = dp(176f)
        var ph = w * aspect
        var pw = w
        val room = h - safe.bottom - controls
        val below = ph <= room - top
        val py = if (below) top else 0f
        if (ph > room) { ph = room; pw = ph / aspect }
        val px = (w - pw) / 2
        picture.put(px, py, pw, ph)
        overlay.topPad = if (below) 0f else top
        overlay.bottomPad = dp(108f)
        overlay.leftPad = 0f
        overlay.put(px, py, pw, ph)

        val bottom = py + ph
        val tool = dp(46f)
        tools.forEachIndexed { i, v -> v.put(px + dp(4f), py + overlay.topPad + dp(74f) + i * tool, dp(46f), tool) }
        val cw = w / chips.size
        chips.forEachIndexed { i, v -> v.put(i * cw, bottom - dp(54f), cw, dp(50f)) }
        val lw = dp(52f)
        val lx = (w - lenses.size * lw) / 2
        lenses.forEachIndexed { i, v -> v.put(lx + i * lw, bottom - dp(98f), lw, dp(40f)) }
        marks.forEachIndexed { i, v -> v.put(w - (marks.size - i) * dp(96f) - dp(8f), bottom - dp(150f), dp(90f), dp(42f)) }

        ruler.upright = false
        ruler.put(0f, bottom, w, dp(62f))
        val left = h - safe.bottom - bottom - dp(62f)
        val rec = minOf(dp(84f), left - dp(8f))
        val cy = bottom + dp(62f) + left / 2
        record.put(w / 2 - rec / 2, cy - rec / 2, rec, rec)
        thumb.put(dp(24f), cy - dp(28f), dp(56f), dp(56f))
        settings.put(w - dp(72f), cy - dp(24f), dp(48f), dp(48f))
        ideas.put(w - dp(124f), cy - dp(24f), dp(48f), dp(48f))
        message.put(dp(56f), py + overlay.topPad + dp(84f), w - dp(72f), dp(72f))
    }
}
