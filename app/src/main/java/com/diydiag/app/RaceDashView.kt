package com.diydiag.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen race dash. Readings arrive from the cable thread through update();
 * the view smooths them and redraws every frame.
 */
@SuppressLint("ViewConstructor")
class RaceDashView(ctx: Context, private val onExit: () -> Unit) : View(ctx) {
    // ---- settings for a 2003 316i manual (change for other cars) ----
    private val SHIFT_RPM = 6200.0          // all lights flash from here
    private val LIGHTS_FROM = 3800.0        // first light comes on here
    private val RPM_MAX = 7000.0
    private val GEARS = doubleArrayOf(4.23, 2.52, 1.66, 1.22, 1.00) // gearbox ratios
    private val FINAL_DRIVE = 3.38
    private val TYRE_CIRC_M = 1.99          // factory tyre size the car calculates speed from

    // ---- live state (written from the cable thread) ----
    private val values = ConcurrentHashMap<Int, Double>()
    @Volatile private var pids: List<Pid> = emptyList()
    @Volatile var message: String? = null
        set(v) { field = v; postInvalidate() }

    private var shownRpm = 0.0
    private var shownSpeed = 0.0
    private var peakRpm = 0.0
    private var topSpeed = 0.0
    private var timerStart = 0L
    private var timerRunning = false
    private var best060: Double? = null
    private var last060: Double? = null
    private var updates = 0
    private var rate = 0
    private var rateTime = System.currentTimeMillis()

    private val YELLOW = Color.parseColor("#FFD400")
    private val RED = Color.parseColor("#FF3B30")
    private val GREEN = Color.parseColor("#33D17A")
    private val BLUE = Color.parseColor("#3AA7FF")
    private val INK = Color.parseColor("#EEF2F5")
    private val DIM = Color.parseColor("#8A96A3")
    private val PANEL = Color.parseColor("#14181D")
    private val OFF = Color.parseColor("#1D232A")

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val r = RectF()
    private val exitRect = RectF()
    private val statsRect = RectF()

    fun setPids(list: List<Pid>) { pids = list; postInvalidate() }

    // ---- gear / shift tracking ----
    @Volatile var shifting = false; private set   // clutch in, revs don't match a gear
    @Volatile private var shownGear = "N"
    @Volatile private var holding = false
    private var lastGear = -1
    private var shiftSince = 0L
    private var shiftFrom = -1
    private var shiftPeak = 0.0
    @Volatile private var badge: String? = null
    @Volatile private var badgeColor = 0
    @Volatile private var badgeUntil = 0L

    fun update(p: Pid, v: Double) {
        values[p.code] = v
        if (p.code == Pids.RPM.code) { updates++; trackGear(v, values[Pids.SPEED.code] ?: 0.0) }
        postInvalidate()
    }

    private fun mphPer1000(g: Int) = 1000 / (GEARS[g] * FINAL_DRIVE) * TYRE_CIRC_M * 60 / 1000 * 0.621371

    /** -2 stopped, -1 revs don't match any gear (clutch in), else gear index. */
    private fun gearIndex(rpm: Double, mph: Double): Int {
        if (mph < 2) return -2
        if (rpm < 600) return -1
        val actual = mph / rpm * 1000
        var best = -1; var err = 1.0
        for (i in GEARS.indices) { val e = abs(actual - mphPer1000(i)) / mphPer1000(i); if (e < err) { err = e; best = i } }
        return if (err < 0.08) best else -1
    }

