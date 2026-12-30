package com.diydiag.app

import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext
import kotlin.math.abs
import kotlin.math.sin

class MainActivity : AppCompatActivity() {
    private val io = Executors.newSingleThreadExecutor().asCoroutineDispatcher() // one job on the cable at a time
    internal var link: UsbLink? = null
    internal var obd: KLineObd? = null
    private var ds2: Ds2? = null
    private var kwp: BmwKwp? = null
    private var busy = false
    private var dtrOn = true
    private val logText = StringBuilder()
    private val live = ConcurrentHashMap<Int, Double>()
    private var logging = false
    private var lastLog: File? = null
    private var pending: Updater.Release? = null
    private var tts: android.speech.tts.TextToSpeech? = null
    private var locListener: android.location.LocationListener? = null

    internal fun speak(s: String) {
        if (!Prefs.voice(this)) return
        tts?.speak(s, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "diydiag")
    }

    // UI
    private lateinit var root: FrameLayout
    private lateinit var home: ScrollView
    private lateinit var header: HeaderView
    private lateinit var dot: PulseDot
    private lateinit var connText: TextView
    private lateinit var connBtn: Button
    private lateinit var updateBanner: TextView
    private var page: View? = null
    private var pageStatus: TextView? = null
    private var pageRadar: RadarView? = null

    companion object { const val ACTION_PERMISSION = "com.diydiag.app.USB_PERMISSION" }

