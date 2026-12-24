package com.diydiag.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.cos
import kotlin.math.sin

/** Colours used across the app. */
object Pal {
    val BG = Color.parseColor("#07090C")
    val PANEL = Color.parseColor("#11151A")
    val PANEL2 = Color.parseColor("#181D24")
    val LINE = Color.parseColor("#232A33")
    val INK = Color.parseColor("#EEF2F5")
    val DIM = Color.parseColor("#8A96A3")
    val YELLOW = Color.parseColor("#FFD400")
    val CYAN = Color.parseColor("#3AD0FF")
    val RED = Color.parseColor("#FF3B30")
    val GREEN = Color.parseColor("#33D17A")
    val AMBER = Color.parseColor("#FFA31A")
}

fun Context.dp(v: Number) = (v.toFloat() * resources.displayMetrics.density)

fun rounded(ctx: Context, fill: Int, stroke: Int = 0, radius: Float = 16f) = GradientDrawable().apply {
    setColor(fill); cornerRadius = ctx.dp(radius)
    if (stroke != 0) setStroke(ctx.dp(1).toInt(), stroke)
}

/** Fade and slide a view in, optionally after a delay. */
fun View.popIn(delay: Long = 0) {
    alpha = 0f; translationY = context.dp(18)
    animate().alpha(1f).translationY(0f).setStartDelay(delay).setDuration(340).setInterpolator(DecelerateInterpolator(1.6f)).start()
}

/** Shrinks slightly while pressed, like a physical button. */
@SuppressLint("ClickableViewAccessibility")
fun View.pressable() {
    setOnTouchListener { v, e ->
        when (e.action) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        }
        false
    }
}

/** Animated header: a little tach that revs, and the name with a light sweeping across it. */
class HeaderView(ctx: Context) : View(ctx) {
    var paused = false
        set(v) { field = v; if (!v) invalidate() }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val needle = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Pal.RED; strokeCap = Paint.Cap.ROUND }
    private val title = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC) }
    private val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Pal.DIM }
    private val r = RectF()
    private val start = System.currentTimeMillis()

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), context.dp(104).toInt())

    override fun onDraw(c: Canvas) {
        val t = (System.currentTimeMillis() - start) / 1000.0
        val h = height.toFloat(); val s = h * 0.78f; val cx = s / 2 + context.dp(4); val cy = h / 2
        // tach: idles, then a rev every 6 seconds
        val cyc = t % 6.0
        val rev = if (cyc < 1.2) sin(cyc / 1.2 * Math.PI) else 0.0
        val frac = 0.12 + 0.04 * sin(t * 9) * 0.3 + rev * 0.8
        r.set(cx - s / 2, cy - s / 2, cx + s / 2, cy + s / 2)
        arc.strokeWidth = s * 0.08f
        arc.shader = null; arc.color = Pal.LINE; c.drawArc(r, 135f, 270f, false, arc)
        arc.shader = SweepGradient(cx, cy, intArrayOf(Pal.CYAN, Pal.YELLOW, Pal.RED, Pal.CYAN), floatArrayOf(0f, 0.55f, 0.75f, 1f)).also {
            val m = Matrix(); m.setRotate(135f, cx, cy); it.setLocalMatrix(m)
        }
        c.drawArc(r, 135f, (270 * frac).toFloat(), false, arc)
        val a = Math.toRadians(135 + 270 * frac)
        needle.strokeWidth = s * 0.05f
        c.drawLine(cx, cy, (cx + cos(a) * s * 0.36).toFloat(), (cy + sin(a) * s * 0.36).toFloat(), needle)
        needle.style = Paint.Style.FILL; c.drawCircle(cx, cy, s * 0.06f, needle)
        // name with a light sweep
        val tx = s + context.dp(18)
        title.textSize = h * 0.42f
        val tw = title.measureText("DIYDIAG")
        val sweep = ((t % 3.0) / 3.0 * (tw * 3) - tw).toFloat()
        title.shader = LinearGradient(tx + sweep, 0f, tx + sweep + tw * 0.5f, 0f,
            intArrayOf(Pal.YELLOW, Color.WHITE, Pal.YELLOW), floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
        c.drawText("DIYDIAG", tx, cy + h * 0.08f, title)
        sub.textSize = h * 0.15f
        c.drawText("DIY diagnostics · K+DCAN", tx + context.dp(2), cy + h * 0.3f, sub)
        if (!paused) postInvalidateOnAnimation()
    }
}

/** Status dot that pulses when the cable is connected. */
class PulseDot(ctx: Context) : View(ctx) {
    var on = false
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onMeasure(w: Int, h: Int) { val s = context.dp(22).toInt(); setMeasuredDimension(s, s) }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = width * 0.2f
        if (on) {
            val k = ((System.currentTimeMillis() % 1400) / 1400f)
            p.color = Pal.GREEN; p.alpha = ((1 - k) * 120).toInt()
            c.drawCircle(cx, cy, r + k * width * 0.3f, p)
            postInvalidateOnAnimation()
        }
        p.alpha = 255; p.color = if (on) Pal.GREEN else Pal.DIM
        c.drawCircle(cx, cy, r, p)
    }
}

