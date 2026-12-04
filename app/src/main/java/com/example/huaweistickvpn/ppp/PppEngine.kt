package com.example.huaweistickvpn.ppp

import com.example.huaweistickvpn.HuaweiStickApp
import com.example.huaweistickvpn.R
import com.example.huaweistickvpn.model.ModemRepository
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlin.random.Random

data class IpcpResult(
    val localIp: String,
    val peerIp: String,
    val dns1: String,
    val dns2: String,
    val mtu: Int
)

class PppEngine(
    private val username: String,
    private val password: String,
    private val desiredMtu: Int,
    private val sendRaw: (ByteArray) -> Unit,
    private val onIpcpUp: (IpcpResult) -> Unit,
    private val onIpv4Packet: (ByteArray) -> Unit,
    private val onTerminated: (String) -> Unit
) {

    enum class Phase {
        LCP, AUTH, IPCP, OPENED, TERMINATED
    }

    private enum class AuthMethod {
        NONE, PAP, CHAP_MD5
    }

    private val framer = HdlcFramer()
    private val sendLock = Any()

    @Volatile
    var phase: Phase = Phase.LCP
        private set

    // LCP state
    private var ourLcpAcked = false
    private var peerLcpAcked = false
    private var lcpReqId = 1
    private var offerMru = desiredMtu.coerceIn(576, 1500)
    private var offerAccm = true
    private var offerMagic = true
    private val ourMagic = Random.nextInt()
    private var txAccm: Long = 0xFFFFFFFFL
    private var peerMru = 1500

    // Auth state
    private var peerAuthMethod = AuthMethod.NONE
    private var papReqId = 1
    private var authDone = false

    // IPCP state
    private var ourIpcpAcked = false
    private var peerIpcpAcked = false
    private var ipcpReqId = 1
    private var localIpBytes = byteArrayOf(0, 0, 0, 0)
    private var peerIpBytes = byteArrayOf(10, 64, 64, 64)
    private var dns1Bytes = byteArrayOf(0, 0, 0, 0)
    private var dns2Bytes = byteArrayOf(0, 0, 0, 0)
    private var offerDns1 = true
    private var offerDns2 = true

    private var lastNegotiateSentMs = 0L
    private var negotiateAttempts = 0
    private var lastEchoSentMs = 0L

    fun start() {
        framer.reset()
        phase = Phase.LCP
        ourLcpAcked = false
        peerLcpAcked = false
        authDone = false
        ourIpcpAcked = false
        peerIpcpAcked = false
        negotiateAttempts = 0
        sendLcpConfigureRequest()
    }

    fun onUsbBytes(data: ByteArray, length: Int) {
        val frames = framer.feed(data, length)
        for (frame in frames) {
            handleFrame(frame)
        }
    }

    fun sendIpv4Packet(packet: ByteArray, length: Int) {
        if (phase != Phase.OPENED) return
        val framed = HdlcFramer.encodeFrame(
            protocol = PppConstants.PROTO_IPV4,
            payload = packet,
            payloadLength = length,
            txAccm = txAccm
        )
        synchronized(sendLock) {
            sendRaw(framed)
        }
    }

    fun sendTerminate() {
        if (phase == Phase.TERMINATED) return
        val body = byteArrayOf(PppConstants.CODE_TERMINATE_REQUEST.toByte(), 1, 0, 4)
        sendPpp(PppConstants.PROTO_LCP, body)
        phase = Phase.TERMINATED
    }

    fun tick() {
        val now = System.currentTimeMillis()
        when (phase) {
            Phase.LCP -> {
                if (!ourLcpAcked && now - lastNegotiateSentMs >= 1500) {
                    if (++negotiateAttempts > 12) {
                        fail(HuaweiStickApp.str(R.string.err_lcp_timeout))
                        return
                    }
                    sendLcpConfigureRequest()
                }
            }
            Phase.AUTH -> {
                if (peerAuthMethod == AuthMethod.PAP && !authDone && now - lastNegotiateSentMs >= 1500) {
                    if (++negotiateAttempts > 8) {
                        fail(HuaweiStickApp.str(R.string.err_pap_timeout))
                        return
                    }
                    sendPapRequest()
                }
            }
            Phase.IPCP -> {
                if (!ourIpcpAcked && now - lastNegotiateSentMs >= 1500) {
                    if (++negotiateAttempts > 12) {
                        fail(HuaweiStickApp.str(R.string.err_ipcp_timeout))
                        return
                    }
                    sendIpcpConfigureRequest()
                }
            }
            Phase.OPENED -> {
                if (now - lastEchoSentMs >= 25_000) {
                    lastEchoSentMs = now
                    sendLcpEchoRequest()
                }
            }
            Phase.TERMINATED -> Unit
        }
    }

    private fun handleFrame(frame: PppFrame) {
        when (frame.protocol) {
            PppConstants.PROTO_IPV4 -> {
                if (phase == Phase.OPENED) {
                    onIpv4Packet(frame.payload)
                }
            }
            PppConstants.PROTO_LCP -> handleLcp(frame.payload)
            PppConstants.PROTO_PAP -> handlePap(frame.payload)
            PppConstants.PROTO_CHAP -> handleChap(frame.payload)
            PppConstants.PROTO_IPCP -> handleIpcp(frame.payload)
            PppConstants.PROTO_IPV6CP, PppConstants.PROTO_CCP -> {
                // Actively reject unsupported NCP protocols so the modem doesn't stall
                sendProtocolReject(frame.protocol, frame.payload)
            }
            PppConstants.PROTO_IPV6 -> Unit
            else -> {
                if (phase != Phase.LCP) {
                    sendProtocolReject(frame.protocol, frame.payload)
                }
            }
        }
    }

    private fun handleLcp(pkt: ByteArray) {
        if (pkt.size < 4) return
        val code = pkt[0].toInt() and 0xFF
        val id = pkt[1].toInt() and 0xFF
        val len = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        if (len < 4 || len > pkt.size) return

        when (code) {
            PppConstants.CODE_CONFIGURE_REQUEST -> {
                handlePeerLcpRequest(id, pkt, len)
            }
            PppConstants.CODE_CONFIGURE_ACK -> {
                if (id == lcpReqId) {
                    ModemRepository.log("PPP LCP << Configure-Ack")
                    ourLcpAcked = true
                    maybeAdvanceFromLcp()
                }
            }
            PppConstants.CODE_CONFIGURE_NAK -> {
                ModemRepository.log("PPP LCP << Configure-Nak")
                parseOptions(pkt, 4, len).forEach { (type, data) ->
                    if (type == PppConstants.LCP_OPT_MRU && data.size >= 2) {
                        offerMru = (((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF))
                            .coerceIn(576, 1500)
                    }
                }
                sendLcpConfigureRequest()
            }
            PppConstants.CODE_CONFIGURE_REJECT -> {
                ModemRepository.log("PPP LCP << Configure-Reject")
                parseOptions(pkt, 4, len).forEach { (type, _) ->
                    when (type) {
                        PppConstants.LCP_OPT_MRU -> offerMru = -1
                        PppConstants.LCP_OPT_ACCM -> offerAccm = false
                        PppConstants.LCP_OPT_MAGIC_NUMBER -> offerMagic = false
                    }
                }
                sendLcpConfigureRequest()
            }
            PppConstants.CODE_TERMINATE_REQUEST -> {
                ModemRepository.log("PPP LCP << Terminate-Request")
                val ack = byteArrayOf(PppConstants.CODE_TERMINATE_ACK.toByte(), id.toByte(), 0, 4)
                sendPpp(PppConstants.PROTO_LCP, ack)
                fail(HuaweiStickApp.str(R.string.err_lcp_terminated))
            }
            PppConstants.CODE_ECHO_REQUEST -> {
                val reply = ByteArray(len.coerceAtLeast(8))
                reply[0] = PppConstants.CODE_ECHO_REPLY.toByte()
                reply[1] = id.toByte()
                reply[2] = ((reply.size ushr 8) and 0xFF).toByte()
                reply[3] = (reply.size and 0xFF).toByte()
                writeInt32(reply, 4, ourMagic)
                if (len > 8) {
                    System.arraycopy(pkt, 8, reply, 8, len - 8)
                }
                sendPpp(PppConstants.PROTO_LCP, reply)
            }
            PppConstants.CODE_ECHO_REPLY, PppConstants.CODE_DISCARD_REQUEST -> Unit
        }
    }

    private fun handlePeerLcpRequest(id: Int, pkt: ByteArray, len: Int) {
        val options = parseOptions(pkt, 4, len)
        val rejectOpts = ByteArrayOutputStream()
        val nakOpts = ByteArrayOutputStream()

        var proposedAccm = 0L
        var proposedMru = peerMru
        var proposedAuth = AuthMethod.NONE

        for ((type, data) in options) {
            when (type) {
                PppConstants.LCP_OPT_MRU -> {
                    if (data.size == 2) {
                        proposedMru = ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF)
                    }
                }
                PppConstants.LCP_OPT_ACCM -> {
                    if (data.size == 4) {
                        proposedAccm = readUInt32(data, 0)
                    }
                }
                PppConstants.LCP_OPT_AUTH_PROTO -> {
                    val proto = if (data.size >= 2) ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF) else 0
                    when {
                        proto == PppConstants.PROTO_PAP -> proposedAuth = AuthMethod.PAP
                        proto == PppConstants.PROTO_CHAP && data.size >= 3 && (data[2].toInt() and 0xFF) == PppConstants.CHAP_ALG_MD5 -> {
                            proposedAuth = AuthMethod.CHAP_MD5
                        }
                        proto == PppConstants.PROTO_CHAP -> {
                            // Nak unknown CHAP variant with CHAP-MD5
                            nakOpts.write(PppConstants.LCP_OPT_AUTH_PROTO)
                            nakOpts.write(5)
                            nakOpts.write((PppConstants.PROTO_CHAP ushr 8) and 0xFF)
                            nakOpts.write(PppConstants.PROTO_CHAP and 0xFF)
                            nakOpts.write(PppConstants.CHAP_ALG_MD5)
                        }
                        else -> writeOption(rejectOpts, type, data)
                    }
                }
                PppConstants.LCP_OPT_MAGIC_NUMBER,
                PppConstants.LCP_OPT_PFC,
                PppConstants.LCP_OPT_ACFC -> Unit
                else -> writeOption(rejectOpts, type, data)
            }
        }

        if (rejectOpts.size() > 0) {
            sendControlPacket(PppConstants.PROTO_LCP, PppConstants.CODE_CONFIGURE_REJECT, id, rejectOpts.toByteArray())
            return
        }
        if (nakOpts.size() > 0) {
            sendControlPacket(PppConstants.PROTO_LCP, PppConstants.CODE_CONFIGURE_NAK, id, nakOpts.toByteArray())
            return
        }

        // Ack all options
        txAccm = proposedAccm
        peerMru = proposedMru
        peerAuthMethod = proposedAuth
        val ack = pkt.copyOf(len)
        ack[0] = PppConstants.CODE_CONFIGURE_ACK.toByte()
        sendPpp(PppConstants.PROTO_LCP, ack)
        ModemRepository.log("PPP LCP >> Configure-Ack (auth=$peerAuthMethod, accm=0x${txAccm.toString(16)})")

        peerLcpAcked = true
        maybeAdvanceFromLcp()
    }

    private fun maybeAdvanceFromLcp() {
        if (phase != Phase.LCP || !ourLcpAcked || !peerLcpAcked) return

        negotiateAttempts = 0
        when (peerAuthMethod) {
            AuthMethod.NONE -> {
                authDone = true
                startIpcp()
            }
            AuthMethod.PAP -> {
                phase = Phase.AUTH
                sendPapRequest()
            }
            AuthMethod.CHAP_MD5 -> {
                phase = Phase.AUTH
                ModemRepository.log("PPP AUTH: awaiting CHAP Challenge...")
            }
        }
    }

    private fun sendLcpConfigureRequest() {
        lcpReqId = (lcpReqId + 1) and 0xFF
        val opts = ByteArrayOutputStream()
        if (offerMru > 0) {
            opts.write(PppConstants.LCP_OPT_MRU)
            opts.write(4)
            opts.write((offerMru ushr 8) and 0xFF)
            opts.write(offerMru and 0xFF)
        }
        if (offerAccm) {
            opts.write(PppConstants.LCP_OPT_ACCM)
            opts.write(6)
            opts.write(0); opts.write(0); opts.write(0); opts.write(0)
        }
        if (offerMagic) {
            opts.write(PppConstants.LCP_OPT_MAGIC_NUMBER)
            opts.write(6)
            opts.write((ourMagic ushr 24) and 0xFF)
            opts.write((ourMagic ushr 16) and 0xFF)
            opts.write((ourMagic ushr 8) and 0xFF)
            opts.write(ourMagic and 0xFF)
        }
        lastNegotiateSentMs = System.currentTimeMillis()
        ModemRepository.log("PPP LCP >> Configure-Request (id=$lcpReqId)")
        sendControlPacket(PppConstants.PROTO_LCP, PppConstants.CODE_CONFIGURE_REQUEST, lcpReqId, opts.toByteArray())
    }

    private fun sendLcpEchoRequest() {
        val pkt = ByteArray(8)
        pkt[0] = PppConstants.CODE_ECHO_REQUEST.toByte()
        pkt[1] = ((lcpReqId++) and 0xFF).toByte()
        pkt[2] = 0
        pkt[3] = 8
        writeInt32(pkt, 4, ourMagic)
        sendPpp(PppConstants.PROTO_LCP, pkt)
    }

    private fun sendPapRequest() {
        papReqId = (papReqId + 1) and 0xFF
        val userBytes = username.toByteArray(StandardCharsets.UTF_8)
        val passBytes = password.toByteArray(StandardCharsets.UTF_8)
        val data = ByteArray(2 + userBytes.size + passBytes.size)
        data[0] = userBytes.size.coerceAtMost(255).toByte()
        System.arraycopy(userBytes, 0, data, 1, userBytes.size.coerceAtMost(255))
        val passLenPos = 1 + userBytes.size.coerceAtMost(255)
        data[passLenPos] = passBytes.size.coerceAtMost(255).toByte()
        System.arraycopy(passBytes, 0, data, passLenPos + 1, passBytes.size.coerceAtMost(255))

        lastNegotiateSentMs = System.currentTimeMillis()
        ModemRepository.log("PPP PAP >> Authenticate-Request")
        sendControlPacket(PppConstants.PROTO_PAP, PppConstants.PAP_AUTH_REQUEST, papReqId, data)
    }

    private fun handlePap(pkt: ByteArray) {
        if (pkt.size < 4) return
        val code = pkt[0].toInt() and 0xFF
        when (code) {
            PppConstants.PAP_AUTH_ACK -> {
                ModemRepository.log("PPP PAP << Authenticate-Ack")
                authDone = true
                if (phase == Phase.AUTH) startIpcp()
            }
            PppConstants.PAP_AUTH_NAK -> {
                ModemRepository.log("PPP PAP << Authenticate-Nak")
                fail(HuaweiStickApp.str(R.string.err_pap_failed))
            }
        }
    }

    private fun handleChap(pkt: ByteArray) {
        if (pkt.size < 4) return
        val code = pkt[0].toInt() and 0xFF
        val id = pkt[1].toInt() and 0xFF
        val len = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        if (len < 4 || len > pkt.size) return

        when (code) {
            PppConstants.CHAP_CHALLENGE -> {
                if (len < 5) return
                val valSize = pkt[4].toInt() and 0xFF
                if (5 + valSize > len) return
                val challenge = pkt.copyOfRange(5, 5 + valSize)

                val md = MessageDigest.getInstance("MD5")
                md.update(id.toByte())
                md.update(password.toByteArray(StandardCharsets.UTF_8))
                md.update(challenge)
                val digest = md.digest()

                val userBytes = username.toByteArray(StandardCharsets.UTF_8)
                val body = ByteArray(1 + digest.size + userBytes.size)
                body[0] = digest.size.toByte()
                System.arraycopy(digest, 0, body, 1, digest.size)
                System.arraycopy(userBytes, 0, body, 1 + digest.size, userBytes.size)

                ModemRepository.log("PPP CHAP << Challenge, >> Response")
                sendControlPacket(PppConstants.PROTO_CHAP, PppConstants.CHAP_RESPONSE, id, body)
            }
            PppConstants.CHAP_SUCCESS -> {
                ModemRepository.log("PPP CHAP << Success")
                authDone = true
                if (phase == Phase.AUTH) startIpcp()
            }
            PppConstants.CHAP_FAILURE -> {
                ModemRepository.log("PPP CHAP << Failure")
                fail(HuaweiStickApp.str(R.string.err_chap_failed))
            }
        }
    }

    private fun startIpcp() {
        phase = Phase.IPCP
        negotiateAttempts = 0
        sendIpcpConfigureRequest()
    }

    private fun sendIpcpConfigureRequest() {
        ipcpReqId = (ipcpReqId + 1) and 0xFF
        val opts = ByteArrayOutputStream()
        writeOption(opts, PppConstants.IPCP_OPT_IP_ADDRESS, localIpBytes)
        if (offerDns1) writeOption(opts, PppConstants.IPCP_OPT_PRIMARY_DNS, dns1Bytes)
        if (offerDns2) writeOption(opts, PppConstants.IPCP_OPT_SECONDARY_DNS, dns2Bytes)

        lastNegotiateSentMs = System.currentTimeMillis()
        ModemRepository.log("PPP IPCP >> Configure-Request (ip=${formatIp(localIpBytes)})")
        sendControlPacket(PppConstants.PROTO_IPCP, PppConstants.CODE_CONFIGURE_REQUEST, ipcpReqId, opts.toByteArray())
    }

    private fun handleIpcp(pkt: ByteArray) {
        if (pkt.size < 4) return
        val code = pkt[0].toInt() and 0xFF
        val id = pkt[1].toInt() and 0xFF
        val len = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        if (len < 4 || len > pkt.size) return

        when (code) {
            PppConstants.CODE_CONFIGURE_REQUEST -> {
                val options = parseOptions(pkt, 4, len)
                val rejectOpts = ByteArrayOutputStream()
                for ((type, data) in options) {
                    when (type) {
                        PppConstants.IPCP_OPT_IP_ADDRESS -> {
                            if (data.size == 4) {
                                peerIpBytes = data.copyOf()
                            }
                        }
                        else -> writeOption(rejectOpts, type, data)
                    }
                }
                if (rejectOpts.size() > 0) {
                    sendControlPacket(PppConstants.PROTO_IPCP, PppConstants.CODE_CONFIGURE_REJECT, id, rejectOpts.toByteArray())
                    return
                }
                val ack = pkt.copyOf(len)
                ack[0] = PppConstants.CODE_CONFIGURE_ACK.toByte()
                sendPpp(PppConstants.PROTO_IPCP, ack)
                ModemRepository.log("PPP IPCP >> Configure-Ack (peer=${formatIp(peerIpBytes)})")
                peerIpcpAcked = true
                maybeCompleteIpcp()
            }
            PppConstants.CODE_CONFIGURE_ACK -> {
                if (id == ipcpReqId) {
                    ModemRepository.log("PPP IPCP << Configure-Ack (local=${formatIp(localIpBytes)})")
                    ourIpcpAcked = true
                    maybeCompleteIpcp()
                }
            }
            PppConstants.CODE_CONFIGURE_NAK -> {
                parseOptions(pkt, 4, len).forEach { (type, data) ->
                    if (data.size == 4) {
                        when (type) {
                            PppConstants.IPCP_OPT_IP_ADDRESS -> localIpBytes = data.copyOf()
                            PppConstants.IPCP_OPT_PRIMARY_DNS -> dns1Bytes = data.copyOf()
                            PppConstants.IPCP_OPT_SECONDARY_DNS -> dns2Bytes = data.copyOf()
                        }
                    }
                }
                ModemRepository.log(
                    "PPP IPCP << Configure-Nak (ip=${formatIp(localIpBytes)}, dns=${formatIp(dns1Bytes)})"
                )
                sendIpcpConfigureRequest()
            }
            PppConstants.CODE_CONFIGURE_REJECT -> {
                parseOptions(pkt, 4, len).forEach { (type, _) ->
                    when (type) {
                        PppConstants.IPCP_OPT_PRIMARY_DNS -> offerDns1 = false
                        PppConstants.IPCP_OPT_SECONDARY_DNS -> offerDns2 = false
                    }
                }
                ModemRepository.log("PPP IPCP << Configure-Reject")
                sendIpcpConfigureRequest()
            }
            PppConstants.CODE_TERMINATE_REQUEST -> {
                val ack = byteArrayOf(PppConstants.CODE_TERMINATE_ACK.toByte(), id.toByte(), 0, 4)
                sendPpp(PppConstants.PROTO_IPCP, ack)
                fail(HuaweiStickApp.str(R.string.err_ipcp_closed))
            }
        }
    }

    private fun maybeCompleteIpcp() {
        if (phase != Phase.IPCP || !ourIpcpAcked || !peerIpcpAcked) return
        val localIp = formatIp(localIpBytes)
        if (localIp == "0.0.0.0") {
            fail(HuaweiStickApp.str(R.string.err_no_ipv4))
            return
        }
        val d1 = formatIp(dns1Bytes).takeIf { it != "0.0.0.0" } ?: "8.8.8.8"
        val d2 = formatIp(dns2Bytes).takeIf { it != "0.0.0.0" } ?: "1.1.1.1"
        val mtu = minOf(peerMru, if (offerMru > 0) offerMru else desiredMtu).coerceIn(576, 1500)

        phase = Phase.OPENED
        lastEchoSentMs = System.currentTimeMillis()
        onIpcpUp(
            IpcpResult(
                localIp = localIp,
                peerIp = formatIp(peerIpBytes),
                dns1 = d1,
                dns2 = d2,
                mtu = mtu
            )
        )
    }

    private fun sendProtocolReject(rejectedProto: Int, rejectedPayload: ByteArray) {
        val copyLen = rejectedPayload.size.coerceAtMost(64)
        val body = ByteArray(2 + copyLen)
        body[0] = ((rejectedProto ushr 8) and 0xFF).toByte()
        body[1] = (rejectedProto and 0xFF).toByte()
        System.arraycopy(rejectedPayload, 0, body, 2, copyLen)
        sendControlPacket(
            PppConstants.PROTO_LCP,
            PppConstants.CODE_PROTOCOL_REJECT,
            (lcpReqId++) and 0xFF,
            body
        )
    }

    private fun sendControlPacket(protocol: Int, code: Int, id: Int, data: ByteArray) {
        val totalLen = 4 + data.size
        val pkt = ByteArray(totalLen)
        pkt[0] = code.toByte()
        pkt[1] = id.toByte()
        pkt[2] = ((totalLen ushr 8) and 0xFF).toByte()
        pkt[3] = (totalLen and 0xFF).toByte()
        System.arraycopy(data, 0, pkt, 4, data.size)
        sendPpp(protocol, pkt)
    }

    private fun sendPpp(protocol: Int, pkt: ByteArray) {
        val framed = HdlcFramer.encodeFrame(protocol, pkt, pkt.size, txAccm)
        synchronized(sendLock) {
            sendRaw(framed)
        }
    }

    private fun fail(reason: String) {
        if (phase == Phase.TERMINATED) return
        phase = Phase.TERMINATED
        onTerminated(reason)
    }

    private fun parseOptions(pkt: ByteArray, start: Int, end: Int): List<Pair<Int, ByteArray>> {
        val list = mutableListOf<Pair<Int, ByteArray>>()
        var pos = start
        while (pos + 2 <= end) {
            val type = pkt[pos].toInt() and 0xFF
            val optLen = pkt[pos + 1].toInt() and 0xFF
            if (optLen < 2 || pos + optLen > end) break
            val data = pkt.copyOfRange(pos + 2, pos + optLen)
            list.add(type to data)
            pos += optLen
        }
        return list
    }

    private fun writeOption(out: ByteArrayOutputStream, type: Int, data: ByteArray) {
        out.write(type)
        out.write(2 + data.size)
        out.write(data)
    }

    private fun writeInt32(arr: ByteArray, offset: Int, value: Int) {
        arr[offset] = ((value ushr 24) and 0xFF).toByte()
        arr[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        arr[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        arr[offset + 3] = (value and 0xFF).toByte()
    }

    private fun readUInt32(arr: ByteArray, offset: Int): Long {
        return ((arr[offset].toLong() and 0xFF) shl 24) or
            ((arr[offset + 1].toLong() and 0xFF) shl 16) or
            ((arr[offset + 2].toLong() and 0xFF) shl 8) or
            (arr[offset + 3].toLong() and 0xFF)
    }

    private fun formatIp(b: ByteArray): String {
        return "${b[0].toInt() and 0xFF}.${b[1].toInt() and 0xFF}.${b[2].toInt() and 0xFF}.${b[3].toInt() and 0xFF}"
    }
}
