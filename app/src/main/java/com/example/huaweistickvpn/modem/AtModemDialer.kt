package com.example.huaweistickvpn.modem

import com.example.huaweistickvpn.HuaweiStickApp
import com.example.huaweistickvpn.R
import com.example.huaweistickvpn.model.ModemConfig
import com.example.huaweistickvpn.model.ModemRepository
import com.example.huaweistickvpn.usb.UsbSerialPort
import java.nio.charset.StandardCharsets

data class DialResult(
    val modemModel: String,
    val operatorName: String,
    val networkType: String,
    val signalCsq: Int?,
    val leftoverPppBytes: ByteArray
)

class AtModemDialer(private val port: UsbSerialPort) {

    class AtException(message: String) : Exception(message)

    fun dial(config: ModemConfig, isCancelled: () -> Boolean): DialResult {
        port.flushInput()

        // 1. Handshake AT
        var atOk = false
        for (attempt in 1..4) {
            if (isCancelled()) throw AtException(HuaweiStickApp.str(R.string.err_cancelled))
            val resp = sendCommand("AT", timeoutMs = 1200)
            if (resp.containsOk()) {
                atOk = true
                break
            }
            Thread.sleep(250)
        }
        if (!atOk) {
            throw AtException(HuaweiStickApp.str(R.string.err_at_no_reply))
        }

        // 2. Disable echo
        sendCommand("ATE0", timeoutMs = 1200)

        // 3. Check SIM PIN
        val pinResp = sendCommand("AT+CPIN?", timeoutMs = 2000)
        if (pinResp.raw.contains("SIM PIN", ignoreCase = true)) {
            if (config.simPin.isBlank()) {
                throw AtException(HuaweiStickApp.str(R.string.err_pin_required))
            }
            ModemRepository.log("AT: SIM PIN...")
            val unlockResp = sendCommand("AT+CPIN=\"${config.simPin}\"", timeoutMs = 5000)
            if (!unlockResp.containsOk()) {
                throw AtException(HuaweiStickApp.str(R.string.err_pin_wrong, unlockResp.summary()))
            }
            Thread.sleep(1500)
        } else if (pinResp.raw.contains("ERROR", ignoreCase = true)) {
            throw AtException(HuaweiStickApp.str(R.string.err_sim_missing, pinResp.summary()))
        }

        // 4. Query device info, operator, signal, and 2G/3G mode
        val cgmm = sendCommand("AT+CGMM", timeoutMs = 1200)
        val model = cgmm.lines.firstOrNull {
            it.isNotBlank() && !it.equals("OK", ignoreCase = true) && !it.startsWith("AT")
        } ?: "Huawei Stick"

        val cops = sendCommand("AT+COPS?", timeoutMs = 1500)
        val operator = parseCopsOperator(cops.raw)
        val copsNet = parseCopsAct(cops.raw)

        val sysInfo = sendCommand("AT^SYSINFO", timeoutMs = 1200)
        var networkType = parseSysInfo(sysInfo.raw)
        if (networkType.isBlank()) {
            val sysInfoEx = sendCommand("AT^SYSINFOEX", timeoutMs = 1200)
            networkType = parseSysInfoEx(sysInfoEx.raw)
        }
        if (networkType.isBlank()) {
            networkType = copsNet
        }

        val csq = sendCommand("AT+CSQ", timeoutMs = 1200)
        val rssi = parseCsq(csq.raw)

        ModemRepository.updateStatus {
            it.copy(
                modemModel = model,
                operatorName = operator,
                networkType = networkType,
                signalCsq = rssi
            )
        }

        // 5. Configure PDP context (APN)
        val cleanApn = config.apn.replace("\"", "").trim()
        val cgdcont = "AT+CGDCONT=1,\"IP\",\"$cleanApn\""
        val pdpResp = sendCommand(cgdcont, timeoutMs = 3000)
        if (!pdpResp.containsOk()) {
            throw AtException(HuaweiStickApp.str(R.string.err_apn_config, cleanApn, pdpResp.summary()))
        }

        // 6. Dial PPP data connection
        val dialCmd = "ATD${config.dialNumber.ifBlank { "*99#" }}"
        ModemRepository.log("AT >> $dialCmd")
        val dialResult = sendDialAndAwaitConnect(dialCmd, timeoutMs = 20_000, isCancelled = isCancelled)

        return DialResult(
            modemModel = model,
            operatorName = operator,
            networkType = networkType,
            signalCsq = rssi,
            leftoverPppBytes = dialResult
        )
    }