    /** Holds the gear through a shift and judges the blip on downshifts. */
    private fun trackGear(rpm: Double, mph: Double) {
        val now = System.currentTimeMillis()
        when (val g = gearIndex(rpm, mph)) {
            -2 -> { shownGear = "N"; holding = false; shiftSince = 0; lastGear = -1 }
            -1 -> {
                if (shiftSince == 0L) { shiftSince = now; shiftFrom = lastGear; shiftPeak = rpm } else shiftPeak = max(shiftPeak, rpm)
                holding = true
                shownGear = if (lastGear >= 0 && now - shiftSince < 2500) (lastGear + 1).toString() else "-"
            }
            else -> {
                if (shiftSince != 0L && shiftFrom >= 0 && g < shiftFrom) {
                    // Downshift finished: compare the blip with the revs the lower gear needed
                    val target = mph / mphPer1000(g) * 1000
                    val diff = shiftPeak - target
                    when {
                        abs(diff) <= 200 -> { badge = "MATCHED"; badgeColor = GREEN }
                        diff < 0 -> { badge = "LOW %d".format(diff.toInt()); badgeColor = YELLOW }
                        else -> { badge = "HIGH +%d".format(diff.toInt()); badgeColor = RED }
                    }
                    badgeUntil = now + 2500
                }
                shiftSince = 0; holding = false; lastGear = g; shownGear = (g + 1).toString()
            }
        }
        shifting = shiftSince != 0L && now - shiftSince < 1500
    }

    private fun flashOn() = (System.currentTimeMillis() / 90) % 2 == 0L

