package com.diydiag.app

import android.app.AlertDialog
import android.content.Intent
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

// Extra screens for MainActivity: trips, service tracker, tests, car profile settings.

// ---------------- Trips ----------------
internal fun MainActivity.tripSummary(c: LinearLayout, t: JSONObject) {
    val price = Prefs.fuelPrice(this)
    val miles = t.optDouble("miles"); val fuel = t.optDouble("fuelL")
    val mpg = if (fuel > 0.01 && miles > 0.1) miles / (fuel / 4.546) else null
    val rows = listOf(
        "Distance" to "%.1f miles in %.0f min".format(miles, t.optDouble("mins")),
        "Fuel" to if (fuel > 0.01) "%.2f L  ·  £%.2f".format(fuel, fuel * price) else "Not reported by the car",
        "Average economy" to (mpg?.let { "%.1f mpg".format(it) } ?: "--"),
        "Top speed" to "%.0f mph".format(t.optDouble("top")),
        "Best 0-60" to t.optDouble("best060").let { if (it > 0) "%.1f s".format(it) else "--" },
        "Peak G" to "%.2f G".format(t.optDouble("peakG")),
        "Best lap" to t.optLong("bestLap").let { if (it > 0) fmtLap(it) + " (${t.optInt("laps")} laps)" else "--" },
        "Drift score" to "%.0f".format(t.optDouble("drift")),
        "Peak RPM" to "%.0f".format(t.optDouble("peakRpm"))
    )
    rows.forEachIndexed { i, (k, v) -> val cd = card(v, k, if (i == 0) Pal.YELLOW else Pal.CYAN); c.addView(cd); cd.popIn(i * 70L) }
    val text = "DIYDIAG drive · ${t.optString("car")}\n" + rows.joinToString("\n") { "${it.first}: ${it.second}" }
    c.addView(button("Share this drive", true) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Share drive"))
    })
}

internal fun MainActivity.tripsPage(c: LinearLayout) {
    val trips = Prefs.trips(this)
    if (trips.length() == 0) { c.addView(text("No drives yet. Use the race screen on a drive and it'll appear here.", 14f, Pal.DIM)); return }
    var miles = 0.0; var fuel = 0.0
    for (i in 0 until trips.length()) { val t = trips.getJSONObject(i); miles += t.optDouble("miles"); fuel += t.optDouble("fuelL") }
    c.addView(card("%.0f miles  ·  £%.2f fuel".format(miles, fuel * Prefs.fuelPrice(this)), "Across your last ${trips.length()} drives", Pal.YELLOW))
    val fmt = SimpleDateFormat("EEE d MMM, HH:mm", Locale.UK)
    for (i in 0 until trips.length()) {
        val t = trips.getJSONObject(i)
        val cd = card(fmt.format(Date(t.optLong("start"))), "%.1f mi · top %.0f mph · peak %.2f G".format(t.optDouble("miles"), t.optDouble("top"), t.optDouble("peakG")), Pal.CYAN)
        cd.setOnClickListener { closePage(); openPage("Trip summary") { tripSummary(it, t) } }
        c.addView(cd); cd.popIn(i * 40L)
    }
}

// ---------------- Service tracker ----------------
private data class ServiceItem(val key: String, val name: String, val miles: Int, val months: Int)
private val SERVICE = listOf(
    ServiceItem("oil", "Oil and filter", 10000, 12),
    ServiceItem("air", "Air filter", 20000, 24),
    ServiceItem("plugs", "Spark plugs", 40000, 48),
    ServiceItem("brakefluid", "Brake fluid", 0, 24),
    ServiceItem("coolant", "Coolant", 0, 48),
    ServiceItem("cabin", "Cabin filter", 20000, 24)
)

internal fun MainActivity.servicePage(c: LinearLayout) {
    val miles = Prefs.mileage(this)
    c.addView(text("Current mileage: ${if (miles > 0) "%,d".format(miles) else "not set"}", 16f, Pal.INK, true))
    c.addView(button("Update mileage") { askNumber("Current mileage", miles) { Prefs.setMileage(this, it); closePage(); openPage("Service") { servicePage(it) } } })
    val done = Prefs.service(this)
    val now = System.currentTimeMillis()
    SERVICE.forEachIndexed { i, item ->
        val rec = done.optJSONObject(item.key)
        val body: String; var frac = 0.0
        if (rec == null) body = "Not recorded yet. Tap Done when you next do it."
        else {
            val byMiles = if (item.miles > 0 && miles > 0) (miles - rec.optInt("miles")).toDouble() / item.miles else 0.0
            val byTime = (now - rec.optLong("date")) / (item.months * 30.4 * 86400000.0)
            frac = maxOf(byMiles, byTime)
            val left = buildList {
                if (item.miles > 0 && miles > 0) add("%,d miles".format(item.miles - (miles - rec.optInt("miles"))))
                add("%.0f months".format(item.months * (1 - byTime)))
            }.joinToString(" or ")
            body = if (frac >= 1) "OVERDUE" else "Due in $left"
        }
        val cd = card(item.name, body, when { rec == null -> Pal.LINE; frac >= 1 -> Pal.RED; frac > 0.8 -> Pal.AMBER; else -> Pal.GREEN })
        cd.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100; progress = (frac * 100).toInt().coerceIn(0, 100) })
        cd.addView(button("Done today") {
            Prefs.setService(this, item.key, Prefs.mileage(this), System.currentTimeMillis())
            closePage(); openPage("Service") { servicePage(it) }
        })
        c.addView(cd); cd.popIn(i * 60L)
    }
}

