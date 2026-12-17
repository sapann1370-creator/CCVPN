package com.ccvpn.app

import android.app.Application
import android.os.Build
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.setup
import org.json.JSONObject

/**
 * Initializes the native sing-box runtime once for this app process.
 * This does not start a proxy or establish a VPN tunnel by itself.
 */
class CCVPNApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val workingDirectory = getExternalFilesDir(null) ?: filesDir
        workingDirectory.mkdirs()
        cacheDir.mkdirs()

        setup(
            SetupOptions(
                basePath = filesDir.absolutePath,
                workingPath = workingDirectory.absolutePath,
                tempPath = cacheDir.absolutePath,
                fixAndroidStack = false,
                commandServerListenPort = 0,
                commandServerSecret = "",
                logMaxLines = 3000,
                debug = BuildConfig.DEBUG,
                crashReportSource = "CCVPN",
                appVersion = BuildConfig.VERSION_CODE.toString(),
                appMarketingVersion = BuildConfig.VERSION_NAME,
                oomKillerEnabled = false,
                oomKillerDisabled = false,
                oomMemoryLimit = 0L,
                powerReportEnabled = false,
                platformMetadata = JSONObject().apply {
                    put("os", "Android")
                    put("sdk", Build.VERSION.SDK_INT)
                    put("manufacturer", Build.MANUFACTURER)
                    put("model", Build.MODEL)
                }.toString()
            )
        )
    }
}
