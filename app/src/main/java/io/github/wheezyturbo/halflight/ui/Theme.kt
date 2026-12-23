package io.github.wheezyturbo.halflight.ui

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/** Halflight's colours: the warm and the blue side of the sky just after sunset. */
object Ink {
    const val NIGHT = 0xFF0C0D12.toInt()
    const val PANEL = 0xFD14161D.toInt()
    const val RAISED = 0xFF20232D.toInt()
    const val LINE = 0xFF343846.toInt()
    const val TEXT = 0xFFF4EFE6.toInt()
    const val QUIET = 0xFFA9ABB8.toInt()
    const val EMBER = 0xFFFFB067.toInt()
    const val EMBER_DIM = 0x33FFB067
    const val DUSK = 0xFF8F9DF2.toInt()
    const val REC = 0xFFF0483E.toInt()
    const val SHADE = 0x8C0C0D12.toInt()
}

object Type {
    val regular: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val medium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun paint(size: Float, color: Int = Ink.TEXT, face: Typeface = medium) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size
        this.color = color
        typeface = face
        // Digits of equal width, so changing numbers don't jitter.
        fontFeatureSettings = "tnum"
    }
}

fun Context.dp(v: Float): Float = v * resources.displayMetrics.density
fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
fun Context.sp(v: Float): Float = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
fun View.dp(v: Float): Float = context.dp(v)
fun View.dp(v: Int): Int = context.dp(v)

fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
    setColor(color)
    cornerRadius = radius
    if (stroke > 0) setStroke(stroke, strokeColor)
}

fun tappable(base: GradientDrawable) = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), base, null)

fun Context.label(text: CharSequence, size: Float, color: Int = Ink.TEXT, medium: Boolean = false) = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(color)
    typeface = if (medium) Type.medium else Type.regular
    setLineSpacing(0f, 1.12f)
}

/** Lays its children out left to right and wraps to a new line when it runs out of room. */
class Flow(context: Context, private val gap: Int) : ViewGroup(context) {
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec)
        var x = 0
        var y = 0
        var row = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            c.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            if (x > 0 && x + c.measuredWidth > w) { x = 0; y += row + gap; row = 0 }
            x += c.measuredWidth + gap
            row = maxOf(row, c.measuredHeight)
        }
        setMeasuredDimension(w, y + row)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        var x = 0
        var y = 0
        var row = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (x > 0 && x + c.measuredWidth > w) { x = 0; y += row + gap; row = 0 }
            c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight)
            x += c.measuredWidth + gap
            row = maxOf(row, c.measuredHeight)
        }
    }
}
