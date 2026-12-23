package io.github.wheezyturbo.halflight.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import io.github.wheezyturbo.halflight.Guide
import io.github.wheezyturbo.halflight.Scope
import io.github.wheezyturbo.halflight.gl.Meter
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt

/** Everything drawn over the picture that isn't a button. */
@SuppressLint("ViewConstructor")
class Overlay(context: Context) : View(context) {
    var guide = Guide.OFF
    var thirds = true
    var levelOn = true
    var scope = Scope.OFF
    var falseColor = false
    var timecode = "00:00:00:00"
    var format = ""
    var status = ""
    var warning = ""
    var recording = false
    var focus: Pair<Float, Float>? = null
    var focusState = 0
    var loupe = false
    var micOn = false
    /** Space at the top and bottom that the picture shares with buttons. */
    var topPad = 0f
    var bottomPad = 0f
    var leftPad = 0f

    private var roll = 0f
    private var meter: Meter? = null
    private var left = -100f
    private var right = -100f
    private var peakL = -100f
    private var peakR = -100f
    private var clipAt = 0L
    private var wave: Bitmap? = null
    private val pixels = IntArray(Meter.COLS * Meter.LEVELS)

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shade = Paint().apply { color = Ink.SHADE }
    private val clock = Type.paint(context.sp(20f)).apply { textAlign = Paint.Align.CENTER; setShadowLayer(dp(3f), 0f, 0f, 0xAA000000.toInt()) }
    private val small = Type.paint(context.sp(11.5f)).apply { setShadowLayer(dp(3f), 0f, 0f, 0xCC000000.toInt()) }
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val path = Path()

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    fun roll(degrees: Float) { if (degrees.isNaN() != roll.isNaN() || abs(degrees - roll) > 0.15f) { roll = degrees; if (levelOn) invalidate() } }

    fun meter(m: Meter) { meter = m; if (scope != Scope.OFF) { if (scope != Scope.HISTOGRAM) paintWave(m); invalidate() } }

    fun levels(l: Float, r: Float, clipping: Boolean) {
        left = maxOf(l, left - 2.5f); right = maxOf(r, right - 2.5f)
        peakL = maxOf(l, peakL - 0.4f); peakR = maxOf(r, peakR - 0.4f)
        if (clipping) clipAt = SystemClock.uptimeMillis()
        if (micOn) invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        guides(c, w, h)
        if (levelOn) level(c, w, h)
        focus?.let { reticle(c, it.first * w, it.second * h) }
        if (recording) {
            line.color = Ink.REC
            line.strokeWidth = dp(3f)
            c.drawRect(dp(1.5f), dp(1.5f), w - dp(1.5f), h - dp(1.5f), line)
        }
        top(c, w)
        if (scope != Scope.OFF) meter?.let { scopes(c, w, it) }
        if (falseColor) legend(c, w, h)
        if (micOn) sound(c, w, h)
        if (loupe) { small.textAlign = Paint.Align.CENTER; small.color = Ink.EMBER; c.drawText("Zoomed in to check focus. The clip isn't.", w / 2, topPad + dp(62f), small); small.color = Ink.TEXT }
    }

    private fun guides(c: Canvas, w: Float, h: Float) {
        if (guide != Guide.OFF) {
            val a = guide.ratio
            // Upright, the wide shapes and the tall shapes both keep their own meaning.
            val gw = if (w / h > a) h * a else w
            val gh = if (w / h > a) h else w / a
            val l = (w - gw) / 2
            val t = (h - gh) / 2
            if (l > 0.5f) { c.drawRect(0f, 0f, l, h, shade); c.drawRect(w - l, 0f, w, h, shade) }
            if (t > 0.5f) { c.drawRect(0f, 0f, w, t, shade); c.drawRect(0f, h - t, w, h, shade) }
            line.color = 0x99F4EFE6.toInt()
            line.strokeWidth = dp(1f)
            c.drawRect(l, t, w - l, h - t, line)
        }
        if (thirds) {
            line.color = 0x3DF4EFE6
            line.strokeWidth = dp(1f)
            for (i in 1..2) { c.drawLine(w * i / 3, 0f, w * i / 3, h, line); c.drawLine(0f, h * i / 3, w, h * i / 3, line) }
        }
    }

