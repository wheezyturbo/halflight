package io.github.wheezyturbo.halflight.ui

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** A panel that slides over part of the screen. The picture stays visible beside or above it. */
@SuppressLint("ViewConstructor")
class Sheet(context: Context, private val onClosed: () -> Unit) : FrameLayout(context) {
    private val panel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val title = context.label("", 19f, Ink.TEXT, medium = true)
    private val scroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false; clipToPadding = false }
    val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var wide = true
    private var key = ""
    val isOpen: Boolean get() = visibility == VISIBLE
    val current: String get() = if (isOpen) key else ""

    init {
        visibility = GONE
        val head = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(8), dp(8), dp(4))
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(IconButton(context, Icon.CLOSE, "Close", shaded = false).apply { setOnClickListener { close() } }, LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        title.isAccessibilityHeading = true
        body.setPadding(dp(20), dp(4), dp(20), dp(28))
        scroll.addView(body)
        panel.addView(head)
        panel.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        panel.isClickable = true
        addView(panel)
        setOnClickListener { close() }
    }

    private var shaped = ""

    fun shape(wide: Boolean, inset: Int) {
        // Runs inside layout, so it must not ask for another layout when nothing changed.
        val now = "$wide $inset ${resources.displayMetrics.widthPixels} ${resources.displayMetrics.heightPixels}"
        if (now == shaped) return
        shaped = now
        this.wide = wide
        val r = dp(22f)
        panel.background = rounded(Ink.PANEL, r).apply {
            cornerRadii = if (wide) floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r) else floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        panel.setPadding(0, dp(4), if (wide) inset else 0, if (wide) 0 else inset)
        panel.layoutParams = if (wide) LayoutParams(minOf(dp(420) + inset, resources.displayMetrics.widthPixels * 6 / 10), LayoutParams.MATCH_PARENT, Gravity.END)
        else LayoutParams(LayoutParams.MATCH_PARENT, resources.displayMetrics.heightPixels * 62 / 100, Gravity.BOTTOM)
    }

    fun open(key: String, name: String, fill: LinearLayout.() -> Unit) {
        val refresh = isOpen && this.key == key
        val y = scroll.scrollY
        this.key = key
        title.text = name
        body.removeAllViews()
        body.fill()
        if (refresh) { scroll.post { scroll.scrollTo(0, y) }; return }
        scroll.scrollTo(0, 0)
        visibility = VISIBLE
        val d = if (wide) panel.width.coerceAtLeast(dp(300)).toFloat() else panel.height.coerceAtLeast(dp(300)).toFloat()
        if (wide) panel.translationX = d else panel.translationY = d
        panel.animate().translationX(0f).translationY(0f).setDuration(200).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        title.requestFocus()
    }

    fun close() {
        if (!isOpen) return
        visibility = GONE
        body.removeAllViews()
        key = ""
        onClosed()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent?) = false
}

// Pieces the sheets are built from

fun LinearLayout.heading(text: String) {
    addView(context.label(text, 13f, Ink.EMBER, medium = true).apply { setPadding(0, dp(22), 0, dp(2)); isAccessibilityHeading = true })
}

fun LinearLayout.note(text: String, color: Int = Ink.QUIET, size: Float = 13.5f): TextView =
    context.label(text, size, color).also { it.setPadding(0, dp(4), 0, dp(6)); addView(it) }

class Choice(val label: String, val selected: Boolean, val enabled: Boolean = true, val pick: () -> Unit)

fun LinearLayout.choices(name: String, help: String?, options: List<Choice>) {
    addView(context.label(name, 15.5f, Ink.TEXT, medium = true).apply { setPadding(0, dp(12), 0, 0) })
    if (help != null) note(help)
    addView(
        Flow(context, dp(8)).apply {
            setPadding(0, dp(4), 0, dp(4))
            for (o in options) addView(pill(o.label, o.selected, o.enabled, o.pick))
        },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) },
    )
}

private fun View.pill(text: String, on: Boolean, enabled: Boolean, click: () -> Unit) = context.label(text, 14.5f, if (on) Ink.NIGHT else Ink.TEXT, medium = true).apply {
    background = tappable(rounded(if (on) Ink.EMBER else Ink.RAISED, dp(20f)))
    setPadding(dp(15), dp(10), dp(15), dp(10))
    minHeight = dp(42)
    gravity = Gravity.CENTER
    isSelected = on
    isEnabled = enabled
    alpha = if (enabled) 1f else 0.4f
    setOnClickListener { click() }
}

fun LinearLayout.onOff(name: String, help: String?, on: Boolean, enabled: Boolean = true, set: (Boolean) -> Unit) =
    choices(name, help, listOf(Choice("On", on, enabled) { set(true) }, Choice("Off", !on, enabled) { set(false) }))

fun LinearLayout.action(text: String, primary: Boolean = false, click: () -> Unit): TextView {
    val v = context.label(text, 15.5f, if (primary) Ink.NIGHT else Ink.TEXT, medium = true).apply {
        background = tappable(rounded(if (primary) Ink.EMBER else Ink.RAISED, dp(14f)))
        setPadding(dp(18), dp(14), dp(18), dp(14))
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        setOnClickListener { click() }
    }
    addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
    return v
}

/** A tall button with a title and a line under it. */
fun LinearLayout.card(name: String, text: String, selected: Boolean = false, before: View? = null, click: () -> Unit) {
    val col = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(context.label(name, 16f, Ink.TEXT, medium = true))
        addView(context.label(text, 13.5f, Ink.QUIET).apply { setPadding(0, dp(3), 0, 0) })
    }
    addView(
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = tappable(rounded(Ink.RAISED, dp(16f), if (selected) dp(2) else 0, Ink.EMBER))
            setPadding(dp(14), dp(13), dp(16), dp(13))
            before?.let { addView(it, LinearLayout.LayoutParams(dp(74), dp(50)).apply { marginEnd = dp(14) }) }
            addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            isSelected = selected
            isClickable = true
            isFocusable = true
            setOnClickListener { click() }
        },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) },
    )
}
