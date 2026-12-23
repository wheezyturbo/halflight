package io.github.wheezyturbo.halflight.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.HapticFeedbackConstants
import android.view.View

/** One setting under the picture: its name, its value, and whether it runs by itself. */
class Chip(context: Context, private val name: String) : View(context) {
    private val top = Type.paint(context.sp(10f), Ink.QUIET).apply { textAlign = Paint.Align.CENTER }
    private val main = Type.paint(context.sp(15f), Ink.TEXT).apply { textAlign = Paint.Align.CENTER }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG)
    private var value = ""
    private var auto = false
    private var alert = false

    init { isClickable = true; isFocusable = true; contentDescription = name }

    fun show(value: String, auto: Boolean, selected: Boolean, alert: Boolean = false) {
        if (this.value == value && this.auto == auto && isSelected == selected && this.alert == alert) return
        this.value = value
        this.auto = auto
        this.alert = alert
        isSelected = selected
        contentDescription = "$name $value${if (auto) ", automatic" else ""}"
        invalidate()
    }

    override fun performClick(): Boolean { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); return super.performClick() }

    override fun onDraw(c: Canvas) {
        val x = width / 2f
        val y = height / 2f
        if (isSelected) {
            mark.color = Ink.EMBER_DIM
            c.drawRoundRect(dp(2f), dp(3f), width - dp(2f), height - dp(3f), dp(9f), dp(9f), mark)
        }
        top.color = if (isSelected) Ink.EMBER else Ink.QUIET
        val head = if (auto) "$name · A" else name
        top.textSize = context.sp(10f)
        val tw = top.measureText(head)
        if (tw > width - dp(5f)) top.textSize *= (width - dp(5f)) / tw
        c.drawText(head, x, y - dp(6f), top)
        main.color = if (alert) Ink.EMBER else Ink.TEXT
        main.textSize = context.sp(15f)
        val room = width - dp(6f)
        val w = main.measureText(value)
        if (w > room) main.textSize *= room / w
        c.drawText(value, x, y + dp(14f), main)
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
}

class LensButton(context: Context) : View(context) {
    private val text = Type.paint(context.sp(13f)).apply { textAlign = Paint.Align.CENTER }
    private val back = Paint(Paint.ANTI_ALIAS_FLAG)
    var label = ""
        set(v) { field = v; contentDescription = "Lens $v"; invalidate() }

    init { isClickable = true; isFocusable = true }

    override fun setSelected(s: Boolean) { super.setSelected(s); invalidate() }

    override fun onDraw(c: Canvas) {
        back.color = if (isSelected) Ink.TEXT else Ink.SHADE
        val r = minOf(width, height) / 2f - dp(4f)
        c.drawRoundRect(dp(2f), height / 2f - r, width - dp(2f), height / 2f + r, r, r, back)
        text.color = if (isSelected) Ink.NIGHT else Ink.TEXT
        c.drawText(label, width / 2f, height / 2f + text.textSize * 0.36f, text)
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
}

/** The record button. A ring of dusk light that closes into a red square while recording. */
class RecordButton(context: Context) : View(context) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val core = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ink.REC }
    private var open = 0f
    var recording = false
        set(v) {
            if (field == v) return
            field = v
            contentDescription = if (v) "Stop recording" else "Record"
            android.animation.ValueAnimator.ofFloat(open, if (v) 1f else 0f).apply {
                duration = 180
                addUpdateListener { open = it.animatedValue as Float; invalidate() }
                start()
            }
        }

    init { isClickable = true; isFocusable = true; contentDescription = "Record" }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        ring.shader = android.graphics.LinearGradient(0f, 0f, 0f, h.toFloat(), Ink.EMBER, Ink.DUSK, Shader.TileMode.CLAMP)
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }
    override fun performClick(): Boolean { performHapticFeedback(HapticFeedbackConstants.CONFIRM); return super.performClick() }

    override fun onDraw(c: Canvas) {
        val x = width / 2f
        val y = height / 2f
        val r = minOf(width, height) / 2f - dp(4f)
        ring.strokeWidth = dp(3.5f)
        c.drawCircle(x, y, r, ring)
        val half = (r - dp(7f)) * (1f - 0.45f * open) * if (isPressed) 0.93f else 1f
        val corner = half * (1f - 0.72f * open)
        c.drawRoundRect(x - half, y - half, x + half, y + half, corner, corner, core)
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
}

/** The last clip, as a small round picture. */
@SuppressLint("ViewConstructor")
class ClipThumb(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Ink.LINE }
    private var picture: Bitmap? = null

    init { isClickable = true; isFocusable = true; contentDescription = "Last clip" }

    fun show(b: Bitmap?) { picture = b; place(); invalidate() }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = place()

    private fun place() {
        val b = picture ?: return
        if (width == 0) return
        val s = maxOf(width.toFloat() / b.width, height.toFloat() / b.height)
        paint.shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
            setLocalMatrix(Matrix().apply { setScale(s, s); postTranslate((width - b.width * s) / 2, (height - b.height * s) / 2) })
        }
    }

    private val icon = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f; color = Ink.TEXT; strokeJoin = Paint.Join.ROUND }

    override fun onDraw(c: Canvas) {
        val m = dp(4f)
        val r = RectF(m, m, width - m, height - m)
        if (picture != null) c.drawRoundRect(r, dp(12f), dp(12f), paint)
        else {
            val s = r.width() * 0.5f / 24f * 1.1f
            c.save(); c.translate(width / 2f - 12 * s, height / 2f - 12 * s); c.scale(s, s); Icon.CLIPS.draw(c, icon); c.restore()
        }
        line.strokeWidth = dp(1.5f)
        c.drawRoundRect(r, dp(12f), dp(12f), line)
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
}
