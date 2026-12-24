package com.diydiag.app

import com.hoho.android.usbserial.driver.UsbSerialPort

/** Unsigned value of a byte. */
val Byte.u: Int get() = toInt() and 0xFF

fun ByteArray.hex(): String = joinToString(" ") { "%02X".format(it.u) }

/**
 * Thin wrapper round the USB serial port of a K+DCAN cable.
 * K-line is one wire shared by sending and receiving, so everything we send
 * comes straight back as an echo. send() swallows that echo.
 */
class UsbLink(private val port: UsbSerialPort, val chip: String, private val log: (String) -> Unit) {
    private val pending = ArrayDeque<Byte>()

    fun config(baud: Int, parity: Int) {
        port.setParameters(baud, 8, UsbSerialPort.STOPBITS_1, parity)
        purge()
    }

    /** Some cables power or switch their K-line part with DTR/RTS. */
    fun setLines(dtr: Boolean, rts: Boolean) {
        try { port.setDTR(dtr); port.setRTS(rts) } catch (e: Exception) { log("DTR/RTS not supported: ${e.message}") }
    }

    /** Holds the K-line low (true) or releases it (false). Used for the wake-up patterns. */
    fun breakOn(on: Boolean) = port.setBreak(on)

    fun purge() {
        pending.clear()
        try { port.purgeHwBuffers(true, true) } catch (_: Exception) { }
        val b = ByteArray(256)
        try { while (port.read(b, 20) > 0) { } } catch (_: Exception) { }
    }

    fun write(data: ByteArray) {
        log("TX ${data.hex()}")
        port.write(data, 500)
    }

    /**
     * Reads up to n bytes. Waits firstTimeout ms for the first byte, then stops
     * once the line has been quiet for gap ms.
     */
    fun read(n: Int, firstTimeout: Int = 1000, gap: Int = 100): ByteArray {
        val out = ArrayList<Byte>()
        while (out.size < n && pending.isNotEmpty()) out.add(pending.removeFirst())
        val buf = ByteArray(64)
        var deadline = System.currentTimeMillis() + firstTimeout
        while (out.size < n) {
            val left = (deadline - System.currentTimeMillis()).toInt()
            if (left <= 0) break
            val c = port.read(buf, left)
            if (c > 0) {
                for (i in 0 until c) if (out.size < n) out.add(buf[i]) else pending.addLast(buf[i])
                deadline = System.currentTimeMillis() + gap
            }
        }
        return out.toByteArray()
    }

    fun unread(b: ByteArray) { for (i in b.indices.reversed()) pending.addFirst(b[i]) }

    /** Write, then remove the echo of what we wrote if the cable sends one. */
    fun send(data: ByteArray) {
        write(data)
        val echo = read(data.size, 300, 60)
        if (!echo.contentEquals(data)) unread(echo)
    }

    fun close() { try { port.close() } catch (_: Exception) { } }
}
