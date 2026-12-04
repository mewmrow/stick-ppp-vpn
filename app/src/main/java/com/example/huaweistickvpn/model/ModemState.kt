package com.example.huaweistickvpn.model

import androidx.annotation.StringRes
import com.example.huaweistickvpn.R

enum class ConnectionPhase(@param:StringRes val labelRes: Int) {
    DISCONNECTED(R.string.phase_disconnected),
    WAITING_PERMISSION(R.string.phase_waiting_perm),
    MODE_SWITCHING(R.string.phase_mode_switching),
    INITIALIZING_AT(R.string.phase_init_at),
    DIALING(R.string.phase_dialing),
    PPP_NEGOTIATING(R.string.phase_ppp),
    CONNECTED(R.string.phase_connected),
    ERROR(R.string.phase_error)
}

enum class DetectedModemMode(@param:StringRes val labelRes: Int) {
    NONE(R.string.mode_none),
    MASS_STORAGE(R.string.mode_mass_storage),
    STICK_SERIAL(R.string.mode_stick_serial),
    HILINK_ETHERNET(R.string.mode_hilink)
}

data class ModemStatus(
    val phase: ConnectionPhase = ConnectionPhase.DISCONNECTED,
    val modemMode: DetectedModemMode = DetectedModemMode.NONE,
    val deviceName: String = "",
    val vidPid: String = "",
    val modemModel: String = "",
    val operatorName: String = "",
    val networkType: String = "",
    val signalCsq: Int? = null,
    val localIp: String = "",
    val dnsServers: List<String> = emptyList(),
    val rxBytes: Long = 0L,
    val txBytes: Long = 0L,
    val rxBps: Long = 0L,
    val txBps: Long = 0L,
    val lastError: String = "",
    val interfaceSummary: String = ""
)
