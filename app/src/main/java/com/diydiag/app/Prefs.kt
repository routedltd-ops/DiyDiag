package com.diydiag.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI

/** Gearing and limits for one car, so gear display, shift lights and speed maths fit it. */
data class CarProfile(
    val name: String, val gears: DoubleArray, val finalDrive: Double,
    val tyre: String, val shiftRpm: Int, val redline: Int
) {
    /** Rolling circumference in metres of the factory tyre size (what the car calculates speed from). */
    val tyreCirc: Double get() = tyreCircumference(tyre)

    fun toJson(): JSONObject = JSONObject().put("name", name).put("gears", JSONArray(gears.toList()))
        .put("fd", finalDrive).put("tyre", tyre).put("shift", shiftRpm).put("red", redline)

    companion object {
        fun fromJson(o: JSONObject): CarProfile {
            val g = o.getJSONArray("gears")
            return CarProfile(o.getString("name"), DoubleArray(g.length()) { g.getDouble(it) }, o.getDouble("fd"),
                o.getString("tyre"), o.getInt("shift"), o.getInt("red"))
        }
        val E46_316I = CarProfile("BMW E46 316i (N42) manual", doubleArrayOf(4.23, 2.52, 1.66, 1.22, 1.00), 3.38, "195/65R15", 6200, 6500)
    }
}

/** "205/55R16" -> rolling circumference in metres. Falls back to 1.99 m. */
fun tyreCircumference(s: String): Double {
    val m = Regex("(\\d{3})\\s*/\\s*(\\d{2})\\s*[A-Za-z]*\\s*(\\d{2})").find(s) ?: return 1.99
    val (w, a, r) = m.destructured
    val dia = r.toInt() * 25.4 + 2 * w.toInt() * a.toInt() / 100.0
    return PI * dia / 1000 * 0.98
}

/** Everything the app remembers between launches. */
object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("diydiag", Context.MODE_PRIVATE)

    fun profiles(c: Context): List<CarProfile> {
        val s = sp(c).getString("profiles", null) ?: return listOf(CarProfile.E46_316I)
        return try {
            val a = JSONArray(s)
            (0 until a.length()).map { CarProfile.fromJson(a.getJSONObject(it)) }.ifEmpty { listOf(CarProfile.E46_316I) }
        } catch (e: Exception) { listOf(CarProfile.E46_316I) }
    }
    fun saveProfiles(c: Context, list: List<CarProfile>) {
        val a = JSONArray(); list.forEach { a.put(it.toJson()) }
        sp(c).edit().putString("profiles", a.toString()).apply()
    }
    fun activeIndex(c: Context) = sp(c).getInt("active", 0)
    fun setActive(c: Context, i: Int) = sp(c).edit().putInt("active", i).apply()
    fun active(c: Context): CarProfile = profiles(c).let { it.getOrElse(activeIndex(c)) { _ -> it[0] } }

    fun voice(c: Context) = sp(c).getBoolean("voice", true)
    fun setVoice(c: Context, on: Boolean) = sp(c).edit().putBoolean("voice", on).apply()
    fun fuelPrice(c: Context) = sp(c).getFloat("fuel", 1.45f).toDouble()
    fun setFuelPrice(c: Context, v: Double) = sp(c).edit().putFloat("fuel", v.toFloat()).apply()
    fun mileage(c: Context) = sp(c).getInt("miles", 0)
    fun setMileage(c: Context, v: Int) = sp(c).edit().putInt("miles", v).apply()

    fun trips(c: Context): JSONArray = try { JSONArray(sp(c).getString("trips", "[]")) } catch (e: Exception) { JSONArray() }
    fun addTrip(c: Context, t: JSONObject) {
        val old = trips(c); val a = JSONArray().put(t)
        for (i in 0 until minOf(old.length(), 49)) a.put(old.get(i))
        sp(c).edit().putString("trips", a.toString()).apply()
    }

    fun service(c: Context): JSONObject = try { JSONObject(sp(c).getString("service", "{}")) } catch (e: Exception) { JSONObject() }
    fun setService(c: Context, key: String, miles: Int, date: Long) {
        val o = service(c).put(key, JSONObject().put("miles", miles).put("date", date))
        sp(c).edit().putString("service", o.toString()).apply()
    }
}
