package com.example.huaweistickvpn.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ModemRepository {
    private val _status = MutableStateFlow(ModemStatus())
    val status: StateFlow<ModemStatus> = _status.asStateFlow()

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun updateStatus(transform: (ModemStatus) -> ModemStatus) {
        _status.update(transform)
    }

    fun log(message: String) {
        val line = "[${timeFormat.format(Date())}] $message"
        _logs.update { current ->
            val next = if (current.size >= 250) current.drop(current.size - 249) else current
            next + line
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }
}
