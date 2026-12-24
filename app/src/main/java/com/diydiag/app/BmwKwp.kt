package com.diydiag.app

import com.hoho.android.usbserial.driver.UsbSerialPort

/**
 * KWP2000 (ISO 14230) on the K-line, addressed straight to one module.
 * The N42's engine computer (ME9.2) talks this instead of DS2.
 * Experimental: BMW used two header layouts, so wake() tries both and remembers which works.
 */
class BmwKwp(private val u: UsbLink, private val log: (String) -> Unit) {
    private var alive = false
    private var last = 0L
    private var style = 0 // 0 = length inside the format byte, 1 = separate length byte

    private fun frame(target: Int, data: ByteArray): ByteArray {
        val head = if (style == 0) byteArrayOf((0x80 or data.size).toByte(), target.toByte(), 0xF1.toByte())
                   else byteArrayOf(0x80.toByte(), target.toByte(), 0xF1.toByte(), data.size.toByte())
        val b = head + data
        return b + byteArrayOf(b.fold(0) { a, x -> a + x.u }.toByte())
    }

    private fun parse(raw: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>(); var i = 0
        while (i + 3 < raw.size) {
            val fmt = raw[i].u
            if (fmt and 0x80 == 0) { i++; continue }
            var n = fmt and 0x3F; var hl = 3
            if (n == 0) { n = raw[i + 3].u; hl = 4 }
            val len = hl + n + 1
            if (n > 0 && i + len <= raw.size) {
                var s = 0; for (k in i until i + len - 1) s += raw[k].u
                if ((s and 0xFF) == raw[i + len - 1].u) { out.add(raw.copyOfRange(i + hl, i + hl + n)); i += len; continue }
            }
            i++
        }
        return out
    }

    fun request(target: Int, data: ByteArray): List<ByteArray>? {
        u.send(frame(target, data))
        val raw = u.read(512, 1000, 60)
        log(if (raw.isEmpty()) "RX (none)" else "RX ${raw.hex()}")
        Thread.sleep(55)
        val frames = parse(raw).filter { it.isNotEmpty() }
        if (frames.isEmpty()) return null
        last = System.currentTimeMillis()
        return frames
    }

    /** Fast init plus StartCommunication, trying both header layouts. */
    fun wake(target: Int = 0x12): Boolean {
        alive = false
        u.config(10400, UsbSerialPort.PARITY_NONE)
        for (s in 0..1) {
            style = s
            Thread.sleep(3000) // let any earlier session time out
            try { u.breakOn(true); Thread.sleep(25); u.breakOn(false); Thread.sleep(25) }
            catch (e: Exception) { log("Cable can't do fast init: ${e.message}"); return false }
            val r = request(target, byteArrayOf(0x81.toByte()))
            if (r?.any { it[0].u == 0xC1 } == true) { alive = true; log("KWP2000 connected (header style $s)"); return true }
        }
        return false
    }

    fun ensure(): Boolean = if (alive && System.currentTimeMillis() - last < 4000) true else wake()
    fun drop() { alive = false }

    /** ReadECUIdentification: part numbers and software versions as text. */
    fun ident(target: Int = 0x12): String? {
        val r = request(target, byteArrayOf(0x1A, 0x80.toByte()))?.firstOrNull { it[0].u == 0x5A } ?: return null
        val t = String(r.drop(2).map { if (it.u in 0x20..0x7E) it.u.toChar() else ' ' }.toCharArray()).trim().replace(Regex("\\s+"), " ")
        return t.ifEmpty { r.hex() }
    }

    /** ReadDTCByStatus (all): BMW's own fault codes as hex, with their status byte. */
    fun readFaults(target: Int = 0x12): List<Pair<String, Int>>? {
        val r = request(target, byteArrayOf(0x18, 0x02, 0xFF.toByte(), 0x00))?.firstOrNull { it[0].u == 0x58 } ?: return null
        val n = r[1].u
        return (0 until n).mapNotNull { k ->
            val i = 2 + k * 3
            if (i + 2 < r.size) Pair("%02X%02X".format(r[i].u, r[i + 1].u), r[i + 2].u) else null
        }
    }

    /** ClearDiagnosticInformation for all groups. */
    fun clear(target: Int = 0x12): Boolean =
        request(target, byteArrayOf(0x14, 0xFF.toByte(), 0x00))?.any { it[0].u == 0x54 } == true
}
