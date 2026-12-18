package com.shadowwar

import android.app.Application
import android.util.Log
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions

class ShadowWarApp : Application() {
    override fun onCreate() {
        super.onCreate()

        try {
            val options = SetupOptions().apply {
                basePath = filesDir.absolutePath
                workingPath = (getExternalFilesDir(null) ?: filesDir).absolutePath
                tempPath = cacheDir.absolutePath
                logMaxLines = 3000
                debug = BuildConfig.DEBUG
                appVersion = BuildConfig.VERSION_CODE.toString()
                appMarketingVersion = BuildConfig.VERSION_NAME
            }

            Libbox.setup(options)
            Log.i("ShadowWar", "libbox initialized")
        } catch (e: Exception) {
            Log.e("ShadowWar", "libbox initialization failed", e)
        }
    }
}
