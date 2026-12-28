package com.rocketgod.mayhem.platform

import android.content.Context
import android.os.Build
import android.util.Log
import com.rocketgod.mayhem.BuildConfig
import com.rocketgod.mayhem.core.Radio
import com.rocketgod.mayhem.core.platform.AppPaths
import com.rocketgod.mayhem.core.platform.BuildInfo
import com.rocketgod.mayhem.core.platform.CorePlatformServices
import com.rocketgod.mayhem.core.platform.DeviceInfo
import com.rocketgod.mayhem.core.platform.KeyValueStore
import com.rocketgod.mayhem.core.platform.LogSink

/** The Android side of the shared core's platform seams. Installed once from MainActivity. */
class AndroidPlatform(private val context: Context) : CorePlatformServices {
    override val log = LogSink { tag, message -> Log.i(tag, message) }
    override val build = BuildInfo(BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, BuildConfig.GIT_SHA, BuildConfig.INCLUDE_TROLL)
    override val device = DeviceInfo(
        "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
        "${Build.MANUFACTURER} ${Build.MODEL}",
        Build.SUPPORTED_ABIS.firstOrNull() ?: "?",
    )
    override val paths = AppPaths(context.filesDir, context.cacheDir, context.getExternalFilesDir(null))
    override val radio = AndroidRadioControl()
    override val radioFacts = AndroidRadioFacts()
    override val apps = AndroidAppState()

    override val audio = AndroidAudioOutputs(context)

    override val threads = AndroidThreads()

    override fun radioLabel(): String = Radio.label.ifEmpty { "none attached" }

    override fun keyValue(name: String): KeyValueStore =
        AndroidKeyValueStore(context.getSharedPreferences(name, Context.MODE_PRIVATE))
}
