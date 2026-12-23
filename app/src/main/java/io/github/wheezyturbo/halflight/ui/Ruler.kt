package io.github.wheezyturbo.halflight.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.roundToInt

/** A sliding scale under the thumb. Upright beside the picture, or flat below it. */
class Ruler(context: Context) : View(context) {
    interface Listener {
        fun onPick(index: Int)
        fun onAuto()
    }

    var listener: Listener? = null
    var upright = true
        set(v) { field = v; requestLayout(); invalidate() }

    private var labels: List<String> = emptyList()
    private var title = ""
    private var caption = ""
    private var autoName: String? = null
    private var auto = false
    private var at = 0f
    private var picked = 0
    private var dragging = false
    private var last = 0f
    private var downAt = 0f
    private var moved = false
    private var onAutoButton = false
    private val scroller = OverScroller(context)
    private var tracker: VelocityTracker? = null
    private val step get() = dp(if (upright) 22f else 26f)

    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val small = Type.paint(context.sp(11f), Ink.QUIET)
    private val big = Type.paint(context.sp(17f), Ink.TEXT)
    private val pill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val box = RectF()

    init { isFocusable = true; contentDescription = "Scale" }

    fun show(title: String, labels: List<String>, index: Int, caption: String, autoName: String?, auto: Boolean) {
        val same = this.title == title && this.labels == labels
        this.title = title
        this.labels = labels
        this.caption = caption
        this.autoName = autoName
        this.auto = auto
        contentDescription = "$title, ${labels.getOrNull(index) ?: caption}"
        if (!dragging && scroller.isFinished) {
            picked = index.coerceIn(0, maxOf(labels.lastIndex, 0))
            at = picked.toFloat()
        } else if (!same) {
            dragging = false
            scroller.abortAnimation()
            picked = index
            at = index.toFloat()
        }
        invalidate()
    }

    private fun autoBox(): RectF {
        val w = dp(64f)
        val h = dp(34f)
        if (upright) box.set(width / 2f - w / 2, height - h - dp(8f), width / 2f + w / 2, height - dp(8f))
        else box.set(dp(10f), height / 2f - h / 2, dp(10f) + w, height / 2f + h / 2)
        return box
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val pos = if (upright) e.y else e.x
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                scroller.abortAnimation()
                onAutoButton = autoName != null && autoBox().contains(e.x, e.y)
                last = pos
                downAt = pos
                moved = false
                dragging = !onAutoButton
                tracker = VelocityTracker.obtain().apply { addMovement(e) }
            }
            MotionEvent.ACTION_MOVE -> if (dragging) {
                tracker?.addMovement(e)
                if (!moved && abs(pos - downAt) < dp(4f)) return true
                if (!moved) { moved = true; last = pos }
                // Dragging up raises the value on the upright scale; dragging left does on the flat one.
                roll((last - pos) / step * if (upright) -1 else 1)
                last = pos
            }
            MotionEvent.ACTION_UP -> {
                if (onAutoButton) {
                    if (autoBox().contains(e.x, e.y)) { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); listener?.onAuto() }
                } else if (moved) {
                    tracker?.computeCurrentVelocity(1000)
                    val v = (if (upright) tracker?.yVelocity else tracker?.xVelocity) ?: 0f
                    val signed = if (upright) v else -v
                    if (abs(v) > dp(320f)) {
                        scroller.fling((at * 1000).toInt(), 0, (signed / step * 1000 * 0.6f).toInt(), 0, 0, labels.lastIndex.coerceAtLeast(0) * 1000, 0, 0)
                        postInvalidateOnAnimation()
                    } else settle()
                } else {
                    // A tap beside the middle moves one step that way.
                    val mid = if (upright) height / 2f else width / 2f
                    val d = (pos - mid) / step * if (upright) -1 else 1
                    if (abs(d) > 0.5f) { at = (at + d.roundToInt()).coerceIn(0f, labels.lastIndex.toFloat()); choose() }
                }
                end()
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> { settle(); end() }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    private fun end() { dragging = false; tracker?.recycle(); tracker = null }

    private fun roll(d: Float) {
        if (labels.isEmpty()) return
        at = (at + d).coerceIn(0f, labels.lastIndex.toFloat())
        choose()
        invalidate()
    }

    private fun choose() {
        val n = at.roundToInt()
        if (n != picked && n in labels.indices) {
            picked = n
            performHapticFeedback(if (android.os.Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_FREQUENT_TICK else HapticFeedbackConstants.CLOCK_TICK)
            listener?.onPick(n)
        }
        invalidate()
    }

    private fun settle() { at = picked.toFloat(); invalidate() }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            at = scroller.currX / 1000f
            choose()
            if (scroller.isFinished) settle()
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(c: Canvas) {
        val mid = if (upright) height / 2f else width / 2f
        val span = if (upright) height / 2f else width / 2f
        val from = (at - span / step).toInt().coerceAtLeast(0)
        val to = (at + span / step).toInt().coerceAtMost(labels.lastIndex)
        val every = if (labels.size > 40) 5 else 1
        for (i in from..to) {
            val d = (i - at) * step
            val near = 1f - (abs(d) / span).coerceIn(0f, 1f)
            val p = if (upright) mid - d else mid + d
            val major = i % 5 == 0 || every == 1
            tick.color = if (i == picked) Ink.EMBER else Ink.TEXT
            tick.alpha = (40 + 180 * near).toInt()
            tick.strokeWidth = dp(if (i == picked) 2.5f else 1.4f)
            val len = dp(if (i == picked) 20f else if (major) 13f else 8f)
            if (upright) c.drawLine(width - dp(4f) - len, p, width - dp(4f), p, tick)
            else c.drawLine(p, height - dp(4f) - len, p, height - dp(4f), tick)
            if (i != picked && i % every == 0 && abs(d) > dp(if (upright) 24f else 44f)) {
                small.alpha = (near * 220).toInt()
                small.textAlign = if (upright) Paint.Align.RIGHT else Paint.Align.CENTER
                val show = upright || every > 1 || i % 2 == 0
                if (show) { if (upright) c.drawText(labels[i], width - dp(24f), p + small.textSize * 0.35f, small) else c.drawText(labels[i], p, height - dp(26f), small) }
            }
        }
        // The value itself, always in the same place.
        val value = labels.getOrNull(picked) ?: caption
        big.color = if (auto) Ink.QUIET else Ink.TEXT
        if (upright) {
            big.textAlign = Paint.Align.RIGHT
            c.drawText(value, width - dp(30f), mid + big.textSize * 0.35f, big)
        } else {
            big.textAlign = Paint.Align.CENTER
            c.drawText(value, mid, height - dp(28f), big)
        }
        autoName?.let { n ->
            val b = autoBox()
            pill.color = if (auto) Ink.EMBER else Ink.RAISED
            c.drawRoundRect(b, b.height() / 2, b.height() / 2, pill)
            small.alpha = 255
            small.color = if (auto) Ink.NIGHT else Ink.TEXT
            small.textAlign = Paint.Align.CENTER
            c.drawText(n, b.centerX(), b.centerY() + small.textSize * 0.36f, small)
            small.color = Ink.QUIET
        }
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean {
        val d = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> return super.performAccessibilityAction(action, args)
        }
        at = (picked + d).toFloat().coerceIn(0f, labels.lastIndex.coerceAtLeast(0).toFloat())
        choose()
        return true
    }
}
