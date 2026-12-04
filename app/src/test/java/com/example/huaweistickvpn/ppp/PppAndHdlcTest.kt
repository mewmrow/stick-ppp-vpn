package com.example.huaweistickvpn.ppp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PppAndHdlcTest {

    @Test
    fun hdlcRoundTripWithEscapedBytes() {
        val payload = byteArrayOf(0x45, 0x00, 0x00, 0x1C, 0x7E, 0x7D, 0x01, 0x11, 0x13, 0xFF.toByte())
        val encoded = HdlcFramer.encodeFrame(PppConstants.PROTO_IPV4, payload, txAccm = 0x00000000L)

        assertEquals(PppConstants.HDLC_FLAG.toByte(), encoded.first())
        assertEquals(PppConstants.HDLC_FLAG.toByte(), encoded.last())

        val framer = HdlcFramer()
        val frames = framer.feed(encoded)
        assertEquals(1, frames.size)
        assertEquals(PppConstants.PROTO_IPV4, frames[0].protocol)
        assertArrayEquals(payload, frames[0].payload)
        assertEquals(0, framer.getBadFcsCount())
    }

    @Test
    fun hdlcRejectsCorruptedFcs() {
        val payload = byteArrayOf(1, 2, 3, 4, 5)
        val encoded = HdlcFramer.encodeFrame(PppConstants.PROTO_LCP, payload)
        // Corrupt a byte inside the frame
        encoded[encoded.size / 2] = (encoded[encoded.size / 2].toInt() xor 0x0F).toByte()

        val framer = HdlcFramer()
        val frames = framer.feed(encoded)
        assertEquals(0, frames.size)
        assertEquals(1, framer.getBadFcsCount())
    }

    @Test
    fun pppLcpPapIpcpNegotiationSucceeds() {
        val sentFrames = mutableListOf<PppFrame>()
        val serverFramer = HdlcFramer()
        var ipcpResult: IpcpResult? = null
        val receivedIpv4 = mutableListOf<ByteArray>()

        val engine = PppEngine(
            username = "mts",
            password = "mts",
            desiredMtu = 1500,
            sendRaw = { bytes ->
                sentFrames += serverFramer.feed(bytes)
            },
            onIpcpUp = { res -> ipcpResult = res },
            onIpv4Packet = { pkt -> receivedIpv4 += pkt },
            onTerminated = { reason -> throw AssertionError("Unexpected termination: $reason") }
        )

        engine.start()
        assertTrue(sentFrames.any { it.protocol == PppConstants.PROTO_LCP })

        // Ack client's LCP Configure-Request
        val clientLcpReq = sentFrames.last { it.protocol == PppConstants.PROTO_LCP }
        val lcpAck = clientLcpReq.payload.copyOf()
        lcpAck[0] = PppConstants.CODE_CONFIGURE_ACK.toByte()
        val lcpAckBytes = HdlcFramer.encodeFrame(PppConstants.PROTO_LCP, lcpAck)
        engine.onUsbBytes(lcpAckBytes, lcpAckBytes.size)

        // Wait: encode cleanly once
        sentFrames.clear()
        val peerLcpReq = byteArrayOf(
            PppConstants.CODE_CONFIGURE_REQUEST.toByte(), 1, 0, 14,
            PppConstants.LCP_OPT_ACCM.toByte(), 6, 0, 0, 0, 0,
            PppConstants.LCP_OPT_AUTH_PROTO.toByte(), 4, 0xC0.toByte(), 0x23
        )
        val peerLcpBytes = HdlcFramer.encodeFrame(PppConstants.PROTO_LCP, peerLcpReq)
        engine.onUsbBytes(peerLcpBytes, peerLcpBytes.size)

        // Client should send LCP Ack and PAP Auth-Request
        assertTrue(sentFrames.any { it.protocol == PppConstants.PROTO_PAP })

        // Send PAP Auth-Ack
        val papReq = sentFrames.last { it.protocol == PppConstants.PROTO_PAP }
        val papAck = byteArrayOf(PppConstants.PAP_AUTH_ACK.toByte(), papReq.payload[1], 0, 5, 0)
        val papAckBytes = HdlcFramer.encodeFrame(PppConstants.PROTO_PAP, papAck)
        sentFrames.clear()
        engine.onUsbBytes(papAckBytes, papAckBytes.size)

        // Client should have sent IPCP Configure-Request
        val clientIpcpReq = sentFrames.last { it.protocol == PppConstants.PROTO_IPCP }
        val ipcpNak = byteArrayOf(
            PppConstants.CODE_CONFIGURE_NAK.toByte(), clientIpcpReq.payload[1], 0, 22,
            PppConstants.IPCP_OPT_IP_ADDRESS.toByte(), 6, 10, 20, 30, 40,
            PppConstants.IPCP_OPT_PRIMARY_DNS.toByte(), 6, 8, 8, 8, 8,
            PppConstants.IPCP_OPT_SECONDARY_DNS.toByte(), 6, 1, 1, 1, 1
        )
        val ipcpNakBytes = HdlcFramer.encodeFrame(PppConstants.PROTO_IPCP, ipcpNak)
        sentFrames.clear()
        engine.onUsbBytes(ipcpNakBytes, ipcpNakBytes.size)

        val clientIpcpReq2 = sentFrames.last { it.protocol == PppConstants.PROTO_IPCP }
        val ipcpAck = clientIpcpReq2.payload.copyOf()
        ipcpAck[0] = PppConstants.CODE_CONFIGURE_ACK.toByte()
        val ipcpAckBytes = HdlcFramer.encodeFrame(PppConstants.PROTO_IPCP, ipcpAck)
        engine.onUsbBytes(ipcpAckBytes, ipcpAckBytes.size)

        // Peer IPCP Configure-Request
        val peerIpcpReq = byteArrayOf(
            PppConstants.CODE_CONFIGURE_REQUEST.toByte(), 1, 0, 10,
            PppConstants.IPCP_OPT_IP_ADDRESS.toByte(), 6, 10, 64, 64, 64
        )
        val peerIpcpBytes = HdlcFramer.encodeFrame(PppConstants.PROTO_IPCP, peerIpcpReq)
        engine.onUsbBytes(peerIpcpBytes, peerIpcpBytes.size)

        assertNotNull(ipcpResult)
        assertEquals("10.20.30.40", ipcpResult!!.localIp)
        assertEquals("8.8.8.8", ipcpResult!!.dns1)
        assertEquals("1.1.1.1", ipcpResult!!.dns2)

        // IPv4 packet delivery check
        val dummyIpv4 = byteArrayOf(0x45, 0x00, 0x00, 0x14, 1, 2, 3, 4)
        val ipv4Bytes = HdlcFramer.encodeFrame(PppConstants.PROTO_IPV4, dummyIpv4, txAccm = 0L)
        engine.onUsbBytes(ipv4Bytes, ipv4Bytes.size)
        assertEquals(1, receivedIpv4.size)
        assertArrayEquals(dummyIpv4, receivedIpv4[0])
    }
}
