package com.diydiag.app

/**
 * Live-data readings (OBD service 01). Formulas from SAE J1979.
 * n = number of data bytes the car sends back. hi/lo = warning limits.
 */
data class Pid(
    val code: Int, val label: String, val unit: String, val dec: Int, val n: Int,
    val min: Double, val max: Double, val hi: Double? = null, val lo: Double? = null,
    val f: (IntArray) -> Double
)

object Pids {
    val RPM = Pid(0x0C, "RPM", "rpm", 0, 2, 0.0, 7000.0) { (it[0] * 256 + it[1]) / 4.0 }
    val SPEED = Pid(0x0D, "Speed", "mph", 0, 1, 0.0, 160.0) { it[0] * 0.621371 }

    /** Everything else, in the order it fills the screen. Only the ones your car supports are shown. */
    val OTHERS = listOf(
        Pid(0x05, "Coolant", "°C", 0, 1, 0.0, 130.0, hi = 110.0) { it[0] - 40.0 },
        Pid(0x11, "Throttle", "%", 0, 1, 0.0, 100.0) { it[0] * 100 / 255.0 },
        Pid(0x04, "Load", "%", 0, 1, 0.0, 100.0) { it[0] * 100 / 255.0 },
        Pid(0x0F, "Intake air", "°C", 0, 1, -10.0, 80.0, hi = 60.0) { it[0] - 40.0 },
        Pid(0x5C, "Oil temp", "°C", 0, 1, 0.0, 150.0, hi = 130.0) { it[0] - 40.0 },
        Pid(0x42, "Battery", "V", 1, 2, 10.0, 15.5, hi = 15.0, lo = 12.0) { (it[0] * 256 + it[1]) / 1000.0 },
        Pid(0x0E, "Ignition", "°", 1, 1, -10.0, 45.0) { it[0] / 2.0 - 64 },
        Pid(0x10, "Air flow", "g/s", 1, 2, 0.0, 120.0) { (it[0] * 256 + it[1]) / 100.0 },
        Pid(0x06, "Short trim", "%", 1, 1, -25.0, 25.0, hi = 15.0, lo = -15.0) { (it[0] - 128) * 100 / 128.0 },
        Pid(0x07, "Long trim", "%", 1, 1, -25.0, 25.0, hi = 10.0, lo = -10.0) { (it[0] - 128) * 100 / 128.0 },
        Pid(0x14, "O2 front", "V", 2, 2, 0.0, 1.0) { it[0] / 200.0 },
        Pid(0x15, "O2 rear", "V", 2, 2, 0.0, 1.0) { it[0] / 200.0 },
        Pid(0x0B, "Manifold", "kPa", 0, 1, 0.0, 120.0) { it[0].toDouble() },
        Pid(0x46, "Outside", "°C", 0, 1, -20.0, 45.0) { it[0] - 40.0 },
        Pid(0x33, "Barometer", "kPa", 0, 1, 70.0, 110.0) { it[0].toDouble() },
        Pid(0x2F, "Fuel", "%", 0, 1, 0.0, 100.0, lo = 10.0) { it[0] * 100 / 255.0 },
        Pid(0x1F, "Run time", "s", 0, 2, 0.0, 3600.0) { (it[0] * 256 + it[1]).toDouble() }
    )
}
