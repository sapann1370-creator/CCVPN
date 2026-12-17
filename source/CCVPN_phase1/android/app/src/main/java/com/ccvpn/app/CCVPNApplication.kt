package com.ccvpn.app

import android.app.Application
import android.os.Build
import android.util.Log
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.setup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

class CCVPNApplication : Application() {
    companion object {
        @Volatile var libboxReady: Boolean = false
            private set
        @Volatile var libboxInitError: String? = null
            private set

        private val setupResult = CompletableDeferred<Unit>()

        suspend fun awaitLibboxReady(): Boolean {
            return try {
                setupResult.await()
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
    }

    private val setupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        filesDir.mkdirs()
        cacheDir.mkdirs()
        val workingDirectory = getExternalFilesDir(null) ?: filesDir
        workingDirectory.mkdirs()

        setupScope.launch {
            try {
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
                            put("os", "Android " + Build.VERSION.RELEASE)
                            put("sdk", Build.VERSION.SDK_INT)
                            put("manufacturer", Build.MANUFACTURER)
                            put("model", Build.MODEL)
                        }.toString()
                    )
                )
                libboxReady = true
                libboxInitError = null
                setupResult.complete(Unit)
            } catch (error: Throwable) {
                libboxReady = false
                libboxInitError = error.message ?: error.javaClass.simpleName
                Log.e("CCVPN", "sing-box runtime initialization failed: " + error.javaClass.simpleName)
                setupResult.completeExceptionally(error)
            }
        }
    }
}
