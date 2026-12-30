package com.diydiag.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.view.MotionEvent
import android.view.View
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen race dash with three screens (MODE button) and a Sport mode (SPORT button).
 * Readings arrive from the cable thread through update(); the tablet's own motion sensor
 * drives the G-meter. Everything is smoothed and redrawn every frame.
 */
@SuppressLint("ViewConstructor")
class RaceDashView(ctx: Context, private val profile: CarProfile, private val speak: (String) -> Unit, private val onExit: () -> Unit) : View(ctx), SensorEventListener {
    // ---- settings for a 2003 316i manual (change for other cars) ----
    private val SHIFT_POINTS = intArrayOf(profile.shiftRpm - 400, profile.shiftRpm - 200, profile.shiftRpm, profile.shiftRpm + 200, profile.redline)
    private var shiftIdx = 2
    private val shiftRpm get() = SHIFT_POINTS[shiftIdx].toDouble()
    private val RPM_MAX = (Math.ceil((profile.redline + 500) / 1000.0) * 1000)
    private val GEARS = profile.gears
    private val FINAL_DRIVE = profile.finalDrive
    private val TYRE_CIRC_M = profile.tyreCirc
    private val LAUNCH_LO = 2800.0; private val LAUNCH_HI = 3500.0

    // ---- live state (written from the cable thread) ----
    private val values = ConcurrentHashMap<Int, Double>()
    @Volatile private var pids: List<Pid> = emptyList()
    @Volatile var message: String? = null
        set(v) { field = v; postInvalidate() }

    private var mode = 0           // 0 main, 1 G-force, 2 big, 3 lap, 4 drift, 5 HUD
    private val MODES = listOf("MAIN", "GAUGES", "G-FORCE", "BIG", "LAP", "DRIFT", "HUD")
    private val sessionStart = System.currentTimeMillis()
    val lap = LapTimer()
    @Volatile private var gpsMph = 0.0
    private val lineRect = RectF()
    private var hudVertical = true   // flip top-to-bottom (tablet top edge towards the windscreen)
    private var saidWarm = false; private var saidHot = false
    private var sport = false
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

    // fuel + power
    private var fuelUsedL = 0.0
    private var distMi = 0.0
    private var lastEcoT = 0L
    private var peakHp = 0.0

    // traces (sampled 10 times a second, last 30 s)
    private val N_TRACE = 300
    private val trRpm = DoubleArray(N_TRACE); private val trThr = DoubleArray(N_TRACE); private val trSpd = DoubleArray(N_TRACE)
    private var trHead = 0; private var trCount = 0; private var lastTrace = 0L

    // G-meter (tablet motion sensor)
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    @Volatile private var gx = 0.0; @Volatile private var gy = 0.0
    private var zeroX = 0.0; private var zeroY = 0.0
    private var peakLat = 0.0; private var peakAcc = 0.0; private var peakBrake = 0.0
    private val gTrail = ArrayDeque<Pair<Float, Float>>()
    private var hasSensor = false
    private val grav = doubleArrayOf(0.0, 0.0, 9.81)
    @Volatile private var yaw = 0.0          // rad/s around the vertical axis
    private var sliding = false; private var slideT = 0.0; private var slideScore = 0.0; private var notSlidingFor = 0.0
    private var bestSlide = 0.0; private var totalScore = 0.0; private var slides = 0; private var lastDriftT = 0L

    // shift beep
    private var tone: ToneGenerator? = null
    private var beeped = false