    private fun level(c: Canvas, w: Float, h: Float) {
        // Nothing to show when the phone points at the sky or the floor.
        if (roll.isNaN() || abs(roll) > 20f) return
        val flat = abs(roll) < 0.6f
        line.color = if (flat) Ink.EMBER else 0xCCF4EFE6.toInt()
        line.strokeWidth = dp(1.6f)
        val a = dp(26f)
        val b = dp(70f)
        c.drawLine(w / 2 - b - dp(14f), h / 2, w / 2 - b, h / 2, line)
        c.drawLine(w / 2 + b, h / 2, w / 2 + b + dp(14f), h / 2, line)
        c.save()
        c.rotate(-roll, w / 2, h / 2)
        c.drawLine(w / 2 - b, h / 2, w / 2 - a, h / 2, line)
        c.drawLine(w / 2 + a, h / 2, w / 2 + b, h / 2, line)
        c.restore()
    }

    private fun reticle(c: Canvas, x: Float, y: Float) {
        line.color = when (focusState) { 2 -> Ink.EMBER; else -> Ink.TEXT }
        line.strokeWidth = dp(2f)
        val r = dp(28f)
        val k = dp(11f)
        path.reset()
        for ((sx, sy) in listOf(-1f to -1f, 1f to -1f, 1f to 1f, -1f to 1f)) {
            path.moveTo(x + sx * r, y + sy * (r - k)); path.lineTo(x + sx * r, y + sy * r); path.lineTo(x + sx * (r - k), y + sy * r)
        }
        c.drawPath(path, line)
    }

    private fun top(c: Canvas, w: Float) {
        val y = topPad + dp(26f)
        val narrow = w < dp(560f)
        clock.color = if (recording) Ink.REC else Ink.TEXT
        if (recording) {
            val tw = clock.measureText(timecode)
            fill.color = Ink.REC
            c.drawCircle(w / 2 - tw / 2 - dp(12f), y - dp(7f), dp(4f), fill)
        }
        c.drawText(timecode, w / 2, y, clock)
        small.color = Ink.TEXT
        val line2 = if (narrow) y + dp(20f) else y - dp(3f)
        small.textAlign = Paint.Align.LEFT
        c.drawText(format, leftPad + dp(12f), line2, small)
        small.textAlign = Paint.Align.RIGHT
        c.drawText(status, w - dp(12f), line2, small)
        if (warning.isNotEmpty() && !loupe) {
            small.textAlign = Paint.Align.CENTER
            small.color = Ink.EMBER
            c.drawText(warning, w / 2, if (narrow && (scope != Scope.OFF || falseColor)) topPad + dp(if (falseColor) 200f else 152f) else y + dp(if (narrow) 42f else 20f), small)
            small.color = Ink.TEXT
        }
    }

    private fun scopeBox(w: Float): RectF {
        val bw = dp(148f)
        val bh = dp(74f)
        val t = topPad + dp(if (w < dp(560f)) 56f else 36f)
        return RectF(w - bw - dp(10f), t, w - dp(10f), t + bh)
    }

    private fun scopes(c: Canvas, w: Float, m: Meter) {
        val b = scopeBox(w)
        fill.color = 0xA60C0D12.toInt()
        c.drawRoundRect(b, dp(8f), dp(8f), fill)
        b.inset(dp(5f), dp(5f))
        if (scope == Scope.HISTOGRAM) {
            val top = ln(1.0 + (m.histogram.maxOrNull() ?: 1))
            fill.color = 0xD9F4EFE6.toInt()
            path.reset()
            path.moveTo(b.left, b.bottom)
            for (i in m.histogram.indices) {
                val x = b.left + b.width() * i / (m.histogram.size - 1)
                path.lineTo(x, b.bottom - (b.height() * ln(1.0 + m.histogram[i]) / top).toFloat())
            }
            path.lineTo(b.right, b.bottom)
            path.close()
            c.drawPath(path, fill)
        } else wave?.let { c.drawBitmap(it, null, b, smooth) }
        line.strokeWidth = dp(1f)
        // Where black, middle grey and full sit on the log scale.
        for ((v, col) in listOf(0.0925f to 0x66F4EFE6, 0.4025f to 0x8C4DBD6B.toInt(), 0.935f to 0x99F0483E.toInt())) {
            line.color = col
            if (scope == Scope.HISTOGRAM) c.drawLine(b.left + b.width() * v, b.top, b.left + b.width() * v, b.bottom, line)
            else c.drawLine(b.left, b.bottom - b.height() * v, b.right, b.bottom - b.height() * v, line)
        }
        if (m.clipped > 0.005) {
            fill.color = Ink.REC
            c.drawCircle(b.right - dp(3f), b.top + dp(3f), dp(3f), fill)
        }
    }