    /**
     * Lightweight status check for a secondary PCUI port while PPP is running on the modem port.
     */
    fun probeAlive(): Boolean {
        port.flushInput()
        return sendCommand("AT", timeoutMs = 800, silent = true).containsOk()
    }

    fun pollLiveRadioStats() {
        val csq = sendCommand("AT+CSQ", timeoutMs = 1000, silent = true)
        val rssi = parseCsq(csq.raw)

        val sysInfo = sendCommand("AT^SYSINFO", timeoutMs = 1000, silent = true)
        var net = parseSysInfo(sysInfo.raw)
        if (net.isBlank()) {
            val cops = sendCommand("AT+COPS?", timeoutMs = 1000, silent = true)
            net = parseCopsAct(cops.raw)
        }

        ModemRepository.updateStatus { st ->
            st.copy(
                signalCsq = rssi ?: st.signalCsq,
                networkType = net.ifBlank { st.networkType }
            )
        }
    }

    private data class AtResponse(val raw: String, val lines: List<String>) {
        fun containsOk(): Boolean = lines.any { it.equals("OK", ignoreCase = true) }
        fun summary(): String = lines.filter { it.isNotBlank() }.joinToString(" | ").ifEmpty { "-" }
    }

    private fun sendCommand(cmd: String, timeoutMs: Int, silent: Boolean = false): AtResponse {
        if (!silent) ModemRepository.log("AT >> $cmd")
        val bytes = "$cmd\r".toByteArray(StandardCharsets.US_ASCII)
        val written = port.write(bytes, bytes.size, timeoutMs = 1000)
        if (written <= 0) {
            return AtResponse("", emptyList())
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        val acc = StringBuilder()
        val buf = ByteArray(1024)

        while (System.currentTimeMillis() < deadline) {
            val n = port.read(buf, timeoutMs = 150)
            if (n > 0) {
                acc.append(String(buf, 0, n, StandardCharsets.US_ASCII))
                val text = acc.toString()
                val lines = text.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                if (lines.any {
                        it.equals("OK", ignoreCase = true) ||
                            it.equals("ERROR", ignoreCase = true) ||
                            it.startsWith("+CME ERROR", ignoreCase = true) ||
                            it.startsWith("+CMS ERROR", ignoreCase = true) ||
                            it.equals("NO CARRIER", ignoreCase = true)
                    }
                ) {
                    if (!silent) ModemRepository.log("AT << ${lines.joinToString(" | ")}")
                    return AtResponse(text, lines)
                }
            }
        }

        val text = acc.toString()
        val lines = text.split('\r', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (!silent && lines.isNotEmpty()) {
            ModemRepository.log("AT << ${lines.joinToString(" | ")}")
        }
        return AtResponse(text, lines)
    }

    private fun sendDialAndAwaitConnect(
        dialCmd: String,
        timeoutMs: Int,
        isCancelled: () -> Boolean
    ): ByteArray {
        val cmdBytes = "$dialCmd\r".toByteArray(StandardCharsets.US_ASCII)
        val written = port.write(cmdBytes, cmdBytes.size, timeoutMs = 1500)
        if (written <= 0) {
            throw AtException(HuaweiStickApp.str(R.string.err_dial_send, dialCmd))
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        val rawBuffer = java.io.ByteArrayOutputStream()
        val readBuf = ByteArray(2048)

        while (System.currentTimeMillis() < deadline && !isCancelled()) {
            val n = port.read(readBuf, timeoutMs = 200)
            if (n > 0) {
                rawBuffer.write(readBuf, 0, n)
                val allBytes = rawBuffer.toByteArray()

                val textSoFar = String(allBytes, StandardCharsets.ISO_8859_1)
                val connectIdx = textSoFar.indexOf("CONNECT", ignoreCase = true)
                if (connectIdx >= 0) {
                    var lineEnd = connectIdx
                    while (lineEnd < allBytes.size &&
                        allBytes[lineEnd] != '\r'.code.toByte() &&
                        allBytes[lineEnd] != '\n'.code.toByte()
                    ) {
                        lineEnd++
                    }
                    var afterConnect = lineEnd
                    while (afterConnect < allBytes.size &&
                        (allBytes[afterConnect] == '\r'.code.toByte() ||
                            allBytes[afterConnect] == '\n'.code.toByte())
                    ) {
                        afterConnect++
                    }
                    val connectLine = String(
                        allBytes,
                        connectIdx,
                        (lineEnd - connectIdx).coerceAtLeast(0),
                        StandardCharsets.US_ASCII
                    ).trim()
                    ModemRepository.log("AT << $connectLine")

                    return if (afterConnect < allBytes.size) {
                        allBytes.copyOfRange(afterConnect, allBytes.size)
                    } else {
                        ByteArray(0)
                    }
                }

                if (textSoFar.contains("NO CARRIER", ignoreCase = true) ||
                    textSoFar.contains("BUSY", ignoreCase = true) ||
                    textSoFar.contains("ERROR", ignoreCase = true)
                ) {
                    val errText = textSoFar.trim().replace("\r", " ").replace("\n", " ")
                    ModemRepository.log("AT << $errText")
                    throw AtException(HuaweiStickApp.str(R.string.err_dial_rejected, errText))
                }
            }
        }

        if (isCancelled()) {
            throw AtException(HuaweiStickApp.str(R.string.err_cancelled))
        }
        throw AtException(HuaweiStickApp.str(R.string.err_dial_timeout))
    }

    private fun parseCopsOperator(raw: String): String {
        val quoteStart = raw.indexOf('"')
        val quoteEnd = if (quoteStart >= 0) raw.indexOf('"', quoteStart + 1) else -1
        return if (quoteStart >= 0 && quoteEnd > quoteStart) {
            raw.substring(quoteStart + 1, quoteEnd)
        } else {
            ""
        }
    }

    private fun parseCopsAct(raw: String): String {
        val match = Regex("\\+COPS:\\s*\\d+,\\d+,\"[^\"]*\",(\\d+)").find(raw) ?: return ""
        return when (match.groupValues[1].toIntOrNull()) {
            0, 1 -> "2G (GSM)"
            2 -> "3G (WCDMA)"
            3 -> "2G (EDGE)"
            4 -> "3G (HSDPA)"
            5 -> "3G (HSUPA)"
            6 -> "3G (HSPA)"
            7 -> "4G (LTE)"
            else -> ""
        }
    }

    private fun parseSysInfo(raw: String): String {
        // ^SYSINFO:<srv_status>,<srv_domain>,<roam_status>,<sys_mode>,<sim_state>[,<reserve>,<sys_submode>]
        val match = Regex("\\^SYSINFO:\\s*([^\\r\\n]+)").find(raw) ?: return ""
        val parts = match.groupValues[1].split(',').map { it.trim().toIntOrNull() }
        val sysMode = parts.getOrNull(3) ?: return ""
        val subMode = parts.getOrNull(6)

        val subLabel = when (subMode) {
            1 -> "2G (GSM)"
            2 -> "2G (GPRS)"
            3 -> "2G (EDGE)"
            4 -> "3G (WCDMA)"
            5 -> "3G (HSDPA)"
            6 -> "3G (HSUPA)"
            7 -> "3G (HSPA)"
            8 -> "3G (TD-SCDMA)"
            9 -> "3G (HSPA+)"
            else -> ""
        }
        if (subLabel.isNotEmpty()) return subLabel

        return when (sysMode) {
            3 -> "2G (GSM/GPRS)"
            5, 15 -> "3G (WCDMA)"
            17 -> "4G (LTE)"
            else -> ""
        }
    }

    private fun parseSysInfoEx(raw: String): String {
        // ^SYSINFOEX:...,<sysmode>,<sysmode_name>,<submode>,<submode_name>
        val match = Regex("\\^SYSINFOEX:\\s*([^\\r\\n]+)").find(raw) ?: return ""
        val parts = match.groupValues[1].split(',').map { it.trim().trim('"') }
        val sysName = parts.getOrNull(6).orEmpty()
        val subName = parts.getOrNull(8).orEmpty()
        val combined = subName.ifBlank { sysName }
        return when {
            combined.contains("LTE", ignoreCase = true) -> "4G ($combined)"
            combined.contains("HSPA", ignoreCase = true) ||
                combined.contains("HSDPA", ignoreCase = true) ||
                combined.contains("HSUPA", ignoreCase = true) ||
                combined.contains("WCDMA", ignoreCase = true) ||
                combined.contains("UMTS", ignoreCase = true) -> "3G ($combined)"
            combined.contains("EDGE", ignoreCase = true) ||
                combined.contains("GPRS", ignoreCase = true) ||
                combined.contains("GSM", ignoreCase = true) -> "2G ($combined)"
            else -> ""
        }
    }

    private fun parseCsq(raw: String): Int? {
        val match = Regex("\\+CSQ:\\s*(\\d+),").find(raw) ?: return null
        val csq = match.groupValues[1].toIntOrNull() ?: return null
        return if (csq == 99) null else csq
    }
}
