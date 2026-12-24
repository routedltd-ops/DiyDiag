package com.diydiag.app

import com.hoho.android.usbserial.driver.UsbSerialPort

/**
 * BMW DS2: the protocol E-series modules (ABS, airbag, cluster, lights...) speak on the K-line.
 * 9600 baud, 8 data bits, even parity. Frame: [address, length, data..., XOR checksum].
 */
class Ds2(private val u: UsbLink, private val log: (String) -> Unit) {
    data class Reply(val status: Int, val data: ByteArray) {
        val ok get() = status == 0xA0
        val statusText get() = when (status) { 0xA0 -> "OK"; 0xA1 -> "Busy"; 0xA2 -> "Rejected"; 0xFF -> "Error"; else -> "Status %02X".format(status) }
        /** Printable text in the reply, e.g. the module's BMW part number. */
        val text get() = String(data.map { if (it.u in 0x20..0x7E) it.u.toChar() else ' ' }.toCharArray()).trim().replace(Regex("\\s+"), " ")
    }

    fun open() = u.config(9600, UsbSerialPort.PARITY_EVEN)

    fun request(addr: Int, data: ByteArray, wait: Int = 700): Reply? {
        val len = data.size + 3
        val f = ByteArray(len)
        f[0] = addr.toByte(); f[1] = len.toByte(); data.copyInto(f, 2)
        f[len - 1] = (0 until len - 1).fold(0) { a, i -> a xor f[i].u }.toByte()
        u.send(f)
        val head = u.read(2, wait, 100)
        if (head.size < 2) { log("RX (none)"); return null }
        val n = head[1].u
        if (n < 4) { log("RX bad length ${head.hex()}"); u.purge(); return null }
        val all = head + u.read(n - 2, 400, 100)
        log("RX ${all.hex()}")
        if (all.size != n) return null
        val x = (0 until n - 1).fold(0) { a, i -> a xor all[i].u }
        if (x != all[n - 1].u) { log("Checksum wrong"); return null }
        return Reply(all[2].u, all.copyOfRange(3, n - 1))
    }

    fun ident(addr: Int, wait: Int = 700) = request(addr, byteArrayOf(0x00), wait)
    fun readFaults(addr: Int) = request(addr, byteArrayOf(0x04))
    fun clearFaults(addr: Int) = request(addr, byteArrayOf(0x05))

    companion object {
        /** Common E46 module addresses. Not every car has every module. */
        val MODULES = listOf(
            0x12 to "DME (engine)",
            0x32 to "EGS (automatic gearbox)",
            0x56 to "DSC / ABS",
            0xA4 to "MRS (airbags)",
            0x80 to "IKE (instrument cluster)",
            0xD0 to "LCM (lights)",
            0x00 to "ZKE / GM5 (body)",
            0x5B to "IHKA (climate)",
            0x44 to "EWS (immobiliser)"
        )
    }
}