    private fun paintWave(m: Meter) {
        val bmp = wave ?: Bitmap.createBitmap(Meter.COLS, Meter.LEVELS, Bitmap.Config.ARGB_8888).also { wave = it }
        fun strength(n: Int) = if (n == 0) 0 else (70 + n * 26).coerceAtMost(255)
        for (x in 0 until Meter.COLS) for (y in 0 until Meter.LEVELS) {
            val at = (Meter.LEVELS - 1 - y) * Meter.COLS + x
            pixels[at] = if (scope == Scope.WAVE) {
                val v = strength(m.wave[x * Meter.LEVELS + y])
                (v shl 24) or 0xF4EFE6
            } else {
                val third = Meter.COLS / 3
                val src = (x % third) * 3
                val which = (x / third).coerceAtMost(2)
                val a = when (which) { 0 -> m.waveR; 1 -> m.waveG; else -> m.waveB }
                var n = 0
                for (k in 0..2) if (src + k < Meter.COLS) n += a[(src + k) * Meter.LEVELS + y]
                (strength(n / 2 + if (n > 0) 1 else 0).let { if (n == 0) 0 else it } shl 24) or when (which) { 0 -> 0xFF6A5E; 1 -> 0x6FD98A; else -> 0x7F92FF }
            }
        }
        bmp.setPixels(pixels, 0, Meter.COLS, 0, 0, Meter.COLS, Meter.LEVELS)
    }

    private fun legend(c: Canvas, w: Float, h: Float) {
        val items = listOf(0xFF6B339E.toInt() to "No detail", 0xFF335CCC.toInt() to "Dark", 0xFF4DBD6B.toInt() to "Middle grey",
            0xFFF299AD.toInt() to "Light skin", 0xFFF5C738.toInt() to "Nearly full", 0xFFED292E.toInt() to "Blown out")
        small.textAlign = Paint.Align.LEFT
        var y = topPad + dp(if (w < dp(560f)) 78f else 54f)
        fill.color = 0xB30C0D12.toInt()
        c.drawRoundRect(leftPad + dp(56f), y - dp(17f), leftPad + dp(162f), y + dp(17f) * (items.size - 1) + dp(10f), dp(8f), dp(8f), fill)
        for ((col, name) in items) {
            fill.color = col
            c.drawRoundRect(leftPad + dp(64f), y - dp(9f), leftPad + dp(76f), y + dp(2f), dp(3f), dp(3f), fill)
            c.drawText(name, leftPad + dp(82f), y, small)
            y += dp(17f)
        }
    }

    private fun sound(c: Canvas, w: Float, h: Float) {
        val x0 = leftPad + dp(64f)
        val len = minOf(dp(150f), w * 0.3f)
        val y = h - bottomPad - dp(18f)
        fun bar(v: Float, peak: Float, yy: Float) {
            fun at(db: Float) = x0 + len * ((db + 54f) / 54f).coerceIn(0f, 1f)
            fill.color = 0x730C0D12
            c.drawRoundRect(x0, yy, x0 + len, yy + dp(4f), dp(2f), dp(2f), fill)
            fill.color = if (v > -3f) Ink.REC else if (v > -10f) Ink.EMBER else 0xFF6FD98A.toInt()
            c.drawRoundRect(x0, yy, at(v), yy + dp(4f), dp(2f), dp(2f), fill)
            fill.color = Ink.TEXT
            c.drawRect(at(peak), yy, at(peak) + dp(1.5f), yy + dp(4f), fill)
        }
        bar(left, peakL, y)
        bar(right, peakR, y + dp(7f))
        if (SystemClock.uptimeMillis() - clipAt < 1200) {
            small.textAlign = Paint.Align.LEFT
            small.color = Ink.REC
            c.drawText("Too loud", x0 + len + dp(8f), y + dp(9f), small)
            small.color = Ink.TEXT
        }
    }
}
