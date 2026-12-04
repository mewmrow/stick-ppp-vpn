package com.example.huaweistickvpn

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.annotation.StringRes
import com.example.huaweistickvpn.util.LocaleHelper
import com.google.android.material.color.DynamicColors

class HuaweiStickApp : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(LocaleHelper.wrap(base))
    }

    override fun onCreate() {
        super.onCreate()
        localizedContext = LocaleHelper.wrap(this)
        DynamicColors.applyToActivitiesIfAvailable(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        localizedContext = LocaleHelper.wrap(this)
    }

    companion object {
        @Volatile
        private var localizedContext: Context? = null

        fun str(@StringRes resId: Int, vararg args: Any): String {
            val ctx = localizedContext ?: return resId.toString()
            return if (args.isEmpty()) ctx.getString(resId) else ctx.getString(resId, *args)
        }
    }
}
