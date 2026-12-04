package com.example.huaweistickvpn.usb

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import com.example.huaweistickvpn.model.ModemRepository
import java.io.Closeable

class UsbSerialPort(
    private val connection: UsbDeviceConnection,
    val candidate: HuaweiIds.SerialInterfaceCandidate
) : Closeable {

    @Volatile
    private var closed = false

    fun configureLineControl() {
        // CDC ACM SET_LINE_CODING: 115200 8N1 (little-endian 115200 = 0x0001C200)
        val lineCoding = byteArrayOf(
            0x00, 0xC2.toByte(), 0x01, 0x00,
            0x00, // 1 stop bit
            0x00, // no parity
            0x08  // 8 data bits
        )
        val r1 = connection.controlTransfer(
            0x21, // Host-to-Device | Class | Interface
            0x20, // SET_LINE_CODING
            0,
            candidate.usbInterface.id,
            lineCoding,
            lineCoding.size,
            500
        )
        // CDC ACM SET_CONTROL_LINE_STATE: DTR (0x01) | RTS (0x02) = 0x03
        val r2 = connection.controlTransfer(
            0x21,
            0x22, // SET_CONTROL_LINE_STATE
            0x03,
            candidate.usbInterface.id,
            null,
            0,
            500
        )
        ModemRepository.log("USB Serial control (${candidate.description}): line=$r1 dtr/rts=$r2")
    }

    fun write(data: ByteArray, length: Int = data.size, timeoutMs: Int = 2000): Int {
        if (closed || length <= 0) return -1
        var offset = 0
        while (offset < length && !closed) {
            val chunk = minOf(length - offset, maxOf(candidate.bulkOut.maxPacketSize * 16, 4096))
            val slice = if (offset == 0 && chunk == data.size) data else data.copyOfRange(offset, offset + chunk)
            val written = connection.bulkTransfer(candidate.bulkOut, slice, chunk, timeoutMs)
            if (written < 0) return -1
            if (written == 0) break
            offset += written
        }
        return offset
    }

    fun read(buffer: ByteArray, timeoutMs: Int = 200): Int {
        if (closed) return -1
        return connection.bulkTransfer(candidate.bulkIn, buffer, buffer.size, timeoutMs)
    }

    fun flushInput() {
        val tmp = ByteArray(1024)
        for (i in 0 until 5) {
            val n = read(tmp, timeoutMs = 40)
            if (n <= 0) break
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            // Drop DTR/RTS on close so modem hangs up cleanly
            connection.controlTransfer(0x21, 0x22, 0x00, candidate.usbInterface.id, null, 0, 200)
        } catch (_: Exception) {
        }
        try {
            connection.releaseInterface(candidate.usbInterface)
        } catch (_: Exception) {
        }
        try {
            connection.close()
        } catch (_: Exception) {
        }
    }

    companion object {
        fun open(
            usbManager: UsbManager,
            device: UsbDevice,
            candidate: HuaweiIds.SerialInterfaceCandidate
        ): UsbSerialPort? {
            val conn = usbManager.openDevice(device) ?: return null
            if (!conn.claimInterface(candidate.usbInterface, true)) {
                conn.close()
                return null
            }
            val port = UsbSerialPort(conn, candidate)
            port.configureLineControl()
            return port
        }
    }
}
