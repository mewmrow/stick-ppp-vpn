package com.example.huaweistickvpn.ppp

import java.io.ByteArrayOutputStream

data class PppFrame(
    val protocol: Int,
    val payload: ByteArray
)

class HdlcFramer {

    private val rxBuf = ByteArrayOutputStream(2048)
    private var inEscape = false
    private var badFcsCount = 0

    fun getBadFcsCount(): Int = badFcsCount

    fun reset() {
        rxBuf.reset()
        inEscape = false
    }

    /**
     * Feeds raw bytes received from USB Bulk IN and extracts zero or more validated PPP frames.
     */
    fun feed(data: ByteArray, length: Int = data.size): List<PppFrame> {
        val frames = mutableListOf<PppFrame>()
        for (i in 0 until length) {
            val b = data[i].toInt() and 0xFF
            if (b == PppConstants.HDLC_FLAG) {
                if (rxBuf.size() >= 4) {
                    val raw = rxBuf.toByteArray()
                    parseRawFrame(raw)?.let { frames.add(it) }
                }
                rxBuf.reset()
                inEscape = false
                continue
            }

            if (b == PppConstants.HDLC_ESCAPE) {
                inEscape = true
                continue
            }

            val actualByte = if (inEscape) {
                inEscape = false
                b xor PppConstants.HDLC_ESCAPE_XOR
            } else {
                b
            }

            if (rxBuf.size() < 4096) {
                rxBuf.write(actualByte)
            } else {
                // Frame too large, drop until next flag
                rxBuf.reset()
                inEscape = false
            }
        }
        return frames
    }

    private fun parseRawFrame(raw: ByteArray): PppFrame? {
        if (raw.size < 4) return null
        val fcs = computeFcs16(raw, 0, raw.size)
        if (fcs != FCS_GOOD) {
            badFcsCount++
            return null
        }

        // Payload ends 2 bytes before end (FCS-16)
        val end = raw.size - 2
        var pos = 0

        // Optional HDLC Address & Control (0xFF 0x03)
        if (pos + 2 <= end &&
            (raw[pos].toInt() and 0xFF) == PppConstants.HDLC_ADDRESS &&
            (raw[pos + 1].toInt() and 0xFF) == PppConstants.HDLC_CONTROL
        ) {
            pos += 2
        }

        if (pos >= end) return null

        // Protocol field (1-byte if PFC compressed and LSB == 1, otherwise 2-byte big-endian)
        val firstProtoByte = raw[pos].toInt() and 0xFF
        val protocol: Int
        if ((firstProtoByte and 0x01) != 0) {
            protocol = firstProtoByte
            pos += 1
        } else {
            if (pos + 2 > end) return null
            val secondProtoByte = raw[pos + 1].toInt() and 0xFF
            protocol = (firstProtoByte shl 8) or secondProtoByte
            pos += 2
        }

        val payload = raw.copyOfRange(pos, end)
        return PppFrame(protocol, payload)
    }

    companion object {
        private const val FCS_INIT = 0xFFFF
        private const val FCS_GOOD = 0xF0B8

        private val FCS_TABLE = IntArray(256) { index ->
            var v = index
            repeat(8) {
                v = if ((v and 1) != 0) (v ushr 1) xor 0x8408 else (v ushr 1)
            }
            v and 0xFFFF
        }

        fun computeFcs16(data: ByteArray, offset: Int = 0, length: Int = data.size): Int {
            var fcs = FCS_INIT
            val end = offset + length
            for (i in offset until end) {
                val b = data[i].toInt() and 0xFF
                fcs = (fcs ushr 8) xor FCS_TABLE[(fcs xor b) and 0xFF]
            }
            return fcs and 0xFFFF
        }

        /**
         * Encodes a PPP payload with protocol into an RFC 1662 HDLC frame.
         */
        fun encodeFrame(
            protocol: Int,
            payload: ByteArray,
            payloadLength: Int = payload.size,
            txAccm: Long = 0xFFFFFFFFL
        ): ByteArray {
            // LCP always escapes all control characters < 0x20 per RFC 1662
            val effectiveAccm = if (protocol == PppConstants.PROTO_LCP) 0xFFFFFFFFL else txAccm

            // Build unescaped body: [FF, 03, protoHi, protoLo, payload...]
            val bodyLen = 4 + payloadLength
            val body = ByteArray(bodyLen)
            body[0] = PppConstants.HDLC_ADDRESS.toByte()
            body[1] = PppConstants.HDLC_CONTROL.toByte()
            body[2] = ((protocol ushr 8) and 0xFF).toByte()
            body[3] = (protocol and 0xFF).toByte()
            System.arraycopy(payload, 0, body, 4, payloadLength)

            val fcs = computeFcs16(body, 0, bodyLen) xor 0xFFFF
            val fcsLo = fcs and 0xFF
            val fcsHi = (fcs ushr 8) and 0xFF

            val out = ByteArrayOutputStream(bodyLen * 2 + 6)
            out.write(PppConstants.HDLC_FLAG)

            for (i in 0 until bodyLen) {
                writeEscaped(out, body[i].toInt() and 0xFF, effectiveAccm)
            }
            writeEscaped(out, fcsLo, effectiveAccm)
            writeEscaped(out, fcsHi, effectiveAccm)

            out.write(PppConstants.HDLC_FLAG)
            return out.toByteArray()
        }

        private fun writeEscaped(out: ByteArrayOutputStream, b: Int, accm: Long) {
            val needsEscape = b == PppConstants.HDLC_FLAG ||
                b == PppConstants.HDLC_ESCAPE ||
                (b < 32 && ((accm ushr b) and 1L) != 0L)

            if (needsEscape) {
                out.write(PppConstants.HDLC_ESCAPE)
                out.write(b xor PppConstants.HDLC_ESCAPE_XOR)
            } else {
                out.write(b)
            }
        }
    }
}