    private val YELLOW = Color.parseColor("#FFD400")
    private val RED = Color.parseColor("#FF3B30")
    private val GREEN = Color.parseColor("#33D17A")
    private val BLUE = Color.parseColor("#3AA7FF")
    private val AMBER = Color.parseColor("#FFA31A")
    private val INK = Color.parseColor("#EEF2F5")
    private val DIM = Color.parseColor("#8A96A3")
    private val PANEL = Color.parseColor("#14181D")
    private val OFF = Color.parseColor("#1D232A")
    private val ACC get() = if (sport) RED else YELLOW

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD }
    private val r = RectF()
    private val path = Path()
    private val exitRect = RectF(); private val modeRect = RectF(); private val sportRect = RectF()
    private val barRect = RectF(); private val statsRect = RectF(); private val gRect = RectF()

    fun setPids(list: List<Pid>) { pids = list; postInvalidate() }

    // ---- gear / shift tracking ----
    @Volatile var shifting = false; private set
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val s = sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (s != null) { hasSensor = sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        sm.getDefaultSensor(Sensor.TYPE_GRAVITY)?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_NORMAL) }
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, 90) } catch (e: Exception) { null }
    }

    override fun onDetachedFromWindow() {
        setMaxBrightness(false)
        sm.unregisterListener(this)
        tone?.release(); tone = null
        super.onDetachedFromWindow()
    }

    // Tablet mounted upright in landscape facing the driver: x = sideways, z = forward/back.
    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GRAVITY) { for (i in 0..2) grav[i] = e.values[i].toDouble(); return }
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val gn = Math.sqrt(grav[0] * grav[0] + grav[1] * grav[1] + grav[2] * grav[2]).coerceAtLeast(0.1)
            val y = (e.values[0] * grav[0] + e.values[1] * grav[1] + e.values[2] * grav[2]) / gn
            yaw += (y - yaw) * 0.3
            return
        }
        val linear = e.sensor.type == Sensor.TYPE_LINEAR_ACCELERATION
        val ax = e.values[0] / 9.81; val az = e.values[2] / 9.81
        val lat = if (linear) ax else ax          // plain accelerometer still includes gravity; zeroing removes it
        val lon = if (linear) -az else -az
        gx += (lat - zeroX - gx) * 0.15
        gy += (lon - zeroY - gy) * 0.15
    }
    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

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
            val newBest = best060 == null || t < best060!!
            last060 = t; best060 = min(best060 ?: t, t)
            speak(if (newBest) "New best. Zero to sixty, %.1f seconds".format(t) else "Zero to sixty, %.1f seconds".format(t))
        }
        if (now - rateTime >= 1000) { rate = updates; updates = 0; rateTime = now }
        // fuel: petrol burns 1 g of fuel per 14.7 g of air; 737 g per litre
        val maf = values[0x10]
        if (lastEcoT != 0L) {
            val dt = (now - lastEcoT) / 1000.0
            if (maf != null) fuelUsedL += maf / 14.7 / 737.0 * dt
            distMi += mph * dt / 3600
            trackDrift(mph, dt)
        }
        values[0x05]?.let { cool ->
            if (!saidWarm && cool >= 80) { saidWarm = true; speak("Engine warm") }
            if (cool >= 110 && !saidHot) { saidHot = true; speak("Warning. Engine hot") }
            if (cool < 105) saidHot = false
        }
        lastEcoT = now
        maf?.let { peakHp = max(peakHp, it * 1.32) }
        boostPsi()?.let { peakBoost = max(peakBoost, it) }
        // shift beep in Sport mode
        if (sport && rpm >= shiftRpm && !beeped) { beeped = true; try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP2, 120) } catch (_: Exception) { }; speak("Shift") }
        if (rpm < shiftRpm - 800) beeped = false
        // traces
        if (now - lastTrace >= 100) {
            lastTrace = now
            trRpm[trHead] = rpm; trThr[trHead] = values[0x11] ?: 0.0; trSpd[trHead] = mph
            trHead = (trHead + 1) % N_TRACE; trCount = min(trCount + 1, N_TRACE)
        }
        // G peaks
        peakLat = max(peakLat, abs(gx)); if (gy > 0) peakAcc = max(peakAcc, gy) else peakBrake = max(peakBrake, -gy)
    }

    /**
     * Slide detection from the tablet gyro: in a normal corner the car turns at about
     * sideways-G divided by speed. Turning much faster than that means the rear is sliding.
     */
    private fun trackDrift(mph: Double, dt: Double) {
        val v = mph * 0.44704
        val expected = if (v > 3) abs(gx * 9.81) / v else 0.0
        val excess = abs(yaw) - expected
        val isSlide = mph > 10 && abs(yaw) > 0.3 && excess > 0.2
        if (isSlide) {
            if (!sliding) { sliding = true; slideT = 0.0; slideScore = 0.0 }
            notSlidingFor = 0.0; slideT += dt; slideScore += Math.toDegrees(excess) * dt * (mph / 30.0)
        } else if (sliding) {
            notSlidingFor += dt
            if (notSlidingFor > 0.4) {
                sliding = false
                if (slideT > 0.5) {
                    slides++; totalScore += slideScore
                    if (slideScore > bestSlide) { bestSlide = slideScore; if (mode == 5) speak("Best slide") }
                }
            }
        }
    }

    /** GPS fix from the activity: drives the lap timer. */
    fun onLocation(lat: Double, lon: Double, acc: Float, speedMps: Float, t: Long) {
        gpsMph = speedMps * 2.23694
        when (lap.update(lat, lon, acc, t)) {
            "start" -> speak("Lap started")
            "best" -> speak("Best lap. " + fmtLapSpoken(lap.best))
            "lap" -> speak("Lap. " + fmtLapSpoken(lap.laps.lastOrNull()))
        }
    }
    private fun fmtLapSpoken(ms: Long?) = ms?.let { "%d minutes %.1f seconds".format(it / 60000, (it % 60000) / 1000.0) } ?: ""

    /** Summary of this session for the trip log. */
    fun trip(): org.json.JSONObject = org.json.JSONObject()
        .put("start", sessionStart).put("mins", (System.currentTimeMillis() - sessionStart) / 60000.0)
        .put("miles", distMi).put("fuelL", fuelUsedL).put("top", topSpeed).put("peakRpm", peakRpm)
        .put("best060", best060 ?: -1.0).put("peakG", maxOf(peakLat, peakAcc, peakBrake))
        .put("bestLap", lap.best ?: -1L).put("laps", lap.laps.size).put("drift", totalScore)
        .put("car", profile.name)

    /** Boost (+) or vacuum (-) in psi: manifold pressure minus outside air pressure. Null if the car doesn't report it. */
    private fun boostPsi(): Double? = values[0x0B]?.let { (it - (values[0x33] ?: 101.3)) * 0.145038 }
    private var peakBoost = 0.0

    private fun mpgText(mph: Double): Pair<String, String> {
        val maf = values[0x10] ?: return "--" to "mpg"
        val lph = maf / 14.7 / 737.0 * 3600
        return if (mph < 3) "%.1f".format(lph) to "L/h" else "%.0f".format(min(99.0, mph / (lph / 4.546))) to "mpg"
    }

    private fun avgMpg(): String = if (fuelUsedL > 0.01 && distMi > 0.1) "%.1f".format(distMi / (fuelUsedL / 4.546)) else "--"

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action != MotionEvent.ACTION_UP) return true
        when {
            exitRect.contains(e.x, e.y) -> onExit()
            modeRect.contains(e.x, e.y) -> mode = (mode + 1) % MODES.size
            mode == 4 && lineRect.contains(e.x, e.y) -> { if (lap.hasFix) { lap.setLine(); speak("Start line set") } else speak("No GPS yet") }
            mode == 5 && statsRect.contains(e.x, e.y) -> { bestSlide = 0.0; totalScore = 0.0; slides = 0 }
            mode == 6 && e.y > height * 0.2f -> hudVertical = !hudVertical
            mode == 1 && gRect.contains(e.x, e.y) -> peakBoost = 0.0
            sportRect.contains(e.x, e.y) -> { sport = !sport; beeped = false }
            sport && barRect.contains(e.x, e.y) -> shiftIdx = (shiftIdx + 1) % SHIFT_POINTS.size
            mode == 2 && gRect.contains(e.x, e.y) -> { zeroX += gx; zeroY += gy; gx = 0.0; gy = 0.0; peakLat = 0.0; peakAcc = 0.0; peakBrake = 0.0; gTrail.clear() }
            statsRect.contains(e.x, e.y) -> { peakRpm = 0.0; topSpeed = 0.0; best060 = null; last060 = null; peakHp = 0.0; peakBoost = 0.0; fuelUsedL = 0.0; distMi = 0.0 }
        }
        invalidate()
        return true
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        c.drawColor(if (sport) Color.parseColor("#0E0708") else Color.parseColor("#0B0D10"))
        val rpm = values[Pids.RPM.code] ?: 0.0
        val mph = values[Pids.SPEED.code] ?: 0.0
        shownRpm += (rpm - shownRpm) * 0.25
        shownSpeed += (mph - shownSpeed) * 0.25
        trackStats(mph, rpm)
        val pad = w * 0.012f
        drawShiftLights(c, w, h, pad, rpm)
        drawTopRow(c, w, h, pad, mph)
        when (mode) {
            0 -> drawMain(c, w, h, pad, rpm, mph)
            1 -> drawGauges(c, w, h, pad, rpm)
            2 -> drawG(c, w, h, pad, mph)
            3 -> drawBig(c, w, h, pad, rpm)
            4 -> drawLap(c, w, h, pad)
            5 -> drawDrift(c, w, h, pad, mph)
            else -> drawHud(c, w, h, rpm)
        }
        if ((mode == 6) != hudBright) { hudBright = mode == 6; setMaxBrightness(hudBright) }
        drawWarnings(c, w, h)
        message?.let {
            fill.color = Color.argb(225, 11, 13, 16); c.drawRect(0f, 0f, w, h, fill)
            txt.color = INK; txt.textSize = h * 0.05f; txt.textAlign = Paint.Align.CENTER
            c.drawText(it, w / 2, h / 2, txt)
            txt.color = DIM; txt.textSize = h * 0.035f
            c.drawText("Tap ✕ to go back", w / 2, h / 2 + h * 0.08f, txt)
            button(c, exitRect, "✕", false, h)
        }
        postInvalidateOnAnimation()
    }

    private fun drawShiftLights(c: Canvas, w: Float, h: Float, pad: Float, rpm: Double) {
        val n = 20; val lw = (w - pad * 2) / n
        val from = shiftRpm - 2400
        val lit = ((shownRpm - from) / (shiftRpm - from) * n).toInt().coerceIn(0, n)
        val shift = rpm >= shiftRpm
        for (i in 0 until n) {
            val col = when { i < 8 -> GREEN; i < 15 -> YELLOW; else -> RED }
            val on = if (shift) flashOn() else i < lit
            fill.color = if (on) (if (shift) BLUE else col) else OFF
            r.set(pad + i * lw + lw * 0.12f, h * 0.025f, pad + (i + 1) * lw - lw * 0.12f, h * 0.075f)
            c.drawRoundRect(r, 6f, 6f, fill)
        }
    }

    private fun button(c: Canvas, rr: RectF, label: String, on: Boolean, h: Float) {
        fill.color = if (on) ACC else PANEL; c.drawRoundRect(rr, 10f, 10f, fill)
        txt.color = if (on) Color.BLACK else INK; txt.textSize = h * 0.035f; txt.textAlign = Paint.Align.CENTER
        c.drawText(label, rr.centerX(), rr.centerY() + h * 0.013f, txt)
    }

    private fun drawTopRow(c: Canvas, w: Float, h: Float, pad: Float, mph: Double) {
        val barL = pad; val barR = w * 0.69f; val barT = h * 0.10f; val barB = h * 0.19f
        barRect.set(barL, barT, barR, barB)
        fill.color = PANEL; c.drawRoundRect(barRect, 10f, 10f, fill)
        val fr = (shownRpm / RPM_MAX).coerceIn(0.0, 1.0).toFloat()
        fill.shader = LinearGradient(barL, 0f, barR, 0f, intArrayOf(BLUE, BLUE, YELLOW, RED), floatArrayOf(0f, 0.6f, 0.8f, 0.92f), Shader.TileMode.CLAMP)
        r.set(barL, barT, barL + (barR - barL) * fr, barB); c.drawRoundRect(r, 10f, 10f, fill)
        fill.shader = null
        // launch band when stopped in Sport mode
        if (sport && mph < 1) {
            fill.color = Color.argb(90, 51, 209, 122)
            r.set(barL + (barR - barL) * (LAUNCH_LO / RPM_MAX).toFloat(), barT, barL + (barR - barL) * (LAUNCH_HI / RPM_MAX).toFloat(), barB)
            c.drawRect(r, fill)
        }
        // shift point marker
        val sx = barL + (barR - barL) * (shiftRpm / RPM_MAX).toFloat()
        stroke.color = Color.WHITE; stroke.strokeWidth = 4f; c.drawLine(sx, barT, sx, barB, stroke)
        txt.textSize = h * 0.032f; txt.color = Color.argb(170, 255, 255, 255)
        val kMax = (RPM_MAX / 1000).toInt()
        for (k in 0..kMax) {
            val x = barL + (barR - barL) * (k * 1000 / RPM_MAX).toFloat()
            txt.textAlign = if (k == 0) Paint.Align.LEFT else if (k == kMax) Paint.Align.RIGHT else Paint.Align.CENTER
            c.drawText(k.toString(), x + if (k == 0) 8f else if (k == kMax) -8f else 0f, barB - h * 0.015f, txt)
        }
        modeRect.set(w * 0.70f, barT, w * 0.79f, barB)
        sportRect.set(w * 0.80f, barT, w * 0.92f, barB)
        exitRect.set(w * 0.93f, barT, w - pad, barB)
        button(c, modeRect, MODES[mode], false, h)
        button(c, sportRect, "SPORT", sport, h)
        button(c, exitRect, "✕", false, h)
    }

    // ---------------- screen 0: main ----------------
    private fun drawMain(c: Canvas, w: Float, h: Float, pad: Float, rpm: Double, mph: Double) {
        val list = pids
        val midT = h * 0.22f; val midB = h * 0.70f
        val colW = w * 0.27f
        tileColumn(c, list.take(4), pad, midT, pad + colW, midB)
        tileColumn(c, list.drop(4).take(4), w - pad - colW, midT, w - pad, midB)
        drawGearBlock(c, w / 2, midT, midB, w, h, rpm)

        val botT = h * 0.74f; val botB = h - pad
        val (mpgV, mpgU) = mpgText(mph)
        val stats = listOf(
            Triple("0-60", last060?.let { "%.1f".format(it) } ?: if (timerRunning) "%.1f".format((System.currentTimeMillis() - timerStart) / 1000.0) else "--", "s"),
            Triple("Best 0-60", best060?.let { "%.1f".format(it) } ?: "--", "s"),
            Triple("Top speed", "%d".format(topSpeed.toInt()), "mph"),
            Triple("Peak RPM", "%d".format(peakRpm.toInt()), ""),
            Triple("Economy", mpgV, mpgU),
            Triple("Avg mpg", avgMpg(), ""),
            Triple("Est. power", values[0x10]?.let { "%.0f".format(it * 1.32) } ?: "--", "hp"),
            Triple(if ((boostPsi() ?: 0.0) >= 0) "Boost" else "Vacuum", boostPsi()?.let { "%+.1f".format(it) } ?: "--", "psi"),
            Triple("Data rate", "$rate", "/s")
        )
        val extra = list.drop(8)
        val cells = stats.size + extra.size
        val rows = if (cells > 8) 2 else 1
        val cols = ceil(cells / rows.toDouble()).toInt()
        val cw = (w - pad * 2) / cols; val ch = (botB - botT) / rows
        var idx = 0
        for (s in stats) {
            val cx = pad + (idx % cols) * cw; val cy = botT + (idx / cols) * ch
            tile(c, cx + 4, cy + 4, cx + cw - 4, cy + ch - 4, s.first, s.second, s.third, null, false); idx++
        }
        statsRect.set(pad, botT, pad + cw * min(4, cols), botT + ch)
        for (p in extra) {
            val cx = pad + (idx % cols) * cw; val cy = botT + (idx / cols) * ch
            pidTile(c, p, cx + 4, cy + 4, cx + cw - 4, cy + ch - 4); idx++
        }
    }

    private fun drawGearBlock(c: Canvas, cx: Float, midT: Float, midB: Float, w: Float, h: Float, rpm: Double) {
        val shift = rpm >= shiftRpm
        num.textAlign = Paint.Align.CENTER
        num.color = if (shift && flashOn()) RED else if (holding) Color.argb(140, Color.red(ACC), Color.green(ACC), Color.blue(ACC)) else ACC
        num.textSize = h * 0.36f
        c.drawText(shownGear, cx, midT + (midB - midT) * 0.62f, num)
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
    }

    // ---------------- screen 1: gauges (boost dial, temps, oil pressure, gear, speed, rpm) ----------------
    private var shownBoost = 0.0
    private val BOOST_MIN = -15.0; private val BOOST_MAX = 25.0

    private fun drawGauges(c: Canvas, w: Float, h: Float, pad: Float, rpm: Double) {
        val top = h * 0.22f; val bot = h - pad
        // boost dial
        val size = min(w * 0.4f, bot - top)
        val cx = pad + size / 2; val cy = top + size / 2 + h * 0.02f; val rad = size / 2 - 10
        gRect.set(cx - rad, cy - rad, cx + rad, cy + rad)
        val b = boostPsi()
        shownBoost += ((b ?: 0.0) - shownBoost) * 0.2
        fill.color = PANEL; c.drawCircle(cx, cy, rad, fill)
        val start = 135f; val sweep = 270f
        fun ang(v: Double) = start + sweep * ((v - BOOST_MIN) / (BOOST_MAX - BOOST_MIN)).toFloat().coerceIn(0f, 1f)
        r.set(cx - rad * 0.86f, cy - rad * 0.86f, cx + rad * 0.86f, cy + rad * 0.86f)
        stroke.strokeWidth = rad * 0.07f; stroke.strokeCap = Paint.Cap.BUTT
        stroke.color = BLUE; c.drawArc(r, ang(BOOST_MIN), ang(0.0) - ang(BOOST_MIN), false, stroke)
        stroke.color = AMBER; c.drawArc(r, ang(0.0), ang(18.0) - ang(0.0), false, stroke)
        stroke.color = RED; c.drawArc(r, ang(18.0), ang(BOOST_MAX) - ang(18.0), false, stroke)
        stroke.strokeCap = Paint.Cap.ROUND
        // ticks and numbers every 5 psi
        txt.textAlign = Paint.Align.CENTER; txt.color = INK; txt.textSize = rad * 0.1f
        stroke.color = INK
        var v = BOOST_MIN
        while (v <= BOOST_MAX) {
            val a = Math.toRadians(ang(v).toDouble())
            val x1 = cx + Math.cos(a) * rad * 0.74; val y1 = cy + Math.sin(a) * rad * 0.74
            val x2 = cx + Math.cos(a) * rad * 0.8; val y2 = cy + Math.sin(a) * rad * 0.8
            stroke.strokeWidth = 4f; c.drawLine(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), stroke)
            c.drawText("%.0f".format(v), (cx + Math.cos(a) * rad * 0.6).toFloat(), (cy + Math.sin(a) * rad * 0.6 + rad * 0.035).toFloat(), txt)
            v += 5.0
        }
        // peak marker
        if (peakBoost > 0) {
            val a = Math.toRadians(ang(peakBoost).toDouble())
            fill.color = RED
            c.drawCircle((cx + Math.cos(a) * rad * 0.93).toFloat(), (cy + Math.sin(a) * rad * 0.93).toFloat(), rad * 0.035f, fill)
        }
        // needle
        val na = Math.toRadians(ang(shownBoost).toDouble())
        stroke.color = if (shownBoost > 18) RED else ACC; stroke.strokeWidth = rad * 0.035f
        c.drawLine(cx, cy, (cx + Math.cos(na) * rad * 0.82).toFloat(), (cy + Math.sin(na) * rad * 0.82).toFloat(), stroke)
        fill.color = OFF; c.drawCircle(cx, cy, rad * 0.09f, fill)
        num.textAlign = Paint.Align.CENTER; num.color = INK; num.textSize = rad * 0.2f
        c.drawText(b?.let { "%+.1f".format(shownBoost) } ?: "--", cx, cy + rad * 0.42f, num)
        txt.color = DIM; txt.textSize = rad * 0.08f
        c.drawText(if (b == null) "manifold pressure not reported" else if (shownBoost >= 0) "BOOST psi · peak %.1f".format(peakBoost) else "VACUUM psi", cx, cy + rad * 0.58f, txt)

        // middle: gear, speed, rpm
        val mx = pad + size + (w * 0.66f - pad - size) / 2
        val shift = rpm >= shiftRpm
        num.color = if (shift && flashOn()) RED else ACC; num.textSize = h * 0.3f
        c.drawText(shownGear, mx, top + h * 0.3f, num)
        num.color = INK; num.textSize = h * 0.11f
        c.drawText("%d".format(shownSpeed.toInt()), mx, top + h * 0.45f, num)
        txt.color = DIM; txt.textSize = h * 0.032f
        c.drawText("MPH", mx, top + h * 0.5f, txt)
        num.textSize = h * 0.08f; num.color = if (shift) RED else INK
        c.drawText("%d".format((shownRpm / 10).toInt() * 10), mx, top + h * 0.62f, num)
        c.drawText("RPM", mx, top + h * 0.67f, txt)

        // right: temps and oil pressure
        val l = w * 0.67f; val rr = w - pad
        val rows = listOf(
            Triple("Coolant", values[0x05], doubleArrayOf(40.0, 120.0, 105.0)),
            Triple("Oil temp", values[0x5C], doubleArrayOf(40.0, 150.0, 130.0)),
            Triple("Intake air", values[0x0F], doubleArrayOf(-10.0, 80.0, 55.0)),
            Triple("Outside", values[0x46], doubleArrayOf(-20.0, 45.0, 99.0))
        )
        val rh = (bot - top) / 5
        rows.forEachIndexed { i, (label, value, lim) ->
            val t = top + i * rh
            val bad = value != null && value >= lim[2]
            val cold = label == "Coolant" && value != null && value < 70
            tile(c, l, t + 4, rr, t + rh - 4, label, value?.let { "%.0f".format(it) } ?: "--", "°C",
                value?.let { ((it - lim[0]) / (lim[1] - lim[0])).coerceIn(0.0, 1.0).toFloat() }, bad)
            if (cold) { txt.textAlign = Paint.Align.RIGHT; txt.color = BLUE; txt.textSize = rh * 0.16f; c.drawText("COLD", rr - rh * 0.18f, t + rh * 0.78f, txt) }
        }
        val t = top + 4 * rh
        tile(c, l, t + 4, rr, t + rh - 4, "Oil pressure", "--", "bar", null, false)
        txt.textAlign = Paint.Align.RIGHT; txt.color = DIM; txt.textSize = rh * 0.14f
        c.drawText("needs add-on sensor", rr - rh * 0.18f, t + rh * 0.78f, txt)
    }

    // ---------------- screen 2: G-force and traces ----------------
    private fun drawG(c: Canvas, w: Float, h: Float, pad: Float, mph: Double) {
        val top = h * 0.22f; val bot = h - pad
        val size = min(w * 0.42f, bot - top)
        val cx = pad + size / 2; val cy = top + size / 2; val rad = size / 2 - 8
        gRect.set(cx - rad, cy - rad, cx + rad, cy + rad)
        fill.color = PANEL; c.drawCircle(cx, cy, rad, fill)
        stroke.color = OFF; stroke.strokeWidth = 2f
        for (k in 1..3) c.drawCircle(cx, cy, rad * k / 3f, stroke)
        c.drawLine(cx - rad, cy, cx + rad, cy, stroke); c.drawLine(cx, cy - rad, cx, cy + rad, stroke)
        txt.textSize = h * 0.028f; txt.color = DIM; txt.textAlign = Paint.Align.LEFT
        c.drawText("0.5", cx + rad / 3f * 1.5f + 4, cy - 6, txt); c.drawText("1.0", cx + rad - txt.measureText("1.0") - 4, cy - 6, txt)
        val scale = rad / 1.2f
        val px = (cx + gx * scale).toFloat().coerceIn(cx - rad, cx + rad)
        val py = (cy - gy * scale).toFloat().coerceIn(cy - rad, cy + rad)
        gTrail.addLast(px to py); if (gTrail.size > 60) gTrail.removeFirst()
        path.reset(); gTrail.forEachIndexed { i, (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
        stroke.color = Color.argb(120, 58, 167, 255); stroke.strokeWidth = 6f; c.drawPath(path, stroke)
        fill.color = ACC; c.drawCircle(px, py, h * 0.022f, fill)
        num.textAlign = Paint.Align.CENTER; num.color = INK; num.textSize = h * 0.06f
        c.drawText("%.2f G".format(hypot(gx, gy)), cx, cy - rad * 0.55f, num)
        txt.textAlign = Paint.Align.CENTER; txt.color = DIM; txt.textSize = h * 0.028f
        c.drawText(if (hasSensor) "Tap circle to zero" else "No motion sensor", cx, cy + rad * 0.75f, txt)

        // right side: peaks, traces, lambda, economy
        val l = pad * 2 + size; val rgt = w - pad
        val pw = (rgt - l) / 4
        val (mpgV, mpgU) = mpgText(mph)
        val peaks = listOf(Triple("Cornering", "%.2f".format(peakLat), "G"), Triple("Accel", "%.2f".format(peakAcc), "G"),
            Triple("Braking", "%.2f".format(peakBrake), "G"), Triple("Economy", mpgV, mpgU))
        peaks.forEachIndexed { i, (a, b, u) -> tile(c, l + i * pw + 4, top, l + (i + 1) * pw - 4, top + h * 0.14f, a, b, u, null, false) }
        val gTop = top + h * 0.17f; val gH = (bot - gTop - h * 0.12f) / 2
        trace(c, l, gTop, rgt, gTop + gH - 6, trRpm, RPM_MAX, "RPM", ACC)
        trace(c, l, gTop + gH, rgt, gTop + 2 * gH - 6, trThr, 100.0, "Throttle %", GREEN, trSpd, 130.0, "Speed", BLUE)
        // lambda (front O2): above 0.45 V rich, below lean
        val o2 = values[0x14]
        val lt = bot - h * 0.1f
        fill.color = PANEL; r.set(l, lt, rgt, bot); c.drawRoundRect(r, 12f, 12f, fill)
        txt.textAlign = Paint.Align.LEFT; txt.color = DIM; txt.textSize = h * 0.028f
        c.drawText("LEAN", l + 12, lt + h * 0.04f, txt); txt.textAlign = Paint.Align.RIGHT; c.drawText("RICH", rgt - 12, lt + h * 0.04f, txt)
        txt.textAlign = Paint.Align.CENTER; c.drawText(o2?.let { "Front O2 %.2f V".format(it) } ?: "Front O2 not reported", (l + rgt) / 2, lt + h * 0.04f, txt)
        if (o2 != null) {
            val x = l + 12 + (rgt - l - 24) * (o2 / 1.0).toFloat().coerceIn(0f, 1f)
            fill.color = if (o2 > 0.45) AMBER else BLUE
            c.drawCircle(x, lt + h * 0.07f, h * 0.015f, fill)
        }
    }

    private fun trace(c: Canvas, l: Float, t: Float, rr: Float, b: Float, data: DoubleArray, max: Double, label: String, col: Int,
                      data2: DoubleArray? = null, max2: Double = 1.0, label2: String = "", col2: Int = 0) {
        fill.color = PANEL; r.set(l, t, rr, b); c.drawRoundRect(r, 12f, 12f, fill)
        fun line(d: DoubleArray, m: Double, colr: Int) {
            if (trCount < 2) return
            path.reset()
            for (i in 0 until trCount) {
                val idx = (trHead - trCount + i + N_TRACE) % N_TRACE
                val x = l + 8 + (rr - l - 16) * i / (N_TRACE - 1).toFloat()
                val y = b - 8 - (b - t - 16) * (d[idx] / m).toFloat().coerceIn(0f, 1f)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            stroke.color = colr; stroke.strokeWidth = 4f; c.drawPath(path, stroke)
        }
        line(data, max, col); if (data2 != null) line(data2, max2, col2)
        txt.textAlign = Paint.Align.LEFT; txt.textSize = (b - t) * 0.13f
        txt.color = col; c.drawText(label, l + 14, t + (b - t) * 0.2f, txt)
        if (data2 != null) { txt.color = col2; c.drawText(label2, l + 14 + txt.measureText("$label   "), t + (b - t) * 0.2f, txt) }
    }

    // ---------------- screen 2: big sport ----------------
    private fun drawBig(c: Canvas, w: Float, h: Float, pad: Float, rpm: Double) {
        val shift = rpm >= shiftRpm
        num.textAlign = Paint.Align.CENTER
        num.color = if (shift && flashOn()) RED else INK
        num.textSize = h * 0.34f
        c.drawText("%d".format((shownRpm / 50).toInt() * 50), w * 0.4f, h * 0.62f, num)
        txt.color = DIM; txt.textSize = h * 0.04f; txt.textAlign = Paint.Align.CENTER
        c.drawText("RPM   ·   shift at ${shiftRpm.toInt()}${if (sport) "  (tap the bar to change)" else ""}", w * 0.4f, h * 0.72f, txt)
        num.color = ACC; num.textSize = h * 0.42f
        c.drawText(shownGear, w * 0.86f, h * 0.66f, num)
        num.color = INK; num.textSize = h * 0.12f
        c.drawText("%d mph".format(shownSpeed.toInt()), w * 0.4f, h * 0.92f, num)
        val cool = values[0x05]
        txt.textSize = h * 0.04f; txt.color = if (cool != null && cool < 70) AMBER else DIM
        c.drawText(cool?.let { "Coolant %.0f°".format(it) } ?: "", w * 0.86f, h * 0.9f, txt)
        boostPsi()?.let { txt.color = if (it > 0) ACC else DIM; c.drawText("Boost %+.1f psi (peak %.1f)".format(it, peakBoost), w * 0.86f, h * 0.96f, txt) }
    }

    // ---------------- screen 3: GPS lap timer ----------------
    private fun drawLap(c: Canvas, w: Float, h: Float, pad: Float) {
        val now = System.currentTimeMillis()
        val cur = if (lap.lapStart != 0L) now - lap.lapStart else null
        num.textAlign = Paint.Align.CENTER; num.color = INK; num.textSize = h * 0.2f
        c.drawText(fmtLap(cur), w * 0.36f, h * 0.45f, num)
        val dlt = lap.delta(now)
        if (dlt != null) {
            num.textSize = h * 0.12f; num.color = if (dlt <= 0) GREEN else RED
            c.drawText("%+.2f".format(dlt), w * 0.36f, h * 0.62f, num)
        }
        txt.textAlign = Paint.Align.CENTER; txt.color = DIM; txt.textSize = h * 0.035f
        c.drawText(when {
            !lap.hasFix -> "Waiting for GPS…"
            !lap.lineSet -> "Drive to your start/finish line and tap SET LINE as you cross it"
            lap.lapStart == 0L -> "Line set. Timing starts when you next cross it"
            else -> "GPS ±%.0f m".format(lap.accuracy)
        }, w * 0.36f, h * 0.72f, txt)
        lineRect.set(w * 0.1f, h * 0.78f, w * 0.62f, h * 0.92f)
        button(c, lineRect, if (lap.lineSet) "RESET LINE HERE" else "SET LINE", !lap.lineSet, h)
        // right: best, last, list
        val l = w * 0.7f; val rr = w - pad
        tile(c, l, h * 0.22f, rr, h * 0.36f, "Best lap", fmtLap(lap.best), "", null, false)
        tile(c, l, h * 0.38f, rr, h * 0.52f, "Last lap", fmtLap(lap.laps.lastOrNull()), "", null, false)
        txt.textAlign = Paint.Align.LEFT; txt.textSize = h * 0.035f
        lap.laps.takeLast(6).reversed().forEachIndexed { i, t ->
            txt.color = if (t == lap.best) GREEN else INK
            c.drawText("Lap ${lap.laps.size - i}   ${fmtLap(t)}", l + 8, h * 0.6f + i * h * 0.055f, txt)
        }
    }

    // ---------------- screen 4: drift ----------------
    private fun drawDrift(c: Canvas, w: Float, h: Float, pad: Float, mph: Double) {
        num.textAlign = Paint.Align.CENTER
        num.color = if (sliding) ACC else INK; num.textSize = h * 0.26f
        c.drawText("%.0f".format(if (sliding) slideScore else 0.0), w * 0.36f, h * 0.55f, num)
        txt.textAlign = Paint.Align.CENTER; txt.textSize = h * 0.05f
        txt.color = if (sliding) ACC else DIM
        c.drawText(if (sliding) "SLIDING  %.1f s".format(slideT) else "slide score", w * 0.36f, h * 0.64f, txt)
        // yaw meter
        val cx = w * 0.36f; val y = h * 0.78f; val half = w * 0.25f
        fill.color = PANEL; r.set(cx - half, y - h * 0.03f, cx + half, y + h * 0.03f); c.drawRoundRect(r, 10f, 10f, fill)
        val k = (Math.toDegrees(yaw) / 60.0).coerceIn(-1.0, 1.0).toFloat()
        fill.color = if (sliding) ACC else BLUE
        r.set(minOf(cx, cx + k * half), y - h * 0.03f, maxOf(cx, cx + k * half), y + h * 0.03f); c.drawRect(r, fill)
        txt.color = DIM; txt.textSize = h * 0.03f
        c.drawText("rotation %.0f°/s".format(Math.toDegrees(yaw)), cx, y + h * 0.08f, txt)
        val l = w * 0.7f; val rr = w - pad
        tile(c, l, h * 0.22f, rr, h * 0.36f, "Best slide", "%.0f".format(bestSlide), "pts", null, false)
        tile(c, l, h * 0.38f, rr, h * 0.52f, "Session", "%.0f".format(totalScore), "pts", null, false)
        tile(c, l, h * 0.54f, rr, h * 0.68f, "Slides", "$slides", "", null, false)
        tile(c, l, h * 0.70f, rr, h * 0.84f, "Speed", "%.0f".format(mph), "mph", null, false)
        statsRect.set(l, h * 0.22f, rr, h * 0.68f)
        txt.textAlign = Paint.Align.RIGHT; txt.color = DIM; txt.textSize = h * 0.026f
        c.drawText("Estimated from the tablet's gyro. Private ground only.", rr, h * 0.92f, txt)
    }

    // ---------------- screen 5: head-up display (mirrored for the windscreen) ----------------
    private val hudPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD); style = Paint.Style.FILL_AND_STROKE
        strokeJoin = Paint.Join.ROUND; color = Color.WHITE
    }

    /** Forces the screen to full brightness while the HUD is showing. */
    private fun setMaxBrightness(on: Boolean) {
        val act = context as? android.app.Activity ?: return
        val lp = act.window.attributes
        lp.screenBrightness = if (on) 1f else android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        act.window.attributes = lp
    }
    private var hudBright = false

    private fun drawHud(c: Canvas, w: Float, h: Float, rpm: Double) {
        fill.color = Color.BLACK; c.drawRect(0f, h * 0.2f, w, h, fill)
        c.save(); if (hudVertical) c.scale(1f, -1f, w / 2, (h * 0.2f + h) / 2) else c.scale(-1f, 1f, w / 2, h / 2)
        // pure white with a thick outline: the brightest a screen can show, and fat strokes reflect best
        val shift = rpm >= shiftRpm
        hudPaint.textAlign = Paint.Align.CENTER
        hudPaint.color = Color.WHITE; hudPaint.textSize = h * 0.46f; hudPaint.strokeWidth = h * 0.012f
        c.drawText("%d".format(shownSpeed.toInt()), w * 0.42f, h * 0.74f, hudPaint)
        hudPaint.color = if (shift && flashOn()) Color.RED else Color.WHITE; hudPaint.textSize = h * 0.32f
        c.drawText(shownGear, w * 0.84f, h * 0.68f, hudPaint)
        val fr = (shownRpm / RPM_MAX).coerceIn(0.0, 1.0).toFloat()
        fill.color = if (shift) Color.RED else Color.WHITE
        r.set(w * 0.08f, h * 0.83f, w * 0.08f + w * 0.84f * fr, h * 0.92f); c.drawRect(r, fill)
        c.restore()
        txt.textAlign = Paint.Align.CENTER; txt.color = DIM; txt.textSize = h * 0.028f
        c.drawText("Tap the screen to flip the HUD the other way · best at night", w / 2, h * 0.215f, txt)
    }

    private fun drawWarnings(c: Canvas, w: Float, h: Float) {
        val cool = values[0x05]
        val warn = when {
            (cool ?: 0.0) >= 110 -> "ENGINE HOT"
            values[0x42]?.let { it < 11.8 } == true -> "LOW VOLTAGE"
            values[0x5C]?.let { it >= 130 } == true -> "OIL HOT"
            sport && cool != null && cool < 70 && shownRpm > 4500 -> "ENGINE COLD · GO EASY"
            else -> null
        }
        if (warn != null && flashOn()) {
            txt.textSize = h * 0.055f; txt.textAlign = Paint.Align.CENTER
            val bw = txt.measureText(warn) / 2 + h * 0.04f
            fill.color = if (warn.startsWith("ENGINE COLD")) AMBER else RED; r.set(w / 2 - bw, h * 0.22f, w / 2 + bw, h * 0.31f); c.drawRoundRect(r, 12f, 12f, fill)
            txt.color = Color.BLACK; c.drawText(warn, w / 2, h * 0.287f, txt)
        }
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
