package com.diydiag.app

import android.app.AlertDialog
import android.content.pm.ActivityInfo
import android.view.ViewGroup
import android.view.WindowManager
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.coroutines.coroutineContext
import kotlin.math.sin
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher() // one job on the cable at a time
    private var link: UsbLink? = null
    private var obd: KLineObd? = null
    private var ds2: Ds2? = null
    private var kwp: BmwKwp? = null
    private var busy = false

    private lateinit var status: TextView
    private lateinit var updateText: TextView
    private lateinit var updateBtn: Button
    private var pending: Updater.Release? = null
    private lateinit var results: LinearLayout
    private lateinit var modules: LinearLayout
    private lateinit var logView: TextView
    private lateinit var dtr: CheckBox
    private val logText = StringBuilder()

    private val YELLOW = Color.parseColor("#FFD400")
    private val INK = Color.parseColor("#EEF2F5")
    private val DIM = Color.parseColor("#8A96A3")
    private val PANEL = Color.parseColor("#14181D")
    private val RED = Color.parseColor("#FF3B30")

    companion object { const val ACTION_PERMISSION = "com.diydiag.app.USB_PERMISSION" }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == ACTION_PERMISSION) {
                if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect()
                else setStatus("USB permission refused. Tap Connect cable and choose OK.")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        val f = IntentFilter(ACTION_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(permissionReceiver, f)
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) connect()
        checkUpdate(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) connect()
    }

    override fun onDestroy() {
        unregisterReceiver(permissionReceiver)
        link?.close()
        super.onDestroy()
    }

    // ---------- UI ----------
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun text(s: String, size: Float = 16f, color: Int = INK, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 15f
        setTextColor(if (primary) Color.BLACK else INK)
        setBackgroundColor(if (primary) YELLOW else PANEL)
        minHeight = dp(48)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(20), dp(16), dp(32)) }
        root.addView(text("DIYDIAG", 28f, YELLOW, true))
        updateText = text("Build ${Updater.installedBuild(this)}", 13f, DIM)
        root.addView(updateText)
        updateBtn = button("Check for updates") { checkUpdate(true) }
        root.addView(updateBtn)
        status = text("Plug the cable into the car and the tablet, turn the ignition to position 2, then tap Connect cable.", 15f, DIM)
        root.addView(status)
        root.addView(button("Connect cable", true) { connect() })
        dtr = CheckBox(this).apply {
            text = "Power cable K-line with DTR (untick if nothing answers)"; setTextColor(DIM); isChecked = true
            setOnCheckedChangeListener { _, on -> link?.setLines(on, false) }
        }
        root.addView(dtr)

        root.addView(text("Live data", 20f, INK, true).apply { setPadding(0, dp(20), 0, 0) })
        root.addView(button("Race screen (live)", true) { openRace(false) })
        root.addView(button("Race screen demo (no car needed)") { openRace(true) })

        root.addView(text("Engine (standard OBD)", 20f, INK, true).apply { setPadding(0, dp(20), 0, 0) })
        root.addView(button("Read engine codes") { scan("Reading") })
        root.addView(button("Clear engine codes") { confirmClear() })
        root.addView(button("Rescan") { scan("Rescanning") })
        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(results)

        root.addView(text("BMW modules (DS2)", 20f, INK, true).apply { setPadding(0, dp(20), 0, 0) })
        root.addView(text("Finds which modules answer and shows their part numbers.", 14f, DIM))
        root.addView(button("Find modules") { findModules() })
        root.addView(button("Scan every address (read-only, about 1 minute)") { sweepModules() })
        root.addView(button("Engine computer (N42, KWP2000, experimental)") { readDme() })
        modules = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(modules)

        root.addView(text("Log", 20f, INK, true).apply { setPadding(0, dp(20), 0, 0) })
        root.addView(button("Copy log") {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("DIYDIAG log", logText))
            setStatus("Log copied.")
        })
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 11f; setTextColor(Color.parseColor("#9FD8FF"))
            setBackgroundColor(Color.parseColor("#07090B")); setPadding(dp(8), dp(8), dp(8), dp(8)); setTextIsSelectable(true)
        }
        root.addView(logView)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun setStatus(s: String) = runOnUiThread { status.text = s }

    private fun log(s: String) = runOnUiThread {
        logText.append(s).append('\n')
        if (logText.length > 30000) logText.delete(0, logText.length - 20000)
        logView.text = logText
    }

    private fun card(title: String, body: String, color: Int): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setBackgroundColor(PANEL); setPadding(dp(12), dp(10), dp(12), dp(10))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        addView(text(title, 18f, color, true)); addView(text(body, 14f, DIM))
    }

    // ---------- Cable ----------
    private fun connect() {
        if (link != null) { setStatus("Cable already connected (${link!!.chip})."); return }
        val manager = getSystemService(USB_SERVICE) as UsbManager
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(manager).firstOrNull()
        if (driver == null) { setStatus("No supported cable found. Check the USB adapter and that the cable is plugged in."); return }
        if (!manager.hasPermission(driver.device)) {
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERMISSION).setPackage(packageName), flags)
            manager.requestPermission(driver.device, pi)
            setStatus("Tap OK on the USB permission pop-up.")
            return
        }
        val conn = manager.openDevice(driver.device)
        if (conn == null) { setStatus("Couldn't open the cable. Unplug it, plug it back in and try again."); return }
        try {
            val port = driver.ports[0]
            port.open(conn)
            val chip = driver.javaClass.simpleName.replace("SerialDriver", "")
            val l = UsbLink(port, chip, ::log)
            l.setLines(dtr.isChecked, false)
            link = l; obd = KLineObd(l, ::log); ds2 = Ds2(l, ::log); kwp = BmwKwp(l, ::log)
            setStatus("Cable connected ($chip chip). Ignition on, then Read engine codes or Find modules.")
            log("Connected: $chip, VID %04X PID %04X".format(driver.device.vendorId, driver.device.productId))
        } catch (e: Exception) { setStatus("Cable error: ${e.message}") }
    }

    /** Runs a job on the cable thread with the buttons locked out. */
    private fun job(start: String, block: suspend () -> Unit) {
        if (link == null) { setStatus("Connect the cable first."); return }
        if (busy) return
        busy = true; setStatus(start)
        lifecycleScope.launch {
            try { withContext(io) { block() } } catch (e: Exception) { setStatus("Error: ${e.message}"); log("Error: $e") }
            busy = false
        }
    }

    // ---------- Engine codes ----------
    private fun scan(label: String) = job("$label… waking the engine computer (takes a few seconds)") { doScan() }

    private suspend fun doScan() {
        val o = obd!!
        if (!o.ensure()) {
            setStatus("The engine computer didn't answer. Check ignition is on, try the cable's switch in the other position, or untick DTR and try again.")
            return
        }
        val mil = o.milStatus()
        val stored = o.readDtcs(0x03)
        val pending = o.readDtcs(0x07)
        withContext(kotlinx.coroutines.Dispatchers.Main) {
            results.removeAllViews()
            val light = when { mil == null -> "unknown"; mil.first -> "ON"; else -> "OFF" }
            results.addView(text("Protocol: ${o.protocol}   Check engine light: $light", 14f, DIM))
            addGroup("Stored codes", stored, RED)
            addGroup("Pending codes", pending, YELLOW)
        }
        val total = (stored?.size ?: 0) + (pending?.size ?: 0)
        setStatus(if (total == 0) "No engine fault codes." else "$total engine code${if (total > 1) "s" else ""} found.")
    }

    private fun addGroup(title: String, codes: List<String>?, color: Int) {
        results.addView(text(title, 17f, INK, true).apply { setPadding(0, dp(12), 0, 0) })
        when {
            codes == null -> results.addView(text("No answer to this request.", 14f, DIM))
            codes.isEmpty() -> results.addView(text("None", 14f, DIM))
            else -> codes.forEach { c -> val d = Dtc.describe(c); results.addView(card(d.code, "${d.text}\n${d.system} · ${d.origin}", color)) }
        }
    }

    private fun confirmClear() {
        if (link == null) { setStatus("Connect the cable first."); return }
        AlertDialog.Builder(this)
            .setTitle("Clear engine codes?")
            .setMessage("This wipes stored and pending codes and their freeze-frame data, and resets the readiness monitors. The car may fail an MOT emissions check until it has been driven enough for them to complete. Engine off, ignition on.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear codes") { _, _ ->
                job("Clearing codes…") {
                    val o = obd!!
                    if (!o.ensure()) { setStatus("The engine computer didn't answer."); return@job }
                    if (!o.clear()) { setStatus("The car refused to clear codes. Engine must be off with ignition on."); return@job }
                    log("Codes cleared")
                    Thread.sleep(1500)
                    doScan()
                }
            }.show()
    }

    // ---------- DS2 modules ----------
    private fun findModules() = job("Looking for modules…") {
        val d = ds2!!
        obd?.drop(); kwp?.drop()
        d.open()
        withContext(kotlinx.coroutines.Dispatchers.Main) { modules.removeAllViews() }
        var found = 0
        for ((addr, name) in Ds2.MODULES) {
            setStatus("Asking $name…")
            val r = d.ident(addr)
            if (r != null) found++
            withContext(kotlinx.coroutines.Dispatchers.Main) { modules.addView(moduleRow(addr, name, r)) }
        }
        setStatus(if (found == 0) "No modules answered. Try the cable's switch in the other position, or untick DTR." else "$found module${if (found > 1) "s" else ""} answered.")
    }

    /** N42 engine computer over KWP2000: part numbers, BMW fault codes, clear. */
    private fun readDme() = job("Connecting to the engine computer over KWP2000…") {
        val k = kwp!!
        obd?.drop()
        if (!k.ensure()) {
            setStatus("The engine computer didn't answer over KWP2000. Copy the log and send it to me.")
            return@job
        }
        val id = k.ident()
        val faults = k.readFaults()
        withContext(kotlinx.coroutines.Dispatchers.Main) {
            modules.removeAllViews()
            val body = StringBuilder("Ident: ${id ?: "no answer"}\n")
            when {
                faults == null -> body.append("Fault memory: no answer")
                faults.isEmpty() -> body.append("Fault memory: no faults stored")
                else -> {
                    body.append("${faults.size} BMW fault code${if (faults.size > 1) "s" else ""}:\n")
                    faults.forEach { (code, st) -> body.append("  $code  (status %02X)\n".format(st)) }
                    body.append("These are BMW's own codes. Descriptions come next, once we know your DME version.")
                }
            }
            val box = card("DME (engine) – KWP2000", body.toString(), YELLOW) as LinearLayout
            box.addView(Button(this@MainActivity).apply {
                text = "Clear engine faults"; isAllCaps = false
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("Clear engine faults?")
                        .setMessage("Wipes the engine computer's fault memory and resets readiness monitors. Engine off, ignition on.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Clear") { _, _ -> job("Clearing engine faults…") {
                            val ok = kwp!!.ensure() && kwp!!.clear()
                            setStatus(if (ok) "Engine faults cleared. Tap Engine computer again to rescan." else "Clear failed. Copy the log and send it to me.")
                        } }.show()
                }
            })
            modules.addView(box)
        }
        setStatus("Engine computer read.")
    }

    /** Asks every possible DS2 address to identify itself. Read-only, so it can't change anything. */
    private fun sweepModules() = job("Scanning every address…") {
        val d = ds2!!
        obd?.drop(); kwp?.drop()
        d.open()
        withContext(kotlinx.coroutines.Dispatchers.Main) { modules.removeAllViews() }
        val names = Ds2.MODULES.toMap()
        var found = 0
        for (addr in 0..255) {
            if (addr % 16 == 0) setStatus("Scanning address %02X of FF… %d found".format(addr, found))
            val r = d.ident(addr, 250) ?: continue
            found++
            val name = names[addr] ?: "Unknown module"
            withContext(kotlinx.coroutines.Dispatchers.Main) { modules.addView(moduleRow(addr, name, r)) }
        }
        setStatus("Scan finished: $found module${if (found == 1) "" else "s"} answered.")
    }

    private fun moduleRow(addr: Int, name: String, r: Ds2.Reply?): View {
        val body = when {
            r == null -> "No answer (not fitted, or it uses a different protocol)"
            r.ok -> "Answered. Part number / ident: ${r.text.ifEmpty { r.data.hex() }}"
            else -> "Answered: ${r.statusText}"
        }
        val box = card("%s  (0x%02X)".format(name, addr), body, if (r != null) YELLOW else DIM) as LinearLayout
        if (r != null) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            row.addView(Button(this).apply {
                text = "Faults"; isAllCaps = false
                setOnClickListener { job("Reading $name faults…") {
                    ds2!!.open()
                    val f = ds2!!.readFaults(addr)
                    val msg = when {
                        f == null -> "No answer."
                        !f.ok -> "Module replied: ${f.statusText}"
                        f.data.isEmpty() || f.data[0].u == 0 -> "No faults stored."
                        else -> "Fault memory has data (first byte ${f.data[0].u}, often the number of faults).\nRaw: ${f.data.hex()}\nDecoding these needs this module's own fault table, which I'll add next."
                    }
                    runOnUiThread { AlertDialog.Builder(this@MainActivity).setTitle("$name faults").setMessage(msg).setPositiveButton("OK", null).show() }
                    setStatus("Done.")
                } }
            })
            row.addView(Button(this).apply {
                text = "Clear"; isAllCaps = false
                setOnClickListener {
                    AlertDialog.Builder(this@MainActivity).setTitle("Clear $name faults?")
                        .setMessage("Wipes this module's fault memory. Engine off, ignition on.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Clear") { _, _ -> job("Clearing $name faults…") {
                            ds2!!.open()
                            val c = ds2!!.clearFaults(addr)
                            setStatus(if (c?.ok == true) "$name faults cleared. Tap Faults to rescan." else "Clear failed: ${c?.statusText ?: "no answer"}")
                        } }.show()
                }
            })
            box.addView(row)
        }
        return box
    }
    // ---------- Updates ----------
    private fun checkUpdate(userAsked: Boolean) {
        pending?.let { if (userAsked) { installUpdate(it); return } }
        updateBtn.isEnabled = false
        if (userAsked) updateText.text = "Checking for updates…"
        lifecycleScope.launch {
            val mine = Updater.installedBuild(this@MainActivity)
            val r = try { withContext(kotlinx.coroutines.Dispatchers.IO) { Updater.latest() } } catch (e: Exception) { null }
            updateBtn.isEnabled = true
            when {
                r == null -> if (userAsked) updateText.text = "Build $mine. Couldn't reach GitHub, check the internet connection."
                r.build > mine -> {
                    pending = r
                    updateText.text = "Build $mine. Build ${r.build} is ready: ${r.notes.lineSequence().firstOrNull().orEmpty()}"
                    updateBtn.text = "Update to build ${r.build}"
                    updateBtn.setBackgroundColor(YELLOW); updateBtn.setTextColor(Color.BLACK)
                }
                else -> updateText.text = "Build $mine. You're up to date."
            }
        }
    }

    private fun installUpdate(r: Updater.Release) {
        updateBtn.isEnabled = false
        lifecycleScope.launch {
            try {
                val apk = withContext(kotlinx.coroutines.Dispatchers.IO) {
                    Updater.download(this@MainActivity, r.apkUrl) { pct -> runOnUiThread { updateText.text = "Downloading build ${r.build}… $pct%" } }
                }
                if (Updater.install(this@MainActivity, apk)) updateText.text = "Tap Install on the next screen."
                else updateText.text = "Allow DIYDIAG to install apps, come back, then tap Update again."
            } catch (e: Exception) { updateText.text = "Update failed: ${e.message}" }
            updateBtn.isEnabled = true
        }
    }

    // ---------- Race screen ----------
    private var raceJob: Job? = null
    private var dash: RaceDashView? = null

    private fun openRace(demo: Boolean) {
        if (!demo && link == null) { setStatus("Connect the cable first, or try the demo."); return }
        if (busy || dash != null) return
        val v = RaceDashView(this) { closeRace() }
        dash = v
        addContentView(v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        WindowCompat.getInsetsController(window, v).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        busy = true
        raceJob = lifecycleScope.launch(io) {
            try { if (demo) runDemo(v) else runLive(v) }
            catch (e: Exception) { if (e !is kotlinx.coroutines.CancellationException) { log("Race screen error: $e"); v.message = "Error: ${e.message}" } }
        }
    }

    private fun closeRace() {
        raceJob?.cancel(); raceJob = null
        dash?.let { (it.parent as? ViewGroup)?.removeView(it) }
        dash = null; busy = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (dash != null) closeRace() else super.onBackPressed() }

    private suspend fun runLive(v: RaceDashView) {
        val o = obd!!
        v.message = "Waking the engine computer…"
        if (!o.ensure()) { v.message = "The engine computer didn't answer"; return }
        v.message = "Finding what your car can report…"
        val sup = o.supportedPids()
        log("Supported PIDs: " + sup.sorted().joinToString(" ") { "%02X".format(it) })
        val others = Pids.OTHERS.filter { sup.isEmpty() || it.code in sup }
        v.setPids(others)
        v.message = null
        var i = 0; var fails = 0
        while (coroutineContext.isActive) {
            val rpm = o.readPid(Pids.RPM.code, 2)
            if (rpm != null) { v.update(Pids.RPM, Pids.RPM.f(rpm)); fails = 0 } else fails++
            if (v.shifting) { i++; continue } // clutch in: only read RPM so we catch the blip
            if (i % 2 == 0) o.readPid(Pids.SPEED.code, 1)?.let { v.update(Pids.SPEED, Pids.SPEED.f(it)) }
            if (others.isNotEmpty()) { val p = others[i % others.size]; o.readPid(p.code, p.n)?.let { v.update(p, p.f(it)) } }
            if (fails >= 5) {
                v.message = "Connection lost, reconnecting…"
                o.drop()
                if (o.ensure()) { v.message = null; fails = 0 } else delay(1000)
            }
            i++
        }
    }

    /** Pretend drive so the screen can be tried without the car. */
    private suspend fun runDemo(v: RaceDashView) {
        v.setPids(Pids.OTHERS)
        val ratios = doubleArrayOf(4.23, 2.52, 1.66, 1.22, 1.00)
        var mph = 0.0; var g = 0; var t = 0.0; var phase = 0; var phaseT = 0.0
        var cool = 40.0; var oil = 35.0
        while (coroutineContext.isActive) {
            val dt = 0.033; t += dt; phaseT += dt
            if (phaseT > (if (phase == 0) 9.0 else 4.0)) { phase = (phase + 1) % 3; phaseT = 0.0 }
            val thr = when (phase) { 0 -> 100.0; 1 -> 25.0; else -> 0.0 }
            mph = (mph + when (phase) { 0 -> 9.0 / (g + 1.5); 1 -> 0.2; else -> -5.0 } * dt * 2.2).coerceIn(0.0, 130.0)
            var rpm = mph / (1000 / (ratios[g] * 3.38) * 1.95 * 60 / 1000 * 0.621371) * 1000
            if (rpm > 6300 && g < 4) g++
            if (rpm < 2000 && g > 0) g--
            rpm = (mph / (1000 / (ratios[g] * 3.38) * 1.95 * 60 / 1000 * 0.621371) * 1000).coerceAtLeast(800.0)
            cool += (92 - cool) * 0.004; oil += (102 - oil) * 0.002
            val load = thr * 0.8 + rpm / 6500 * 15
            fun put(code: Int, value: Double) { Pids.OTHERS.firstOrNull { it.code == code }?.let { v.update(it, value) } }
            v.update(Pids.RPM, rpm); v.update(Pids.SPEED, mph)
            put(0x05, cool); put(0x11, thr); put(0x04, load); put(0x0F, 22 - mph * 0.03); put(0x5C, oil)
            put(0x42, 14.1 + sin(t) * 0.05); put(0x0E, 30 - load * 0.2); put(0x10, 3 + rpm / 6500 * load * 1.1)
            put(0x06, sin(t * 3) * 3); put(0x07, 4.7); put(0x14, 0.45 + sin(t * 8) * 0.4); put(0x15, 0.7)
            put(0x0B, 30 + load * 0.7); put(0x46, 8.0); put(0x33, 101.0); put(0x2F, 64.0); put(0x1F, t)
            delay(33)
        }
    }

}
