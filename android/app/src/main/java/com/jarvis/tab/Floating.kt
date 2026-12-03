package com.jarvis.tab

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot

/**
 * Sofia floating over other apps while she works or talks behind them: her face in a ring that pulses while she is busy,
 * and a line saying what she is doing ("Opening WhatsApp…", "Typing your message…", "Say yes to send it"). Tap it to go
 * back to her; drag it out of the way. Needs "Display over other apps". Main thread only.
 */
class Floating(private val context: Context, private val onTap: () -> Unit) {

    /** working: doing a step; speaking; listening; waiting: for the owner's yes; done. */
    enum class State(val label: String, val colour: Int, val pulses: Boolean) {
        WORKING("SOFIA · WORKING", 0xFF00D8FF.toInt(), true),
        THINKING("SOFIA · THINKING", 0xFF00D8FF.toInt(), true),
        SPEAKING("SOFIA · SPEAKING", 0xFF3DFFB8.toInt(), true),
        LISTENING("SOFIA · LISTENING", 0xFF3DFFB8.toInt(), false),
        WAITING("SOFIA · NEEDS YOUR YES", 0xFFFFC454.toInt(), false),
        DONE("SOFIA", 0xFF3DFFB8.toInt(), false),
    }

    private val wm = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val dp = context.resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    private var root: LinearLayout? = null
    private lateinit var label: TextView
    private lateinit var line: TextView
    private lateinit var ring: View
    private var pulse: ObjectAnimator? = null
    private var state: State? = null
    private val hideNow = Runnable { hide() }

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.END; x = px(24); y = px(88) }

    val shown get() = root != null

    /** Shows [text] in [s]; after [forMs] (0 = until told otherwise) it goes by itself. */
    fun show(text: String, s: State, forMs: Long = 0) {
        if (!android.provider.Settings.canDrawOverlays(context)) return
        val v = root ?: build().also { v ->
            if (runCatching { wm.addView(v, params) }.isFailure) return
            root = v
        }
        line.text = text
        if (s != state) {
            state = s
            label.text = s.label; label.setTextColor(s.colour)
            (ring.background as GradientDrawable).setStroke(px(3), s.colour)
            pulse?.cancel(); ring.scaleX = 1f; ring.scaleY = 1f; ring.alpha = 1f
            pulse = if (s.pulses) ObjectAnimator.ofPropertyValuesHolder(ring,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.14f), PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.14f),
                PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.35f)).apply {
                duration = if (s == State.SPEAKING) 420 else 700
                repeatCount = ValueAnimator.INFINITE; repeatMode = ValueAnimator.REVERSE; start()
            } else null
        }
        v.visibility = View.VISIBLE
        main.removeCallbacks(hideNow)
        if (forMs > 0) main.postDelayed(hideNow, forMs)
    }

    /** Goes after [ms] unless shown again meanwhile. */
    fun hideSoon(ms: Long) { if (root != null) { main.removeCallbacks(hideNow); main.postDelayed(hideNow, ms) } }

    fun hide() {
        main.removeCallbacks(hideNow)
        pulse?.cancel(); pulse = null; state = null
        root?.let { runCatching { wm.removeView(it) } }
        root = null
    }

    /** Out of the way for a moment (a touch she makes on the screen, a screenshot): not drawn, not touchable. */
    fun stepAside(aside: Boolean) {
        val v = root ?: return
        v.visibility = if (aside) View.INVISIBLE else View.VISIBLE
        params.flags = if (aside) params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            else params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        runCatching { wm.updateViewLayout(v, params) }
    }

    private fun build(): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(px(6), px(6), px(18), px(6))
            background = GradientDrawable().apply { cornerRadius = px(40).toFloat(); setColor(0xE6081622.toInt()); setStroke(px(1), 0x8000D8FF.toInt()) }
            elevation = px(10).toFloat()
        }
        // her face (the app's icon) in a ring
        val face = FrameLayout(context)
        ring = View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(px(3), 0xFF00D8FF.toInt()) } }
        face.addView(ring, FrameLayout.LayoutParams(px(54), px(54), Gravity.CENTER))
        val icon = ImageView(context).apply { setImageDrawable(context.packageManager.getApplicationIcon(context.packageName)) }
        face.addView(icon, FrameLayout.LayoutParams(px(44), px(44), Gravity.CENTER))
        box.addView(face, LinearLayout.LayoutParams(px(60), px(60)))
        val words = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(px(10), 0, 0, 0) }
        label = TextView(context).apply { textSize = 11f; letterSpacing = 0.18f; typeface = Typeface.DEFAULT_BOLD }
        line = TextView(context).apply {
            setTextColor(Color.WHITE); textSize = 15f; maxLines = 3; ellipsize = TextUtils.TruncateAt.END; maxWidth = px(400)
        }
        words.addView(label); words.addView(line)
        box.addView(words)
        box.setOnTouchListener(DragOrTap())
        return box
    }

    /** A tap goes back to Sofia; a drag moves the bubble. */
    private inner class DragOrTap : View.OnTouchListener {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f; private var downY = 0f; private var startX = 0; private var startY = 0; private var moved = false
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && hypot(dx, dy) > slop) moved = true
                    if (moved) {
                        params.x = (startX - dx).toInt().coerceAtLeast(0)          // (measured from the right edge)
                        params.y = (startY + dy).toInt().coerceAtLeast(0)
                        root?.let { runCatching { wm.updateViewLayout(it, params) } }
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) { v.performClick(); onTap() }
            }
            return true
        }
    }
}
