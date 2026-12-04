package com.example.huaweistickvpn.util

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import java.util.Locale

object LocaleHelper {

    fun resolveAppLocale(): Locale {
        val sysConfig = Resources.getSystem().configuration
        val sysLocale = if (!sysConfig.locales.isEmpty) sysConfig.locales.get(0) else Locale.getDefault()
        val lang = sysLocale.language.lowercase(Locale.ROOT)
        return if (lang == "ru" || lang == "be" || lang == "uk") {
            Locale.forLanguageTag("ru")
        } else {
            Locale.ENGLISH
        }
    }

    fun wrap(context: Context): Context {
        val target = resolveAppLocale()
        Locale.setDefault(target)
        val config = Configuration(context.resources.configuration)
        config.setLocale(target)
        config.setLayoutDirection(target)
        return context.createConfigurationContext(config)
    }
}