    private val permissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == ACTION_PERMISSION) {
                if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) connect()
                else setConn("USB permission refused. Tap Connect and choose OK.")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Pal.BG
        root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        setContentView(root)
        buildHome()
        val f = IntentFilter(ACTION_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(permissionReceiver, f, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(permissionReceiver, f)
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) connect()
        checkUpdate(false)
        tts = android.speech.tts.TextToSpeech(this) { st -> if (st == android.speech.tts.TextToSpeech.SUCCESS) tts?.language = java.util.Locale.UK }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) connect()
    }

    override fun onDestroy() {
        unregisterReceiver(permissionReceiver)
        tts?.shutdown()
        link?.close()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            dash != null -> closeRace()
            page != null -> closePage()
            else -> super.onBackPressed()
        }
    }

    // =====================================================================
    // Building blocks
    // =====================================================================
    internal fun d(v: Number) = dp(v).toInt()

    internal fun text(s: String, size: Float = 16f, color: Int = Pal.INK, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, d(4), 0, d(4))
    }

    internal fun heading(s: String) = text(s, 20f, Pal.INK, true).apply { setPadding(0, d(22), 0, d(4)) }

    internal fun button(label: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 15f; typeface = Typeface.DEFAULT_BOLD
        setTextColor(if (primary) Color.BLACK else Pal.INK)
        background = rounded(context, if (primary) Pal.YELLOW else Pal.PANEL2, if (primary) 0 else Pal.LINE, 12f)
        minHeight = d(52); stateListAnimator = null
        setOnClickListener { onClick() }
        pressable()
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = d(10) }
    }

    internal fun card(title: String, body: String, accent: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(context, Pal.PANEL, Pal.LINE, 14f)
        setPadding(d(16), d(12), d(16), d(14))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = d(10) }
        addView(View(context).apply { background = rounded(context, accent, 0, 3f); layoutParams = LinearLayout.LayoutParams(d(36), d(4)) })
        addView(text(title, 18f, Pal.INK, true).apply { setPadding(0, d(8), 0, 0) })
        if (body.isNotEmpty()) addView(text(body, 14f, Pal.DIM))
    }

    internal fun box(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun setConn(s: String) = runOnUiThread { connText.text = s }
    internal fun setStatus(s: String) = runOnUiThread { pageStatus?.text = s }

    internal fun log(s: String) = runOnUiThread {
        logText.append(s).append('\n')
        if (logText.length > 40000) logText.delete(0, logText.length - 30000)
    }

    internal suspend fun ui(block: () -> Unit) = withContext(Dispatchers.Main) { block() }

    // =====================================================================
    // Home screen
    // =====================================================================
    private fun buildHome() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(d(18), d(16), d(18), d(36)) }
        header = HeaderView(this); col.addView(header)

        updateBanner = text("", 14f, Color.BLACK, true).apply {
            background = rounded(context, Pal.YELLOW, 0, 12f); setPadding(d(14), d(10), d(14), d(10)); visibility = View.GONE
            setOnClickListener { pending?.let { installUpdate(it) } }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = d(8) }
        }
        col.addView(updateBanner)

        // connection card
        val conn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(context, Pal.PANEL, Pal.LINE, 18f)
            setPadding(d(16), d(14), d(16), d(16))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = d(12) }
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        dot = PulseDot(this); row.addView(dot)
        connText = text("Cable not connected. Plug in, ignition to position 2, then tap Connect.", 14f, Pal.DIM).apply { setPadding(d(8), 0, 0, 0) }
        row.addView(connText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        conn.addView(row)
        connBtn = button("Connect cable", true) { connect() }
        conn.addView(connBtn)
        col.addView(conn)

        // tiles
        val tiles = listOf(
            Triple("gauge", "Race screen", "Live data, shift lights, rev match"),
            Triple("codes", "Fault codes", "Read, clear, freeze frame"),
            Triple("pulse", "Health check", "MOT readiness and engine health"),
            Triple("flag", "Performance", "0-60, 30-70, quarter mile"),
            Triple("chip", "BMW modules", "Scan every module on the car"),
            Triple("engine", "Engine computer", "N42 DME over KWP2000"),
            Triple("log", "Data logger", "Record a drive to a spreadsheet"),
            Triple("flag", "Trips", "Your drives, fuel cost and bests"),
            Triple("cog", "Service", "Oil, plugs, filters, brake fluid"),
            Triple("pulse", "Tests", "Idle smoothness, charging, cranking"),
            Triple("cog", "Settings", "Updates, cable, log")
        )
        val cols = if (resources.configuration.screenWidthDp >= 700) 4 else 2
        var line: LinearLayout? = null
        tiles.forEachIndexed { i, (icon, title, sub) ->
            if (i % cols == 0) { line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }; col.addView(line) }
            val t = tile(icon, title, sub) { openTile(title) }
            line!!.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins(d(5), d(10), d(5), 0) })
            t.popIn(120L + i * 55L)
        }
        col.addView(text("Build ${Updater.installedBuild(this)}", 12f, Pal.DIM).apply { setPadding(0, d(20), 0, 0); gravity = Gravity.CENTER })
        home = ScrollView(this).apply { addView(col); isFillViewport = true }
        root.addView(home)
    }

    private fun tile(icon: String, title: String, sub: String, onClick: () -> Unit): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(context, Pal.PANEL, Pal.LINE, 18f)
        setPadding(d(16), d(16), d(16), d(16))
        minimumHeight = d(140)
        addView(IconView(context, icon, if (title == "Race screen") Pal.YELLOW else Pal.CYAN))
        addView(text(title, 17f, Pal.INK, true).apply { setPadding(0, d(10), 0, 0) })
        addView(text(sub, 13f, Pal.DIM))
        isClickable = true
        setOnClickListener { onClick() }
        pressable()
    }

    private fun openTile(title: String) {
        when (title) {
            "Race screen" -> openPage(title) { racePage(it) }
            "Fault codes" -> openPage(title) { codesPage(it) }
            "Health check" -> openPage(title) { healthPage(it) }
            "Performance" -> openPage(title) { perfPage(it) }
            "BMW modules" -> openPage(title) { modulesPage(it) }
            "Engine computer" -> openPage(title) { dmePage(it) }
            "Data logger" -> openPage(title) { loggerPage(it) }
            "Trips" -> openPage(title) { tripsPage(it) }
            "Service" -> openPage(title) { servicePage(it) }
            "Tests" -> openPage(title) { testsPage(it) }
            else -> openPage(title) { settingsPage(it) }
        }
    }

    // =====================================================================
    // Pages (slide in over the home screen)
    // =====================================================================
    internal fun openPage(title: String, build: (LinearLayout) -> Unit) {
        if (page != null) return
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(d(18), d(14), d(18), d(40)) }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(Button(this).apply {
            text = "‹"; textSize = 26f; setTextColor(Pal.INK); background = rounded(context, Pal.PANEL2, Pal.LINE, 12f)
            stateListAnimator = null; setOnClickListener { closePage() }; pressable()
            layoutParams = LinearLayout.LayoutParams(d(52), d(52))
        })
        bar.addView(text(title, 24f, Pal.INK, true).apply { setPadding(d(14), 0, 0, 0) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val radar = RadarView(this).apply { visibility = View.INVISIBLE }
        bar.addView(radar); pageRadar = radar
        col.addView(bar)
        val status = text(if (link == null) "Cable not connected: go back and tap Connect, or try a demo." else "Ready.", 14f, Pal.DIM).apply { setPadding(0, d(12), 0, 0) }
        pageStatus = status; col.addView(status)
        build(col)
        val sv = ScrollView(this).apply { setBackgroundColor(Pal.BG); addView(col); isFillViewport = true }
        root.addView(sv)
        page = sv
        header.paused = true
        sv.translationX = root.width.toFloat().coerceAtLeast(1f)
        sv.animate().translationX(0f).setDuration(280).setInterpolator(DecelerateInterpolator(1.8f)).start()
        home.animate().alpha(0.3f).translationX(-root.width * 0.15f).setDuration(280).start()
    }

    internal fun closePage() {
        val p = page ?: return
        if (busy) { setStatus("Wait for the current job to finish."); return }
        page = null; pageStatus = null; pageRadar = null
        p.animate().translationX(root.width.toFloat()).setDuration(240).withEndAction { root.removeView(p) }.start()
        home.animate().alpha(1f).translationX(0f).setDuration(240).start()
        header.paused = false
    }

    /** Runs a job on the cable thread with the radar spinning. */
    internal fun job(start: String, needCable: Boolean = true, block: suspend () -> Unit) {
        if (needCable && link == null) { setStatus("Connect the cable first (go back and tap Connect)."); return }
        if (busy) return
        busy = true; setStatus(start); pageRadar?.visibility = View.VISIBLE
        lifecycleScope.launch {
            try { withContext(io) { block() } } catch (e: Exception) { setStatus("Error: ${e.message}"); log("Error: $e") }
            busy = false; pageRadar?.visibility = View.INVISIBLE
        }
    }

    // =====================================================================
    // Cable
    // =====================================================================
    private fun connect() {
        if (link != null) { setConn("Connected (${link!!.chip} cable)."); return }
        val manager = getSystemService(USB_SERVICE) as UsbManager
        val driver = UsbSerialProber.getDefaultProber().findAllDrivers(manager).firstOrNull()
        if (driver == null) { setConn("No cable found. Check the USB adapter and that the cable is plugged in."); return }
        if (!manager.hasPermission(driver.device)) {
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERMISSION).setPackage(packageName), flags)
            manager.requestPermission(driver.device, pi)
            setConn("Tap OK on the USB permission pop-up.")
            return
        }
        val conn = manager.openDevice(driver.device)
        if (conn == null) { setConn("Couldn't open the cable. Unplug it, plug it back in and try again."); return }
        try {
            val port = driver.ports[0]
            port.open(conn)
            val chip = driver.javaClass.simpleName.replace("SerialDriver", "")
            val l = UsbLink(port, chip, ::log)
            l.setLines(dtrOn, false)
            link = l; obd = KLineObd(l, ::log); ds2 = Ds2(l, ::log); kwp = BmwKwp(l, ::log)
            dot.on = true
            setConn("Connected ($chip cable). Pick a tool below.")
            connBtn.text = "Connected"; connBtn.background = rounded(this, Pal.PANEL2, Pal.GREEN, 12f); connBtn.setTextColor(Pal.GREEN)
            log("Connected: $chip, VID %04X PID %04X".format(driver.device.vendorId, driver.device.productId))
        } catch (e: Exception) { setConn("Cable error: ${e.message}") }
    }

    // =====================================================================
    // Fault codes
    // =====================================================================
    private fun codesPage(c: LinearLayout) {
        val results = box()
        c.addView(button("Scan engine codes", true) { scanCodes(results) })
        c.addView(button("Clear engine codes") { confirmClear(results) })
        c.addView(button("Rescan") { scanCodes(results) })
        c.addView(results)
    }

    private fun scanCodes(results: LinearLayout) = job("Waking the engine computer (a few seconds)…") {
        val o = obd!!
        if (!o.ensure()) { setStatus("The engine computer didn't answer. Check ignition is on; send me the log from Settings."); return@job }
        setStatus("Reading codes…")
        val st = o.status01()
        val stored = o.readDtcs(0x03)
        val pending = o.readDtcs(0x07)
        // freeze frame for the first stored code
        val ff = LinkedHashMap<String, String>()
        if (!stored.isNullOrEmpty()) {
            setStatus("Reading freeze frame…")
            o.readFreeze(0x02, 2)?.let { ff["Saved for code"] = Dtc.name(it[0], it[1]) }
            o.readFreeze(0x0C, 2)?.let { ff["RPM"] = "%.0f".format((it[0] * 256 + it[1]) / 4.0) }
            o.readFreeze(0x0D, 1)?.let { ff["Speed"] = "%.0f mph".format(it[0] * 0.621371) }
            o.readFreeze(0x05, 1)?.let { ff["Coolant"] = "${it[0] - 40} °C" }
            o.readFreeze(0x04, 1)?.let { ff["Load"] = "%.0f %%".format(it[0] * 100 / 255.0) }
            o.readFreeze(0x06, 1)?.let { ff["Short trim"] = "%+.1f %%".format((it[0] - 128) * 100 / 128.0) }
            o.readFreeze(0x07, 1)?.let { ff["Long trim"] = "%+.1f %%".format((it[0] - 128) * 100 / 128.0) }
        }
        ui {
            results.removeAllViews()
            val mil = st?.let { it[0] and 0x80 != 0 }
            val light = card(
                when (mil) { true -> "Check engine light ON"; false -> "Check engine light off"; else -> "Check engine light: unknown" },
                "Protocol: ${o.protocol}", if (mil == true) Pal.AMBER else Pal.GREEN)
            results.addView(light); light.popIn()
            var k = 1
            fun group(title: String, list: List<String>?, accent: Int) {
                val h = heading(title); results.addView(h); h.popIn(k++ * 60L)
                when {
                    list == null -> results.addView(text("No answer to this request.", 14f, Pal.DIM))
                    list.isEmpty() -> results.addView(text("None", 14f, Pal.DIM))
                    else -> list.forEach { code ->
                        val i = Dtc.describe(code)
                        val v = card(i.code, "${i.text}\n${i.system} · ${i.origin}", accent)
                        results.addView(v); v.popIn(k++ * 60L)
                    }
                }
            }
            group("Stored codes", stored, Pal.RED)
            group("Pending codes", pending, Pal.AMBER)
            if (ff.isNotEmpty()) {
                val v = card("Freeze frame", ff.entries.joinToString("\n") { "${it.key}: ${it.value}" }, Pal.CYAN)
                results.addView(heading("When the fault happened")); results.addView(v); v.popIn(k * 60L)
            }
        }
        val total = (stored?.size ?: 0) + (pending?.size ?: 0)
        setStatus(if (total == 0) "No engine fault codes." else "$total engine code${if (total > 1) "s" else ""} found.")
    }

    private fun confirmClear(results: LinearLayout) {
        if (link == null) { setStatus("Connect the cable first."); return }
        AlertDialog.Builder(this)
            .setTitle("Clear engine codes?")
            .setMessage("This wipes stored and pending codes and their freeze frames, and resets the readiness monitors. The car may fail an MOT emissions check until it has been driven enough for them to complete. Engine off, ignition on.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear codes") { _, _ ->
                job("Clearing codes…") {
                    val o = obd!!
                    if (!o.ensure()) { setStatus("The engine computer didn't answer."); return@job }
                    if (!o.clear()) { setStatus("The car refused. Engine must be off with ignition on."); return@job }
                    log("Codes cleared")
                    setStatus("Codes cleared. Tap Rescan to check.")
                }
            }.show()
    }

    // =====================================================================
    // Health check
    // =====================================================================
    private fun healthPage(c: LinearLayout) {
        c.addView(text("Checks fault codes, the emissions self-tests the MOT looks at, temperatures, charging and fuel trims.", 14f, Pal.DIM))
        val results = box()
        c.addView(button("Run health check", true) { runHealth(results) })
        c.addView(results)
    }

    private data class Check(val name: String, val value: String, val color: Int, val note: String)

    private fun runHealth(results: LinearLayout) = job("Running health check…") {
        val o = obd!!
        if (!o.ensure()) { setStatus("The engine computer didn't answer."); return@job }
        val checks = ArrayList<Check>()
        val st = o.status01()
        if (st != null) {
            val mil = st[0] and 0x80 != 0
            checks.add(Check("Check engine light", if (mil) "ON" else "Off", if (mil) Pal.RED else Pal.GREEN, if (mil) "There's a confirmed fault. See Fault codes." else ""))
            val mons = Health.monitors(st).filter { it.supported }
            val todo = mons.filter { !it.complete }
            checks.add(Check("MOT readiness", if (todo.isEmpty()) "All ${mons.size} ready" else "${todo.size} of ${mons.size} not ready",
                if (todo.isEmpty()) Pal.GREEN else Pal.AMBER,
                if (todo.isEmpty()) "Emissions self-tests have all finished." else "Not finished: ${todo.joinToString { it.name }}. Usually means codes were cleared recently or the battery was disconnected. A few days of mixed driving finishes them."))
        }
        val stored = o.readDtcs(0x03)
        val pending = o.readDtcs(0x07)
        val nCodes = (stored?.size ?: 0) + (pending?.size ?: 0)
        checks.add(Check("Fault codes", if (nCodes == 0) "None" else "$nCodes", if (nCodes == 0) Pal.GREEN else Pal.AMBER,
            (stored.orEmpty() + pending.orEmpty()).joinToString { it }))
        o.readPid(0x05, 1)?.let {
            val t = it[0] - 40
            checks.add(when {
                t > 110 -> Check("Coolant", "$t °C", Pal.RED, "Running hot. Check coolant level, fan and water pump.")
                t < 70 -> Check("Coolant", "$t °C", Pal.AMBER, "Not warmed up yet. If it stays low after driving, the thermostat may be stuck open.")
                else -> Check("Coolant", "$t °C", Pal.GREEN, "Normal operating temperature.")
            })
        }
        o.readPid(0x42, 2)?.let {
            val v = (it[0] * 256 + it[1]) / 1000.0
            checks.add(when {
                v >= 13.4 && v <= 14.9 -> Check("Charging", "%.1f V".format(v), Pal.GREEN, "Alternator is charging normally.")
                v > 14.9 -> Check("Charging", "%.1f V".format(v), Pal.RED, "Too high. The alternator's regulator may be faulty.")
                v >= 12.2 -> Check("Battery", "%.1f V".format(v), Pal.GREEN, "Engine off reading. Start the engine to test charging.")
                else -> Check("Battery", "%.1f V".format(v), Pal.RED, "Low. The battery may need charging or replacing.")
            })
        }
        o.readPid(0x07, 1)?.let {
            val t = (it[0] - 128) * 100 / 128.0
            checks.add(when {
                abs(t) <= 10 -> Check("Long-term fuel trim", "%+.1f %%".format(t), Pal.GREEN, "Fuelling is within normal range.")
                t > 10 -> Check("Long-term fuel trim", "%+.1f %%".format(t), if (t > 20) Pal.RED else Pal.AMBER, "Running lean. On an N42, check for vacuum leaks (crankcase vent valve, intake boots) and a dirty air flow sensor.")
                else -> Check("Long-term fuel trim", "%+.1f %%".format(t), if (t < -20) Pal.RED else Pal.AMBER, "Running rich. Check for leaking injectors or a sticking thermostat.")
            })
        }
        o.readPid(0x0F, 1)?.let { val t = it[0] - 40; checks.add(Check("Intake air", "$t °C", if (t > 60) Pal.AMBER else Pal.GREEN, "")) }
        ui {
            results.removeAllViews()
            checks.forEachIndexed { i, ch ->
                val v = card("${ch.name}:  ${ch.value}", ch.note, ch.color)
                results.addView(v); v.popIn(i * 140L)
            }
            val report = checks.joinToString("\n") { "${it.name}: ${it.value}${if (it.note.isNotEmpty()) " (${it.note})" else ""}" }
            results.addView(button("Copy report") {
                (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Health check", report))
                setStatus("Report copied.")
            })
        }
        val bad = checks.count { it.color == Pal.RED }; val warn = checks.count { it.color == Pal.AMBER }
        setStatus(when { bad > 0 -> "$bad problem${if (bad > 1) "s" else ""} found."; warn > 0 -> "Mostly healthy, $warn thing${if (warn > 1) "s" else ""} to keep an eye on."; else -> "All healthy." })
    }

    // =====================================================================
    // Performance timer
    // =====================================================================
    private fun perfPage(c: LinearLayout) {
        c.addView(text("Start from a standstill. Timing begins the moment the car moves. Only use this somewhere safe and legal, like a track day.", 14f, Pal.DIM))
        val lights = TreeLights(this); c.addView(lights)
        val big = text("0", 64f, Pal.YELLOW, true).apply { gravity = Gravity.CENTER; typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }
        val sub = text("mph", 14f, Pal.DIM).apply { gravity = Gravity.CENTER }
        c.addView(big); c.addView(sub)
        val res = box()
        c.addView(button("Start run (live)", true) { runPerf(false, lights, big, sub, res) })
        c.addView(button("Demo run (no car needed)") { runPerf(true, lights, big, sub, res) })
        c.addView(res)
        c.addView(text("Your car's K-line reports speed about 6 times a second, so times are good estimates rather than exact.", 12f, Pal.DIM))
    }

    private fun runPerf(demo: Boolean, lights: TreeLights, big: TextView, sub: TextView, res: LinearLayout) = job("Get ready…", needCable = !demo) {
        val o = obd
        if (!demo && !o!!.ensure()) { setStatus("The engine computer didn't answer."); return@job }
        ui { res.removeAllViews() }
        for (s in 1..4) { ui { lights.stage = s }; delay(if (s < 4) 600 else 0) }
        setStatus("GO! Timing starts when the car moves.")
        var started = 0L; var lastT = 0L; var lastV = 0.0; var dist = 0.0
        var t30: Double? = null; var t60: Double? = null; var t3070a: Double? = null; var t3070: Double? = null; var tq: Double? = null; var vq = 0.0
        var peak = 0.0
        val waitUntil = System.currentTimeMillis() + 30000
        var sim = 0.0
        while (coroutineContext.isActive) {
            val now = System.currentTimeMillis()
            val mph: Double = if (demo) {
                if (started == 0L && now - waitUntil + 30000 < 800) 0.0 else { sim += 0.045 * (1 - sim / 140) * 3.2 ; sim * 1.0 }
            } else o!!.readPid(0x0D, 1)?.let { it[0] * 0.621371 } ?: continue
            if (demo) delay(50)
            if (started == 0L) {
                if (mph > 0.5) { started = now; lastT = now; lastV = 0.0 }
                else if (now > waitUntil) { setStatus("No movement detected. Tap Start to try again."); break }
                else continue
            }
            val t = (now - started) / 1000.0
            val dt = (now - lastT) / 1000.0
            dist += (lastV + mph) / 2 * 0.44704 * dt
            fun cross(target: Double) = (lastT - started) / 1000.0 + (target - lastV) / (mph - lastV).coerceAtLeast(0.01) * dt
            if (t30 == null && mph >= 30 && lastV < 30) t30 = cross(30.0)
            if (t60 == null && mph >= 60 && lastV < 60) t60 = cross(60.0)
            if (t3070a == null && mph >= 30 && lastV < 30) t3070a = cross(30.0)
            if (t3070 == null && t3070a != null && mph >= 70 && lastV < 70) t3070 = cross(70.0) - t3070a!!
            if (tq == null && dist >= 402.3) { tq = t; vq = mph }
            peak = maxOf(peak, mph)
            lastT = now; lastV = mph
            val shown = mph
            ui { big.text = "%.0f".format(shown); sub.text = "mph · %.1f s · %.0f m".format(t, dist) }
            if (tq != null || t > 40 || (t > 3 && mph < 1)) break
        }
        ui {
            lights.stage = 0
            res.removeAllViews()
            val rows = listOf(
                "0-30 mph" to (t30?.let { "%.2f s".format(it) } ?: "--"),
                "0-60 mph" to (t60?.let { "%.2f s".format(it) } ?: "--"),
                "30-70 mph" to (t3070?.let { "%.2f s".format(it) } ?: "--"),
                "Quarter mile" to (tq?.let { "%.2f s at %.0f mph".format(it, vq) } ?: "--"),
                "Top speed in run" to "%.0f mph".format(peak))
            rows.forEachIndexed { i, (k, v) -> val cd = card(v, k, if (i == 1) Pal.YELLOW else Pal.CYAN); res.addView(cd); cd.popIn(i * 120L) }
        }
        if (started != 0L) setStatus(if (demo) "Demo run finished." else "Run finished.")
    }

    // =====================================================================
    // BMW modules (DS2)
    // =====================================================================
    private fun modulesPage(c: LinearLayout) {
        val list = box()
        c.addView(button("Find common modules", true) { findModules(list) })
        c.addView(button("Scan every address (read-only, about 1 minute)") { sweepModules(list) })
        c.addView(list)
    }

    private fun findModules(list: LinearLayout) = job("Looking for modules…") {
        val dd = ds2!!
        obd?.drop(); kwp?.drop()
        dd.open()
        ui { list.removeAllViews() }
        var found = 0; var i = 0
        for ((addr, name) in Ds2.MODULES) {
            setStatus("Asking $name…")
            val r = dd.ident(addr)
            if (r != null) found++
            val delayMs = i++ * 40L
            ui { val v = moduleRow(addr, name, r); list.addView(v); v.popIn(delayMs) }
        }
        setStatus(if (found == 0) "No modules answered. Try untick DTR in Settings, or flip the cable's switch, then send me the log." else "$found module${if (found > 1) "s" else ""} answered.")
    }

    private fun sweepModules(list: LinearLayout) = job("Scanning every address…") {
        val dd = ds2!!
        obd?.drop(); kwp?.drop()
        dd.open()
        ui { list.removeAllViews() }
        val names = Ds2.MODULES.toMap()
        var found = 0
        for (addr in 0..255) {
            if (addr % 8 == 0) setStatus("Scanning address %02X of FF… %d found".format(addr, found))
            val r = dd.ident(addr, 250) ?: continue
            found++
            ui { val v = moduleRow(addr, names[addr] ?: "Unknown module", r); list.addView(v); v.popIn() }
        }
        setStatus("Scan finished: $found module${if (found == 1) "" else "s"} answered.")
    }

    private fun moduleRow(addr: Int, name: String, r: Ds2.Reply?): View {
        val body = when {
            r == null -> "No answer (not fitted, or it uses a different protocol)"
            r.ok -> "Part number / ident: ${r.text.ifEmpty { r.data.hex() }}"
            else -> "Answered: ${r.statusText}"
        }
        val cd = card("%s  ·  0x%02X".format(name, addr), body, if (r != null) Pal.GREEN else Pal.LINE)
        if (r != null) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun small(label: String, click: () -> Unit) = Button(this).apply {
                text = label; isAllCaps = false; setTextColor(Pal.INK); background = rounded(context, Pal.PANEL2, Pal.LINE, 10f)
                stateListAnimator = null; setOnClickListener { click() }; pressable()
                layoutParams = LinearLayout.LayoutParams(0, d(44), 1f).apply { setMargins(0, d(8), d(8), 0) }
            }
            row.addView(small("Faults") {
                job("Reading $name faults…") {
                    ds2!!.open()
                    val f = ds2!!.readFaults(addr)
                    val msg = when {
                        f == null -> "No answer."
                        !f.ok -> "Module replied: ${f.statusText}"
                        f.data.isEmpty() || f.data[0].u == 0 -> "No faults stored."
                        else -> "Fault memory has data (first byte ${f.data[0].u}, often the number of faults).\nRaw: ${f.data.hex()}\nDecoding needs this module's fault table."
                    }
                    ui { AlertDialog.Builder(this).setTitle("$name faults").setMessage(msg).setPositiveButton("OK", null).show() }
                    setStatus("Done.")
                }
            })
            row.addView(small("Clear") {
                AlertDialog.Builder(this).setTitle("Clear $name faults?")
                    .setMessage("Wipes this module's fault memory. Engine off, ignition on.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Clear") { _, _ -> job("Clearing $name faults…") {
                        ds2!!.open()
                        val cl = ds2!!.clearFaults(addr)
                        setStatus(if (cl?.ok == true) "$name faults cleared." else "Clear failed: ${cl?.statusText ?: "no answer"}")
                    } }.show()
            })
            cd.addView(row)
        }
        return cd
    }

    // =====================================================================
    // Engine computer (KWP2000)
    // =====================================================================
    private fun dmePage(c: LinearLayout) {
        c.addView(text("Talks to your N42's engine computer directly over KWP2000 for BMW's own fault codes. Experimental.", 14f, Pal.DIM))
        val out = box()
        c.addView(button("Read engine computer", true) { readDme(out) })
        c.addView(button("Clear engine computer faults") {
            AlertDialog.Builder(this).setTitle("Clear engine faults?")
                .setMessage("Wipes the engine computer's fault memory and resets readiness monitors. Engine off, ignition on.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ -> job("Clearing engine faults…") {
                    val ok = kwp!!.ensure() && kwp!!.clear()
                    setStatus(if (ok) "Engine faults cleared. Read again to check." else "Clear failed. Send me the log from Settings.")
                } }.show()
        })
        c.addView(out)
    }

    private fun readDme(out: LinearLayout) = job("Connecting over KWP2000…") {
        val k = kwp!!
        obd?.drop()
        if (!k.ensure()) { setStatus("No answer over KWP2000. Send me the log from Settings."); return@job }
        val id = k.ident()
        val faults = k.readFaults()
        ui {
            out.removeAllViews()
            val a = card("Engine computer", "Ident: ${id ?: "no answer"}", Pal.CYAN); out.addView(a); a.popIn()
            val body = when {
                faults == null -> "No answer to the fault request."
                faults.isEmpty() -> "No faults stored."
                else -> faults.joinToString("\n") { (code, st) -> "$code  (status %02X)".format(st) } + "\n\nBMW's own codes. Descriptions come once we know your DME version."
            }
            val b = card(if (faults.isNullOrEmpty()) "Fault memory" else "${faults.size} fault code${if (faults.size > 1) "s" else ""}", body,
                if (faults.isNullOrEmpty()) Pal.GREEN else Pal.AMBER)
            out.addView(b); b.popIn(120)
        }
        setStatus("Engine computer read.")
    }

    // =====================================================================
    // Data logger
    // =====================================================================
    private fun loggerPage(c: LinearLayout) {
        c.addView(text("Turn logging on, then open the race screen and drive. Every reading is saved to a spreadsheet file (CSV) you can share or open in Google Sheets.", 14f, Pal.DIM))
        val sw = CheckBox(this).apply {
            text = "Record the next live race screen session"; setTextColor(Pal.INK); isChecked = logging; textSize = 16f
            setOnCheckedChangeListener { _, on -> logging = on }
        }
        c.addView(sw)
        c.addView(button("Open race screen", true) { closePage(); openRace(false) })
        val info = text(lastLog?.let { "Last log: ${it.name} (${it.length() / 1024} KB)" } ?: "No logs yet.", 14f, Pal.DIM)
        c.addView(info)
        c.addView(button("Share last log") { shareLog() })
    }

    private fun shareLog() {
        val f = lastLog ?: run { setStatus("No log recorded yet."); return }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/csv").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share drive log"))
    }

    // =====================================================================
    // Settings
    // =====================================================================
    internal fun settingsPage(c: LinearLayout) {
        carSettings(c)
        val upText = text("Build ${Updater.installedBuild(this)}", 15f, Pal.INK)
        c.addView(heading("Updates")); c.addView(upText)
        c.addView(button(pending?.let { "Update to build ${it.build}" } ?: "Check for updates", pending != null) {
            pending?.let { installUpdate(it) } ?: checkUpdate(true)
        })
        c.addView(heading("Cable"))
        c.addView(CheckBox(this).apply {
            text = "Power cable K-line with DTR (untick if modules don't answer)"; setTextColor(Pal.INK); isChecked = dtrOn
            setOnCheckedChangeListener { _, on -> dtrOn = on; link?.setLines(on, false) }
        })
        c.addView(heading("Log"))
        c.addView(text("Every byte sent to and from the car. Copy it and paste it to Claude if something doesn't work.", 14f, Pal.DIM))
        c.addView(button("Copy log", true) {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("DIYDIAG log", logText))
            setStatus("Log copied.")
        })
        c.addView(TextView(this).apply {
            text = logText.takeLast(6000); typeface = Typeface.MONOSPACE; textSize = 11f; setTextColor(Pal.CYAN)
            background = rounded(context, Color.parseColor("#05070A"), Pal.LINE, 12f); setPadding(d(10), d(10), d(10), d(10)); setTextIsSelectable(true)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = d(10) }
        })
    }

    // =====================================================================
    // Updates
    // =====================================================================
    private fun checkUpdate(userAsked: Boolean) {
        if (userAsked) setStatus("Checking for updates…")
        lifecycleScope.launch {
            val mine = Updater.installedBuild(this@MainActivity)
            val r = try { withContext(Dispatchers.IO) { Updater.latest() } } catch (e: Exception) { null }
            when {
                r == null -> if (userAsked) setStatus("Couldn't reach GitHub. Check the internet connection.")
                r.build > mine -> {
                    pending = r
                    updateBanner.text = "Build ${r.build} is ready. Tap to update."
                    updateBanner.visibility = View.VISIBLE; updateBanner.popIn()
                    if (userAsked) setStatus("Build ${r.build} is ready. Tap the yellow bar on the home screen.")
                }
                else -> if (userAsked) setStatus("You're up to date (build $mine).")
            }
        }
    }

    private fun installUpdate(r: Updater.Release) {
        lifecycleScope.launch {
            try {
                val apk = withContext(Dispatchers.IO) {
                    Updater.download(this@MainActivity, r.apkUrl) { pct -> runOnUiThread { updateBanner.text = "Downloading build ${r.build}… $pct%" } }
                }
                updateBanner.text = if (Updater.install(this@MainActivity, apk)) "Installing… tap Install or Update if asked." else "Allow DIYDIAG to install apps, come back, then tap here again."
            } catch (e: Exception) { updateBanner.text = "Update failed: ${e.message}. Tap to retry." }
        }
    }

    // =====================================================================
    // Race screen
    // =====================================================================
    private fun racePage(c: LinearLayout) {
        c.addView(text("Full-screen race dash: shift lights, gear, rev-match after downshifts, every sensor your car reports, 0-60 timer and peaks.", 14f, Pal.DIM))
        c.addView(button("Start race screen (live)", true) { closePage(); openRace(false) })
        c.addView(button("Demo (no car needed)") { closePage(); openRace(true) })
    }

    private var raceJob: Job? = null
    private var dash: RaceDashView? = null
    private var logger: DataLogger? = null

    private fun openRace(demo: Boolean) {
        if (!demo && link == null) { setConn("Connect the cable first, or try the demo."); return }
        if (busy || dash != null) return
        val v = RaceDashView(this, Prefs.active(this), { msg -> runOnUiThread { speak(msg) } }) { closeRace() }
        dash = v
        root.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        v.alpha = 0f; v.animate().alpha(1f).setDuration(300).start()
        header.paused = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        WindowCompat.getInsetsController(window, v).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        startGps(v)
        busy = true
        raceJob = lifecycleScope.launch(io) {
            try { if (demo) runDemo(v) else runLive(v) }
            catch (e: Exception) { if (e !is kotlinx.coroutines.CancellationException) { log("Race screen error: $e"); v.message = "Error: ${e.message}" } }
        }
    }

    private fun startGps(v: RaceDashView) {
        val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION), 7); return
        }
        val l = android.location.LocationListener { loc -> v.onLocation(loc.latitude, loc.longitude, loc.accuracy, loc.speed, System.currentTimeMillis()) }
        locListener = l
        try { lm.requestLocationUpdates(android.location.LocationManager.GPS_PROVIDER, 0L, 0f, l) } catch (e: Exception) { log("GPS: ${e.message}") }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == 7 && res.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) dash?.let { startGps(it) }
    }

    private fun closeRace() {
        locListener?.let { (getSystemService(LOCATION_SERVICE) as android.location.LocationManager).removeUpdates(it) }; locListener = null
        val summary = dash?.trip()
        raceJob?.cancel(); raceJob = null
        logger?.let { lastLog = it.file; it.close() }; logger = null
        dash?.let { root.removeView(it) }
        dash = null; busy = false
        header.paused = page != null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        if (summary != null && (summary.optDouble("miles") > 0.2 || summary.optDouble("mins") > 2)) {
            Prefs.addTrip(this, summary)
            if (page == null) openPage("Trip summary") { tripSummary(it, summary) }
        }
    }

    private fun startLogger(cols: List<Pid>) {
        if (!logging) return
        val dir = File(getExternalFilesDir(null), "logs").apply { mkdirs() }
        val name = "drive-" + java.text.SimpleDateFormat("yyyy-MM-dd-HHmm", java.util.Locale.UK).format(java.util.Date()) + ".csv"
        logger = DataLogger(File(dir, name)).also { it.header(listOf(Pids.RPM, Pids.SPEED) + cols) }
    }

    private fun push(v: RaceDashView, p: Pid, value: Double) { v.update(p, value); live[p.code] = value }

    private suspend fun runLive(v: RaceDashView) {
        val o = obd!!
        v.message = "Waking the engine computer…"
        if (!o.ensure()) { v.message = "The engine computer didn't answer"; return }
        v.message = "Finding what your car can report…"
        val sup = o.supportedPids()
        log("Supported PIDs: " + sup.sorted().joinToString(" ") { "%02X".format(it) })
        val others = Pids.OTHERS.filter { sup.isEmpty() || it.code in sup }
        v.setPids(others)
        startLogger(others)
        v.message = null
        // Turbo cars: read manifold pressure every loop so the boost reading keeps up
        val mapPid = Pids.OTHERS.first { it.code == 0x0B }
        val fastBoost = 0x0B in sup
        val rotate = if (fastBoost) others.filter { it.code != 0x0B } else others
        var i = 0; var fails = 0; var lastRow = 0L
        while (coroutineContext.isActive) {
            val rpm = o.readPid(Pids.RPM.code, 2)
            if (rpm != null) { push(v, Pids.RPM, Pids.RPM.f(rpm)); fails = 0 } else fails++
            if (!v.shifting) {
                if (i % 2 == 0) o.readPid(Pids.SPEED.code, 1)?.let { push(v, Pids.SPEED, Pids.SPEED.f(it)) }
                if (fastBoost) o.readPid(0x0B, 1)?.let { push(v, mapPid, mapPid.f(it)) }
                if (rotate.isNotEmpty()) { val p = rotate[i % rotate.size]; o.readPid(p.code, p.n)?.let { push(v, p, p.f(it)) } }
            }
            val now = System.currentTimeMillis()
            if (logger != null && now - lastRow >= 250) { logger?.row(live); lastRow = now }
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
        startLogger(Pids.OTHERS)
        val prof = Prefs.active(this)
        val ratios = prof.gears
        val turbo = prof.name.contains("WRX") || prof.name.contains("STI") || prof.name.contains("turbo", true)
        val top = ratios.size - 1
        var mph = 0.0; var g = 0; var t = 0.0; var phase = 0; var phaseT = 0.0
        var cool = 40.0; var oil = 35.0; var lastRow = 0L
        fun perK(gear: Int) = 1000 / (ratios[gear] * prof.finalDrive) * prof.tyreCirc * 60 / 1000 * 0.621371
        while (coroutineContext.isActive) {
            val dt = 0.033; t += dt; phaseT += dt
            if (phaseT > (if (phase == 0) 9.0 else 4.0)) { phase = (phase + 1) % 3; phaseT = 0.0 }
            val thr = when (phase) { 0 -> 100.0; 1 -> 25.0; else -> 0.0 }
            mph = (mph + when (phase) { 0 -> 9.0 / (g + 1.5); 1 -> 0.2; else -> -5.0 } * dt * 2.2).coerceIn(0.0, 130.0)
            if (mph / perK(g) * 1000 > prof.shiftRpm + 100 && g < top) g++
            if (mph / perK(g) * 1000 < 2000 && g > 0) g--
            val rpm = (mph / perK(g) * 1000).coerceAtLeast(800.0)
            cool += (92 - cool) * 0.004; oil += (102 - oil) * 0.002
            val load = thr * 0.8 + rpm / 6500 * 15
            fun put(code: Int, value: Double) { Pids.OTHERS.firstOrNull { it.code == code }?.let { push(v, it, value) } }
            push(v, Pids.SPEED, mph); push(v, Pids.RPM, rpm)
            put(0x05, cool); put(0x11, thr); put(0x04, load); put(0x0F, 22 - mph * 0.03); put(0x5C, oil)
            put(0x42, 14.1 + sin(t) * 0.05); put(0x0E, 30 - load * 0.2); put(0x10, 3 + rpm / 6500 * load * 1.1)
            put(0x06, sin(t * 3) * 3); put(0x07, 4.7); put(0x14, 0.45 + sin(t * 8) * 0.4); put(0x15, 0.7)
            put(0x0B, if (turbo) (if (thr > 80 && rpm > 3000) 100 + load * 1.25 else 35 + load * 0.6) else 30 + load * 0.7); put(0x46, 8.0); put(0x33, 101.0); put(0x2F, 64.0); put(0x1F, t)
            val now = System.currentTimeMillis()
            if (logger != null && now - lastRow >= 250) { logger?.row(live); lastRow = now }
            delay(33)
        }
    }
}
