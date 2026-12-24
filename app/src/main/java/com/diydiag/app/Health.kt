package com.diydiag.app

import java.io.File
import java.util.Locale

/** One emissions self-test ("readiness monitor") the MOT emissions check looks at. */
data class Monitor(val name: String, val supported: Boolean, val complete: Boolean)

object Health {
    /** Decodes service 01 PID 01 bytes B, C, D into readiness monitors (SAE J1979). */
    fun monitors(s: IntArray): List<Monitor> {
        val b = s[1]; val c = s[2]; val d = s[3]
        val out = ArrayList<Monitor>()
        listOf("Misfire", "Fuel system", "Components").forEachIndexed { i, n ->
            out.add(Monitor(n, b and (1 shl i) != 0, b and (1 shl (i + 4)) == 0))
        }
        val spark = b and 0x08 == 0
        val names = if (spark) listOf("Catalyst", "Heated catalyst", "Evaporative system", "Secondary air", "A/C refrigerant", "O2 sensors", "O2 sensor heaters", "EGR system")
                    else listOf("NMHC catalyst", "NOx aftertreatment", "", "Boost pressure", "", "Exhaust gas sensor", "Particulate filter", "EGR / VVT")
        names.forEachIndexed { i, n -> if (n.isNotEmpty()) out.add(Monitor(n, c and (1 shl i) != 0, d and (1 shl i) == 0)) }
        return out
    }
}

/** Writes live data to a CSV file you can open in a spreadsheet. */
class DataLogger(val file: File) {
    private val w = file.bufferedWriter()
    private var cols: List<Pid> = emptyList()
    private val t0 = System.currentTimeMillis()

    fun header(c: List<Pid>) {
        cols = c
        w.write("time_s," + cols.joinToString(",") { "${it.label} (${it.unit})" } + "\n")
    }

    fun row(values: Map<Int, Double>) {
        val t = (System.currentTimeMillis() - t0) / 1000.0
        w.write(String.format(Locale.US, "%.2f", t) + "," +
            cols.joinToString(",") { p -> values[p.code]?.let { String.format(Locale.US, "%.2f", it) } ?: "" } + "\n")
    }

    fun close() { try { w.close() } catch (_: Exception) { } }
}
