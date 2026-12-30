package com.diydiag.app

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * GPS lap timer. Set a start/finish point while driving over it; a lap is counted each time
 * the car passes closest to that point again. Keeps the best lap's distance/time trace so it
 * can show a live gap ("delta") to your best.
 */
class LapTimer {
    var lineSet = false; private set
    var hasFix = false; private set
    var accuracy = 0f; private set
    var lapStart = 0L; private set
    val laps = ArrayList<Long>()
    var best: Long? = null; private set

    private var lineLat = 0.0; private var lineLon = 0.0
    private var lastLat = 0.0; private var lastLon = 0.0
    private var curDist = 0.0
    private val cur = ArrayList<Pair<Double, Long>>()
    private var bestTrace: List<Pair<Double, Long>> = emptyList()
    private var prevD = Double.MAX_VALUE
    private var approaching = false
    private val RADIUS = 50.0

    fun setLine() {
        if (!hasFix) return
        lineLat = lastLat; lineLon = lastLon; lineSet = true
        lapStart = 0; curDist = 0.0; cur.clear(); prevD = 0.0; approaching = false
    }

    fun reset() { lineSet = false; lapStart = 0; laps.clear(); best = null; bestTrace = emptyList(); cur.clear() }

    /** Feed a GPS fix. Returns "start", "lap" or "best" when something happens. */
    fun update(lat: Double, lon: Double, acc: Float, t: Long): String? {
        if (hasFix) curDist += dist(lastLat, lastLon, lat, lon)
        lastLat = lat; lastLon = lon; hasFix = true; accuracy = acc
        if (!lineSet) return null
        val d = dist(lat, lon, lineLat, lineLon)
        var ev: String? = null
        if (approaching && d > prevD && prevD < RADIUS) {
            approaching = false
            if (lapStart == 0L) { lapStart = t; ev = "start" }
            else if (t - lapStart > 15000) {
                val lt = t - lapStart
                laps.add(lt)
                val isBest = best == null || lt < best!!
                if (isBest) { best = lt; bestTrace = ArrayList(cur) }
                lapStart = t; ev = if (isBest) "best" else "lap"
            }
            curDist = 0.0; cur.clear()
        }
        if (d < RADIUS && d < prevD) approaching = true
        prevD = d
        if (lapStart != 0L) cur.add(curDist to (t - lapStart))
        return ev
    }

    /** Seconds ahead (negative) or behind (positive) your best lap at this point, or null. */
    fun delta(now: Long): Double? {
        if (lapStart == 0L || bestTrace.size < 2) return null
        val elapsed = now - lapStart
        val i = bestTrace.indexOfFirst { it.first >= curDist }
        if (i <= 0) return null
        val (d0, t0) = bestTrace[i - 1]; val (d1, t1) = bestTrace[i]
        val bt = t0 + (t1 - t0) * ((curDist - d0) / (d1 - d0).coerceAtLeast(0.01))
        return (elapsed - bt) / 1000.0
    }

    private fun dist(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val r = 6371000.0
        val dLa = Math.toRadians(la2 - la1); val dLo = Math.toRadians(lo2 - lo1)
        val a = sin(dLa / 2) * sin(dLa / 2) + cos(Math.toRadians(la1)) * cos(Math.toRadians(la2)) * sin(dLo / 2) * sin(dLo / 2)
        return 2 * r * atan2(sqrt(a), sqrt(1 - a))
    }
}

fun fmtLap(ms: Long?): String = ms?.let { "%d:%05.2f".format(it / 60000, (it % 60000) / 1000.0) } ?: "--:--.--"
