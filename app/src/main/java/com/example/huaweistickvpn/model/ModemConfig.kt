package com.example.huaweistickvpn.model

import android.content.Context

data class ModemConfig(
    val apn: String = "internet",
    val dialNumber: String = "*99#",
    val username: String = "",
    val password: String = "",
    val simPin: String = "",
    val mtu: Int = 1500,
    val customDns1: String = "",
    val customDns2: String = "",
    val forceInterfaceIndex: Int = -1 // -1 = Auto-detect
) {
    companion object {
        private const val PREFS = "huawei_stick_vpn_prefs"

        fun load(context: Context): ModemConfig {
            val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return ModemConfig(
                apn = p.getString("apn", "internet") ?: "internet",
                dialNumber = p.getString("dialNumber", "*99#") ?: "*99#",
                username = p.getString("username", "") ?: "",
                password = p.getString("password", "") ?: "",
                simPin = p.getString("simPin", "") ?: "",
                mtu = p.getInt("mtu", 1500).coerceIn(576, 1500),
                customDns1 = p.getString("customDns1", "") ?: "",
                customDns2 = p.getString("customDns2", "") ?: "",
                forceInterfaceIndex = p.getInt("forceInterfaceIndex", -1)
            )
        }

        fun save(context: Context, config: ModemConfig) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString("apn", config.apn.trim())
                .putString("dialNumber", config.dialNumber.trim().ifEmpty { "*99#" })
                .putString("username", config.username)
                .putString("password", config.password)
                .putString("simPin", config.simPin.trim())
                .putInt("mtu", config.mtu.coerceIn(576, 1500))
                .putString("customDns1", config.customDns1.trim())
                .putString("customDns2", config.customDns2.trim())
                .putInt("forceInterfaceIndex", config.forceInterfaceIndex)
                .apply()
        }
    }
}
