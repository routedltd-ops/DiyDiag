package com.diydiag.app

import com.hoho.android.usbserial.driver.UsbSerialPort

/**
 * Standard OBD (EOBD) over K-line: ISO 9141-2 and ISO 14230-4 (KWP2000).
 * This is how a 2003 E46 engine computer answers generic code requests.
 * Wake-up: 5-baud init first, fast init as a fallback.
 */
class KLineObd(private val u: UsbLink, private val log: (String) -> Unit) {
    private var kwp = false
    private var alive = false
    private var last = 0L
    var protocol = "Not connected"; private set

    /** Reuse a live session (ECUs drop it after 5 s of silence) or wake the ECU again. */
    fun ensure(): Boolean {
        if (alive && System.currentTimeMillis() - last < 4000) return true
        return init()
    }

    fun drop() { alive = false }

    fun init(): Boolean {
        alive = false
        u.config(10400, UsbSerialPort.PARITY_NONE)
        if (slowInit()) { alive = true; last = System.currentTimeMillis(); return true }
        log("5-baud wake-up got no answer, trying fast init")
        Thread.sleep(3000)
        if (fastInit()) { alive = true; last = System.currentTimeMillis(); return true }
        protocol = "No answer"
        return false
    }

    // 5-baud init: send address 0x33 one bit every 200 ms by holding the line low/high.
    private fun slowInit(): Boolean {
        try { u.breakOn(false) } catch (e: Exception) { log("This cable can't drive the line directly: ${e.message}"); return false }
        Thread.sleep(2600) // make sure any old session has ended
        val addr = 0x33
        val bits = listOf(0) + (0..7).map { (addr shr it) and 1 } + listOf(1)
        for (b in bits) { u.breakOn(b == 0); Thread.sleep(200) }
        u.breakOn(false)
        // Junk bytes from the line being held low arrive first; wait for the 0x55 sync byte.
        val end = System.currentTimeMillis() + 700
        var sync = false
        while (System.currentTimeMillis() < end) {
            val b = u.read(1, 300, 300)
            if (b.isEmpty()) continue
            if (b[0].u == 0x55) { sync = true; break }
        }
        if (!sync) { log("No sync byte"); return false }
        val kb = u.read(2, 100, 40)
        if (kb.size < 2) { log("No key bytes"); return false }
        log("Key bytes ${kb.hex()}")
        Thread.sleep(30)
        u.send(byteArrayOf((kb[1].u xor 0xFF).toByte()))
        val ack = u.read(1, 300, 100)
        if (ack.isEmpty() || ack[0].u != 0xCC) { log("No address confirmation (got ${ack.hex()})"); return false }
        kwp = kb[1].u == 0x8F
        protocol = if (kwp) "ISO 14230-4 KWP2000 (5-baud)" else "ISO 9141-2"
        return true
    }

    // Fast init: 25 ms low, 25 ms high, then a StartCommunication request.
    private fun fastInit(): Boolean {
        return try {
            u.breakOn(true); Thread.sleep(25); u.breakOn(false); Thread.sleep(25)
            kwp = true
            val r = request(byteArrayOf(0x81.toByte()))
            val ok = r?.any { it.isNotEmpty() && it[0].u == 0xC1 } == true
            if (ok) protocol = "ISO 14230-4 KWP2000 (fast init)"
            ok
        } catch (e: Exception) { log("Fast init failed: ${e.message}"); false }
    }

    private fun frame(data: ByteArray): ByteArray {
        val head = if (kwp) byteArrayOf((0xC0 or data.size).toByte(), 0x33, 0xF1.toByte())
                   else byteArrayOf(0x68, 0x6A, 0xF1.toByte())
        val body = head + data
        return body + byteArrayOf(body.fold(0) { a, b -> a + b.u }.toByte())
    }

    /** Sends one request, returns the data part of every reply (service byte first), or null. */
    fun request(data: ByteArray): List<ByteArray>? {
        u.send(frame(data))
        val raw = u.read(512, 1000, 80)
        log(if (raw.isEmpty()) "RX (none)" else "RX ${raw.hex()}")
        val frames = if (kwp) parseKwp(raw) else parseIso(raw)
        if (frames.isEmpty()) return null
        last = System.currentTimeMillis()
        return frames
    }

    private fun sumOk(raw: ByteArray, from: Int, len: Int): Boolean {
        var s = 0
        for (i in from until from + len - 1) s += raw[i].u
        return (s and 0xFF) == raw[from + len - 1].u
    }