    private fun trackStats(mph: Double, rpm: Double) {
        peakRpm = max(peakRpm, rpm); topSpeed = max(topSpeed, mph)
        val now = System.currentTimeMillis()
        if (mph < 1) { timerRunning = false; timerStart = 0 }
        else if (!timerRunning && timerStart == 0L) { timerRunning = true; timerStart = now }
        if (timerRunning && mph >= 60) {
            timerRunning = false
            val t = (now - timerStart) / 1000.0
            last060 = t; best060 = min(best060 ?: t, t)
        }
        if (now - rateTime >= 1000) { rate = updates; updates = 0; rateTime = now }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP) {
            if (exitRect.contains(e.x, e.y)) onExit()
            else if (statsRect.contains(e.x, e.y)) { peakRpm = 0.0; topSpeed = 0.0; best060 = null; last060 = null }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawColor(Color.parseColor("#0B0D10"))
        val rpm = values[Pids.RPM.code] ?: 0.0
        val mph = values[Pids.SPEED.code] ?: 0.0
        shownRpm += (rpm - shownRpm) * 0.25
        shownSpeed += (mph - shownSpeed) * 0.25
        trackStats(mph, rpm)
        val pad = w * 0.012f

        // Shift lights
        val n = 20; val lw = (w - pad * 2) / n
        val lit = ((shownRpm - LIGHTS_FROM) / (SHIFT_RPM - LIGHTS_FROM) * n).toInt().coerceIn(0, n)
        val shift = rpm >= SHIFT_RPM
        for (i in 0 until n) {
            val col = when { i < 8 -> GREEN; i < 15 -> YELLOW; else -> RED }
            val on = if (shift) flashOn() else i < lit
            fill.color = if (on) (if (shift) BLUE else col) else OFF
            r.set(pad + i * lw + lw * 0.12f, h * 0.025f, pad + (i + 1) * lw - lw * 0.12f, h * 0.075f)
            c.drawRoundRect(r, 6f, 6f, fill)
        }

        // RPM bar
        val barL = pad; val barR = w * 0.93f; val barT = h * 0.10f; val barB = h * 0.19f
        fill.color = PANEL; r.set(barL, barT, barR, barB); c.drawRoundRect(r, 10f, 10f, fill)
        val fr = (shownRpm / RPM_MAX).coerceIn(0.0, 1.0).toFloat()
        fill.shader = LinearGradient(barL, 0f, barR, 0f, intArrayOf(BLUE, BLUE, YELLOW, RED), floatArrayOf(0f, 0.6f, 0.8f, 0.92f), Shader.TileMode.CLAMP)
        r.set(barL, barT, barL + (barR - barL) * fr, barB); c.drawRoundRect(r, 10f, 10f, fill)
        fill.shader = null
        txt.textSize = h * 0.035f; txt.color = Color.argb(170, 255, 255, 255)
        for (k in 0..7) {
            val x = barL + (barR - barL) * (k * 1000 / RPM_MAX).toFloat()
            txt.textAlign = if (k == 0) Paint.Align.LEFT else if (k == 7) Paint.Align.RIGHT else Paint.Align.CENTER
            c.drawText(k.toString(), x + if (k == 0) 8f else if (k == 7) -8f else 0f, barB - h * 0.015f, txt)
        }
        // Exit button
        exitRect.set(w * 0.94f, barT, w - pad, barB)
        fill.color = PANEL; c.drawRoundRect(exitRect, 10f, 10f, fill)
        txt.color = INK; txt.textSize = h * 0.05f; txt.textAlign = Paint.Align.CENTER
        c.drawText("✕", exitRect.centerX(), exitRect.centerY() + h * 0.018f, txt)

        // Middle: tiles either side of the gear
        val list = pids
        val midT = h * 0.22f; val midB = h * 0.70f
        val colW = w * 0.27f
        val left = list.take(4); val right = list.drop(4).take(4)
        tileColumn(c, left, pad, midT, pad + colW, midB)
        tileColumn(c, right, w - pad - colW, midT, w - pad, midB)

        // Gear, speed, rpm
        val cx = w / 2
        num.textAlign = Paint.Align.CENTER
        num.color = if (shift && flashOn()) RED else if (holding) Color.argb(140, 255, 212, 0) else YELLOW
        num.textSize = h * 0.36f
        c.drawText(shownGear, cx, midT + (midB - midT) * 0.62f, num)
        // Rev-match result after a downshift
        val b = badge
        if (b != null && System.currentTimeMillis() < badgeUntil) {
            txt.textSize = h * 0.045f; txt.textAlign = Paint.Align.CENTER
            val bw = txt.measureText(b) / 2 + h * 0.03f
            fill.color = badgeColor; r.set(cx - bw, midT + (midB - midT) * 0.66f, cx + bw, midT + (midB - midT) * 0.78f)
            c.drawRoundRect(r, 10f, 10f, fill)
            txt.color = Color.BLACK; c.drawText(b, cx, r.bottom - (r.height() - h * 0.033f) / 2, txt)
        }
        num.color = INK; num.textSize = h * 0.10f
        c.drawText("%d".format(shownSpeed.toInt()), cx - w * 0.06f, midB, num)
        txt.textSize = h * 0.035f; txt.color = DIM; txt.textAlign = Paint.Align.LEFT
        c.drawText("MPH", cx - w * 0.06f + num.measureText("000") / 2 + 6, midB, txt)
        num.textSize = h * 0.06f; num.textAlign = Paint.Align.CENTER; num.color = INK
        c.drawText("%d".format((shownRpm / 10).toInt() * 10), cx + w * 0.09f, midB, num)
        txt.textAlign = Paint.Align.LEFT
        c.drawText("RPM", cx + w * 0.09f + num.measureText("0000") / 2 + 6, midB, txt)

        // Bottom: race stats then any remaining readings
        val botT = h * 0.74f; val botB = h - pad
        val stats = listOf(
            Triple("0-60", last060?.let { "%.1f".format(it) } ?: if (timerRunning) "%.1f".format((System.currentTimeMillis() - timerStart) / 1000.0) else "--", "s"),
            Triple("Best 0-60", best060?.let { "%.1f".format(it) } ?: "--", "s"),
            Triple("Top speed", "%d".format(topSpeed.toInt()), "mph"),
            Triple("Peak RPM", "%d".format(peakRpm.toInt()), ""),
            Triple("Data rate", "$rate", "/s")
        )
        val extra = list.drop(8)
        val cells = stats.size + extra.size
        val rows = if (cells > 8) 2 else 1
        val cols = ceil(cells / rows.toDouble()).toInt()
        val cw = (w - pad * 2) / cols; val ch = (botB - botT) / rows
        var idx = 0
        for (s in stats) {
            val cxx = pad + (idx % cols) * cw; val cyy = botT + (idx / cols) * ch
            tile(c, cxx + 4, cyy + 4, cxx + cw - 4, cyy + ch - 4, s.first, s.second, s.third, null, false); idx++
        }
        statsRect.set(pad, botT, pad + cw * min(stats.size, cols), botT + ch)
        for (p in extra) {
            val cxx = pad + (idx % cols) * cw; val cyy = botT + (idx / cols) * ch
            pidTile(c, p, cxx + 4, cyy + 4, cxx + cw - 4, cyy + ch - 4); idx++
        }

        // Warnings
        val warn = when {
            (values[0x05] ?: 0.0) >= 110 -> "ENGINE HOT"
            values[0x42]?.let { it < 11.8 } == true -> "LOW VOLTAGE"
            values[0x5C]?.let { it >= 130 } == true -> "OIL HOT"
            else -> null
        }
        if (warn != null && flashOn()) {
            fill.color = RED; r.set(w * 0.3f, h * 0.22f, w * 0.7f, h * 0.32f); c.drawRoundRect(r, 12f, 12f, fill)
            txt.color = Color.WHITE; txt.textSize = h * 0.06f; txt.textAlign = Paint.Align.CENTER
            c.drawText(warn, w / 2, h * 0.295f, txt)
        }

        message?.let {
            fill.color = Color.argb(225, 11, 13, 16); c.drawRect(0f, 0f, w, h, fill)
            txt.color = INK; txt.textSize = h * 0.05f; txt.textAlign = Paint.Align.CENTER
            c.drawText(it, w / 2, h / 2, txt)
            txt.color = DIM; txt.textSize = h * 0.035f
            c.drawText("Tap ✕ to go back", w / 2, h / 2 + h * 0.08f, txt)
            fill.color = PANEL; c.drawRoundRect(exitRect, 10f, 10f, fill)
            txt.color = INK; txt.textSize = h * 0.05f
            c.drawText("✕", exitRect.centerX(), exitRect.centerY() + h * 0.018f, txt)
        }
        postInvalidateOnAnimation()
    }

