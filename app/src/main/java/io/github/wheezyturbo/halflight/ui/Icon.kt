package io.github.wheezyturbo.halflight.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.HapticFeedbackConstants
import android.view.View

/** The app's icons, drawn on a 24 by 24 grid. */
enum class Icon(val draw: (Canvas, Paint) -> Unit) {
    LOOK({ c, p ->
        c.drawCircle(12f, 9f, 5.2f, p); c.drawCircle(8.6f, 15f, 5.2f, p); c.drawCircle(15.4f, 15f, 5.2f, p)
    }),
    PEAK({ c, p ->
        c.drawPath(Path().apply { moveTo(3f, 18f); lineTo(9f, 7f); lineTo(13f, 14f); lineTo(15.5f, 10f); lineTo(21f, 18f); close() }, p)
    }),
    ZEBRA({ c, p ->
        c.drawRoundRect(RectF(3.5f, 5f, 20.5f, 19f), 2.5f, 2.5f, p)
        for (i in 0..3) c.drawLine(5f + i * 4f, 18.4f, 8.6f + i * 4f, 5.6f, p)
    }),
    FALSE({ c, p ->
        c.drawCircle(12f, 12f, 8.2f, p); c.drawLine(12f, 3.8f, 12f, 20.2f, p)
        c.drawLine(12f, 8f, 19f, 8f, p); c.drawLine(12f, 12f, 20.2f, 12f, p); c.drawLine(12f, 16f, 19f, 16f, p)
    }),
    SCOPE({ c, p ->
        c.drawRoundRect(RectF(3.5f, 5f, 20.5f, 19f), 2.5f, 2.5f, p)
        c.drawPath(Path().apply { moveTo(6f, 15.5f); cubicTo(8.5f, 6f, 10.5f, 8f, 12f, 12f); cubicTo(13.5f, 16f, 15.5f, 16f, 18f, 8.5f) }, p)
    }),
    FRAME({ c, p ->
        c.drawRoundRect(RectF(3.5f, 5f, 20.5f, 19f), 2.5f, 2.5f, p); c.drawLine(8.5f, 5f, 8.5f, 19f, p); c.drawLine(15.5f, 5f, 15.5f, 19f, p)
    }),
    TORCH({ c, p ->
        c.drawPath(Path().apply { moveTo(13.5f, 3f); lineTo(6f, 13.5f); lineTo(11.5f, 13.5f); lineTo(10.5f, 21f); lineTo(18f, 10.5f); lineTo(12.5f, 10.5f); close() }, p)
    }),
    LOUPE({ c, p -> c.drawCircle(10.5f, 10.5f, 6f, p); c.drawLine(15f, 15f, 20f, 20f, p); c.drawLine(8f, 10.5f, 13f, 10.5f, p); c.drawLine(10.5f, 8f, 10.5f, 13f, p) }),
    SLIDERS({ c, p ->
        for ((y, x) in listOf(6.5f to 15f, 12f to 8.5f, 17.5f to 13f)) {
            c.drawLine(3.5f, y, x - 2.1f, y, p); c.drawLine(x + 2.1f, y, 20.5f, y, p); c.drawCircle(x, y, 2.1f, p)
        }
    }),
    IDEA({ c, p ->
        c.drawPath(Path().apply { moveTo(9f, 16.5f); cubicTo(9f, 14f, 6f, 13f, 6f, 9.3f); arcTo(RectF(6f, 3.3f, 18f, 15.3f), 180f, 180f); cubicTo(18f, 13f, 15f, 14f, 15f, 16.5f); close() }, p)
        c.drawLine(9.6f, 20f, 14.4f, 20f, p)
    }),
    CLIPS({ c, p -> c.drawRoundRect(RectF(3.5f, 5f, 20.5f, 19f), 2.5f, 2.5f, p); c.drawPath(Path().apply { moveTo(10f, 9f); lineTo(15f, 12f); lineTo(10f, 15f); close() }, p) }),
    CLOSE({ c, p -> c.drawLine(6f, 6f, 18f, 18f, p); c.drawLine(18f, 6f, 6f, 18f, p) }),
}

@SuppressLint("ViewConstructor")
class IconButton(context: Context, private val icon: Icon, name: String, private val shaded: Boolean = true) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.6f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val back = Paint(Paint.ANTI_ALIAS_FLAG)

    var on = false
        set(v) { if (field != v) { field = v; isSelected = v; stateDescription = if (v) "On" else "Off"; invalidate() } }

    init {
        contentDescription = name
        isClickable = true
        isFocusable = true
    }

    override fun performClick(): Boolean {
        performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        return super.performClick()
    }

    override fun drawableStateChanged() { super.drawableStateChanged(); invalidate() }

    override fun onDraw(c: Canvas) {
        val r = minOf(width, height) / 2f - dp(3f)
        if (shaded || on) {
            back.color = if (on) Ink.EMBER else Ink.SHADE
            c.drawCircle(width / 2f, height / 2f, r, back)
        }
        paint.color = if (on) Ink.NIGHT else Ink.TEXT
        paint.alpha = if (isPressed) 150 else 255
        val s = r * 1.12f / 12f
        c.save()
        c.translate(width / 2f - 12f * s, height / 2f - 12f * s)
        c.scale(s, s)
        icon.draw(c, paint)
        c.restore()
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
}