    private fun parseIso(raw: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>(); var i = 0
        while (i + 4 < raw.size) {
            if (raw[i].u == 0x48 && raw[i + 1].u == 0x6B) {
                var k = 5; var found = false
                while (k <= 12 && i + k <= raw.size) { if (sumOk(raw, i, k)) { found = true; break }; k++ }
                if (found) { out.add(raw.copyOfRange(i + 3, i + k - 1)); i += k; continue }
            }
            i++
        }
        return out
    }

    private fun parseKwp(raw: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>(); var i = 0
        while (i + 3 < raw.size) {
            val fmt = raw[i].u
            val n = fmt and 0x3F
            if (fmt and 0x80 != 0 && n > 0 && i + 4 + n <= raw.size && sumOk(raw, i, 4 + n)) {
                out.add(raw.copyOfRange(i + 3, i + 3 + n)); i += 4 + n
            } else i++
        }
        return out
    }

    /** mode 0x03 stored, 0x07 pending. Null means no answer. */
    fun readDtcs(mode: Int): List<String>? {
        val frames = request(byteArrayOf(mode.toByte())) ?: return null
        val found = LinkedHashSet<String>()
        for (f in frames) {
            if (f.isEmpty() || f[0].u != 0x40 + mode) continue
            var i = 1
            while (i + 1 < f.size) {
                val a = f[i].u; val b = f[i + 1].u
                if (a != 0 || b != 0) found.add(Dtc.name(a, b))
                i += 2
            }
        }
        return found.toList()
    }

    /** Check-engine light on/off and the number of codes, from service 01 PID 01. */
    fun milStatus(): Pair<Boolean, Int>? {
        val f = request(byteArrayOf(0x01, 0x01))?.firstOrNull { it.size >= 3 && it[0].u == 0x41 && it[1].u == 0x01 } ?: return null
        return Pair(f[2].u and 0x80 != 0, f[2].u and 0x7F)
    }

    /**
     * Fast single live-data read. We know exactly how long the reply is, so we stop
     * reading the moment it's complete instead of waiting for the line to go quiet.
     * Returns the n data bytes, or null.
     */
    fun readPid(pid: Int, n: Int): IntArray? {
        u.send(frame(byteArrayOf(0x01, pid.toByte())))
        val want = 3 + 2 + n + 1
        val raw = u.read(want, 300, 60)
        Thread.sleep(55) // minimum gap the ECU needs before the next request
        if (raw.size < want) return null
        if (!sumOk(raw, 0, want) || raw[3].u != 0x41 || raw[4].u != pid) { u.purge(); return null }
        last = System.currentTimeMillis()
        return IntArray(n) { raw[5 + it].u }
    }

    /** Which live-data PIDs this car supports (reads the 00/20/40 bitmasks). Empty if it won't say. */
    fun supportedPids(): Set<Int> {
        val out = HashSet<Int>()
        var base = 0
        while (base <= 0x40) {
            val r = readPid(base, 4) ?: break
            for (i in 0 until 32) if (r[i / 8] and (0x80 shr (i % 8)) != 0) out.add(base + i + 1)
            if (base + 0x20 !in out) break
            base += 0x20
        }
        return out
    }

    /** Service 01 PID 01: [A, B, C, D] = check-engine light + code count, and readiness monitors. */
    fun status01(): IntArray? {
        val f = request(byteArrayOf(0x01, 0x01))?.firstOrNull { it.size >= 6 && it[0].u == 0x41 && it[1].u == 0x01 } ?: return null
        return intArrayOf(f[2].u, f[3].u, f[4].u, f[5].u)
    }

    /** Freeze frame (service 02, frame 0): a reading saved at the moment a fault was logged. */
    fun readFreeze(pid: Int, n: Int): IntArray? {
        u.send(frame(byteArrayOf(0x02, pid.toByte(), 0x00)))
        val want = 3 + 3 + n + 1
        val raw = u.read(want, 300, 60)
        Thread.sleep(55)
        if (raw.size < want) return null
        if (!sumOk(raw, 0, want) || raw[3].u != 0x42 || raw[4].u != pid) { u.purge(); return null }
        last = System.currentTimeMillis()
        return IntArray(n) { raw[6 + it].u }
    }

    /** Service 04: clears stored and pending codes, freeze frames and readiness monitors. */
    fun clear(): Boolean = request(byteArrayOf(0x04))?.any { it.isNotEmpty() && it[0].u == 0x44 } == true
}