    private fun tileColumn(c: Canvas, list: List<Pid>, l: Float, t: Float, rr: Float, b: Float) {
        if (list.isEmpty()) return
        val th = (b - t) / 4
        list.forEachIndexed { i, p -> pidTile(c, p, l, t + i * th + 4, rr, t + (i + 1) * th - 4) }
    }

    private fun pidTile(c: Canvas, p: Pid, l: Float, t: Float, rr: Float, b: Float) {
        val v = values[p.code]
        val bad = v != null && ((p.hi != null && v >= p.hi) || (p.lo != null && v <= p.lo))
        val frac = v?.let { ((it - p.min) / (p.max - p.min)).coerceIn(0.0, 1.0).toFloat() }
        val shown = v?.let { if (p.code == 0x1F) "%d:%02d".format(it.toInt() / 60, it.toInt() % 60) else "%.${p.dec}f".format(it) } ?: "--"
        tile(c, l, t, rr, b, p.label, shown, if (p.code == 0x1F) "" else p.unit, frac, bad)
    }

    private fun tile(c: Canvas, l: Float, t: Float, rr: Float, b: Float, label: String, value: String, unit: String, frac: Float?, bad: Boolean) {
        val th = b - t
        fill.color = PANEL; r.set(l, t, rr, b); c.drawRoundRect(r, 12f, 12f, fill)
        if (bad) { stroke.color = RED; stroke.strokeWidth = 4f; c.drawRoundRect(r, 12f, 12f, stroke) }
        txt.textAlign = Paint.Align.LEFT; txt.color = DIM; txt.textSize = th * 0.2f
        c.drawText(label, l + th * 0.18f, t + th * 0.3f, txt)
        txt.textAlign = Paint.Align.RIGHT
        c.drawText(unit, rr - th * 0.18f, t + th * 0.3f, txt)
        num.textAlign = Paint.Align.LEFT; num.color = if (bad && flashOn()) RED else INK
        num.textSize = th * 0.48f
        c.drawText(value, l + th * 0.18f, t + th * 0.78f, num)
        if (frac != null) {
            fill.color = OFF; r.set(l + th * 0.18f, b - th * 0.12f, rr - th * 0.18f, b - th * 0.07f); c.drawRect(r, fill)
            fill.color = if (bad) RED else BLUE
            r.right = r.left + (r.right - r.left) * frac; c.drawRect(r, fill)
        }
    }
}