private fun MainActivity.askNumber(title: String, current: Int, done: (Int) -> Unit) {
    val e = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(if (current > 0) current.toString() else "") }
    AlertDialog.Builder(this).setTitle(title).setView(e).setNegativeButton("Cancel", null)
        .setPositiveButton("Save") { _, _ -> e.text.toString().toIntOrNull()?.let(done) }.show()
}

// ---------------- Tests ----------------
internal fun MainActivity.testsPage(c: LinearLayout) {
    val out = box()
    c.addView(text("Idle smoothness: engine running and warm, idling, nothing switched on.", 14f, Pal.DIM))
    c.addView(button("Idle smoothness test (15 s)", true) { idleTest(out) })
    c.addView(text("Charging: engine running. Needs your car to report voltage.", 14f, Pal.DIM).apply { setPadding(0, d(16), 0, 0) })
    c.addView(button("Charging test") { chargingTest(out) })
    c.addView(text("Cranking: ignition on, tap the button, then start the engine within 10 seconds.", 14f, Pal.DIM).apply { setPadding(0, d(16), 0, 0) })
    c.addView(button("Battery cranking test") { crankTest(out) })
    c.addView(out)
}

/** Misfires show up as quick RPM dips at idle, so we look at how steady the idle is. */
private fun MainActivity.idleTest(out: LinearLayout) = job("Measuring idle for 15 seconds…") {
    val o = obd!!
    if (!o.ensure()) { setStatus("The engine computer didn't answer."); return@job }
    val samples = ArrayList<Double>()
    val end = System.currentTimeMillis() + 15000
    while (System.currentTimeMillis() < end) o.readPid(0x0C, 2)?.let { samples.add((it[0] * 256 + it[1]) / 4.0) }
    if (samples.size < 10) { setStatus("Not enough readings. Is the engine running?"); return@job }
    val mean = samples.average()
    val sd = sqrt(samples.map { (it - mean) * (it - mean) }.average())
    val dips = samples.count { it < mean - 100 }
    val codes = (o.readDtcs(0x03).orEmpty() + o.readDtcs(0x07).orEmpty()).filter { it.startsWith("P03") }
    val verdict = when { sd < 15 && dips == 0 -> "Smooth"; sd < 35 && dips <= 2 -> "Slightly uneven"; else -> "Rough" }
    val col = when (verdict) { "Smooth" -> Pal.GREEN; "Slightly uneven" -> Pal.AMBER; else -> Pal.RED }
    ui {
        out.removeAllViews()
        val cd = card("Idle: $verdict", "Average %.0f rpm, variation ±%.0f rpm, %d dips over %d readings.\n".format(mean, sd, dips, samples.size) +
            (if (codes.isEmpty()) "No misfire codes stored." else "Misfire codes: ${codes.joinToString()} (${codes.joinToString { Dtc.describe(it).text }})") +
            (if (verdict != "Smooth") "\nOn an N42, check coils, plugs and for vacuum leaks. A coil swap between cylinders shows if a misfire follows the coil." else ""), col)
        out.addView(cd); cd.popIn()
    }
    setStatus("Idle test done.")
}

private fun MainActivity.chargingTest(out: LinearLayout) = job("Reading charging voltage…") {
    val o = obd!!
    if (!o.ensure()) { setStatus("The engine computer didn't answer."); return@job }
    val v = (1..5).mapNotNull { o.readPid(0x42, 2)?.let { (it[0] * 256 + it[1]) / 1000.0 } }
    ui {
        out.removeAllViews()
        val cd = if (v.isEmpty()) card("Voltage not reported", "Your car's engine computer doesn't send battery voltage over OBD (common on early-2000s cars). A cheap multimeter across the battery does the same test: about 14 V with the engine running is healthy.", Pal.AMBER)
        else {
            val avg = v.average()
            when {
                avg in 13.4..14.9 -> card("Charging OK: %.2f V".format(avg), "The alternator is charging normally.", Pal.GREEN)
                avg > 14.9 -> card("Too high: %.2f V".format(avg), "The alternator's regulator may be faulty and could cook the battery.", Pal.RED)
                avg >= 12.2 -> card("%.2f V".format(avg), "That's an engine-off reading. Start the engine and run the test again.", Pal.AMBER)
                else -> card("Low: %.2f V".format(avg), "Not charging properly, or the battery is flat. Check the alternator belt and battery.", Pal.RED)
            }
        }
        out.addView(cd); cd.popIn()
    }
    setStatus("Charging test done.")
}