/** Radar sweep shown while the app is talking to the car. */
class RadarView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Pal.LINE }
    private val m = Matrix()
    override fun onMeasure(w: Int, h: Int) { val s = context.dp(44).toInt(); setMeasuredDimension(s, s) }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = width / 2f - 2
        ring.strokeWidth = context.dp(1.5f)
        c.drawCircle(cx, cy, r, ring); c.drawCircle(cx, cy, r * 0.55f, ring)
        val g = SweepGradient(cx, cy, intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Pal.YELLOW), floatArrayOf(0f, 0.7f, 1f))
        m.setRotate((System.currentTimeMillis() % 1200) / 1200f * 360f, cx, cy); g.setLocalMatrix(m)
        p.shader = g; c.drawCircle(cx, cy, r, p); p.shader = null
        p.color = Pal.YELLOW; c.drawCircle(cx, cy, context.dp(2.5f), p)
        if (visibility == VISIBLE) postInvalidateOnAnimation()
    }
}

/** Simple line icons for the home tiles. */
class IconView(ctx: Context, private val kind: String, private val color: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val path = Path()
    private val r = RectF()
    override fun onMeasure(w: Int, h: Int) { val s = context.dp(40).toInt(); setMeasuredDimension(s, s) }
    override fun onDraw(c: Canvas) {
        val s = width.toFloat(); p.color = color; p.strokeWidth = s * 0.08f
        val m = s * 0.14f
        when (kind) {
            "gauge" -> { r.set(m, m, s - m, s - m); c.drawArc(r, 150f, 240f, false, p); c.drawLine(s / 2, s / 2, s * 0.72f, s * 0.32f, p) }
            "codes" -> { path.reset(); path.moveTo(s / 2, m); path.lineTo(s - m, s - m); path.lineTo(m, s - m); path.close(); c.drawPath(path, p); c.drawLine(s / 2, s * 0.42f, s / 2, s * 0.62f, p); c.drawPoint(s / 2, s * 0.74f, p) }
            "chip" -> { r.set(s * 0.26f, s * 0.26f, s * 0.74f, s * 0.74f); c.drawRect(r, p); for (k in 0..2) { val o = s * (0.36f + k * 0.14f); c.drawLine(o, m, o, s * 0.26f, p); c.drawLine(o, s * 0.74f, o, s - m, p); c.drawLine(m, o, s * 0.26f, o, p); c.drawLine(s * 0.74f, o, s - m, o, p) } }
            "flag" -> { c.drawLine(m, m, m, s - m, p); val q = (s - 2 * m) / 4; for (i in 0..3) for (j in 0..1) if ((i + j) % 2 == 0) { r.set(m + i * q, m + j * q, m + (i + 1) * q, m + (j + 1) * q); c.drawRect(r, p) } }
            "pulse" -> { path.reset(); path.moveTo(m, s / 2); path.lineTo(s * 0.35f, s / 2); path.lineTo(s * 0.45f, m); path.lineTo(s * 0.58f, s - m); path.lineTo(s * 0.68f, s / 2); path.lineTo(s - m, s / 2); c.drawPath(path, p) }
            "engine" -> { r.set(s * 0.2f, s * 0.3f, s * 0.8f, s * 0.78f); c.drawRect(r, p); c.drawLine(s * 0.35f, s * 0.3f, s * 0.35f, s * 0.18f, p); c.drawLine(s * 0.65f, s * 0.3f, s * 0.65f, s * 0.18f, p); c.drawLine(m, s * 0.54f, s * 0.2f, s * 0.54f, p); c.drawLine(s * 0.8f, s * 0.54f, s - m, s * 0.54f, p) }
            "log" -> { r.set(s * 0.22f, m, s * 0.78f, s - m); c.drawRect(r, p); for (k in 1..3) c.drawLine(s * 0.32f, m + k * s * 0.18f, s * 0.68f, m + k * s * 0.18f, p) }
            else -> { c.drawCircle(s / 2, s / 2, s * 0.18f, p); for (k in 0 until 8) { val a = k * Math.PI / 4; c.drawLine((s / 2 + cos(a) * s * 0.26).toFloat(), (s / 2 + sin(a) * s * 0.26).toFloat(), (s / 2 + cos(a) * s * 0.36).toFloat(), (s / 2 + sin(a) * s * 0.36).toFloat(), p) } }
        }
    }
}

/** Drag-strip start lights: three ambers then green. */
class TreeLights(ctx: Context) : View(ctx) {
    var stage = 0 // 0 off, 1-3 ambers, 4 green
        set(v) { field = v; invalidate() }
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(MeasureSpec.getSize(w), context.dp(70).toInt())
    override fun onDraw(c: Canvas) {
        val n = 4; val r = height * 0.32f; val gap = (width - n * 2 * r) / (n + 1)
        for (i in 0 until n) {
            val cx = gap + r + i * (2 * r + gap); val cy = height / 2f
            val on = if (i < 3) stage > i && stage < 4 || stage == 4 && false else stage == 4
            val col = if (i < 3) Pal.AMBER else Pal.GREEN
            p.color = if (on) col else Pal.PANEL2
            if (on) { p.alpha = 70; c.drawCircle(cx, cy, r * 1.35f, p); p.alpha = 255 }
            c.drawCircle(cx, cy, r, p)
        }
    }
}