private fun MainActivity.crankTest(out: LinearLayout) = job("Start the engine now…") {
    val o = obd!!
    if (!o.ensure()) { setStatus("The engine computer didn't answer."); return@job }
    var min = 99.0; var count = 0; var gaps = 0
    val end = System.currentTimeMillis() + 10000
    while (System.currentTimeMillis() < end) {
        val r = o.readPid(0x42, 2)
        if (r != null) { min = minOf(min, (r[0] * 256 + r[1]) / 1000.0); count++ } else gaps++
        if (gaps > 8 && count == 0) break
    }
    ui {
        out.removeAllViews()
        val cd = when {
            count == 0 -> card("Voltage not reported", "Your car doesn't send voltage over OBD, so this test can't run on it. A multimeter on the battery while someone cranks does the same job: it shouldn't drop below about 9.6 V.", Pal.AMBER)
            min >= 10.0 -> card("Battery strong: lowest %.1f V".format(min), "The battery held up well while cranking.", Pal.GREEN)
            min >= 9.6 -> card("Battery OK: lowest %.1f V".format(min), "Fine for now. Keep an eye on it in cold weather.", Pal.AMBER)
            else -> card("Battery weak: lowest %.1f V".format(min), "It dropped low while cranking. The battery is likely on its way out.", Pal.RED)
        }
        out.addView(cd); cd.popIn()
    }
    setStatus("Cranking test done.")
}

// ---------------- Car profile, voice, fuel price ----------------
internal fun MainActivity.carSettings(c: LinearLayout) {
    val profiles = Prefs.profiles(this)
    val active = Prefs.activeIndex(this).coerceIn(0, profiles.size - 1)
    c.addView(heading("Car"))
    profiles.forEachIndexed { i, p ->
        val cd = card(p.name + if (i == active) "  ✓" else "", "Gears ${p.gears.joinToString(" / ")} · final drive ${p.finalDrive} · tyres ${p.tyre} · shift ${p.shiftRpm}", if (i == active) Pal.YELLOW else Pal.LINE)
        cd.setOnClickListener { Prefs.setActive(this, i); closePage(); openPage("Settings") { settingsPage(it) } }
        cd.setOnLongClickListener { editProfile(i); true }
        c.addView(cd)
    }
    c.addView(text("Tap a car to use it, long-press to edit. Tyres = the factory size the car was built with.", 12f, Pal.DIM))
    c.addView(button("Add a car") { editProfile(-1) })
    c.addView(heading("Voice and fuel"))
    c.addView(CheckBox(this).apply {
        text = "Voice callouts (shift, laps, 0-60, warnings)"; setTextColor(Pal.INK); isChecked = Prefs.voice(context)
        setOnCheckedChangeListener { _, on -> Prefs.setVoice(context, on) }
    })
    c.addView(button("Fuel price: £%.2f per litre".format(Prefs.fuelPrice(this))) {
        val e = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText("%.2f".format(Prefs.fuelPrice(context))) }
        AlertDialog.Builder(this).setTitle("Fuel price (£ per litre)").setView(e).setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ -> e.text.toString().toDoubleOrNull()?.let { Prefs.setFuelPrice(this, it) }; closePage(); openPage("Settings") { settingsPage(it) } }.show()
    })
}

private fun MainActivity.editProfile(index: Int) {
    val list = Prefs.profiles(this).toMutableList()
    val p = if (index >= 0) list[index] else CarProfile("New car", doubleArrayOf(3.5, 2.0, 1.4, 1.0, 0.8), 3.5, "205/55R16", 6000, 6500)
    val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(d(20), d(8), d(20), 0) }
    fun field(label: String, value: String, numeric: Boolean = false): EditText {
        form.addView(text(label, 13f, Pal.DIM))
        val e = EditText(this)
        e.hint = label; e.setText(value); if (numeric) e.inputType = InputType.TYPE_CLASS_NUMBER
        form.addView(e)
        return e
    }
    val name = field("Name", p.name)
    val gears = field("Gear ratios, separated by /", p.gears.joinToString(" / "))
    val fd = field("Final drive", p.finalDrive.toString())
    val tyre = field("Factory tyre size", p.tyre)
    val shift = field("Shift light rpm", p.shiftRpm.toString(), true)
    val red = field("Redline rpm", p.redline.toString(), true)
    AlertDialog.Builder(this).setTitle(if (index >= 0) "Edit car" else "Add a car").setView(android.widget.ScrollView(this).apply { addView(form) })
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Save") { _, _ ->
            val g = gears.text.toString().split("/").mapNotNull { it.trim().toDoubleOrNull() }
            val np = CarProfile(name.text.toString().ifBlank { "Car" }, if (g.isNotEmpty()) g.toDoubleArray() else p.gears,
                fd.text.toString().toDoubleOrNull() ?: p.finalDrive, tyre.text.toString().ifBlank { p.tyre },
                shift.text.toString().toIntOrNull() ?: p.shiftRpm, red.text.toString().toIntOrNull() ?: p.redline)
            if (index >= 0) list[index] = np else list.add(np)
            Prefs.saveProfiles(this, list)
            if (index < 0) Prefs.setActive(this, list.size - 1)
            closePage(); openPage("Settings") { settingsPage(it) }
        }.show()
}
