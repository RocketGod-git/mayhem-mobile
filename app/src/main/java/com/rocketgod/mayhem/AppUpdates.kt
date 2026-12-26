package com.rocketgod.mayhem

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Update check run at launch: one path, no Google.
 *
 * The check only ever reads the public GitHub release feed, so it needs no Play Services and no Google
 * account, and it never triggers a sign-in. UPDATE then opens where the install came from: a Play-installed
 * build goes to its own Play listing (where the user, signed in or not, updates at their leisure), a sideload
 * to the GitHub release page. Play policy forbids a Play app from fetching and installing its own APK, which
 * is why the button opens the store rather than the APK for a Play install.
 *
 * Earlier builds used Play's in-app update API for Play installs; on a device with no signed-in Google account
 * that call made the Play Store foreground a login prompt on every launch, so it is gone.
 *
 * [skip] remembers the exact version that was declined, so Skip silences that one and nothing else — the next
 * release asks again.
 */
object AppUpdates {
    private const val REPO = "RocketGod-git/mayhem-mobile"
    private const val PREFS = "mayhem"
    private const val KEY_SKIPPED = "update_skipped"

    data class Available(
        /** What is installed now, e.g. "0.4.0 (4)". */
        val current: String,
        /** What is on offer: the version name from the GitHub release. */
        val offered: String,
        /** True when Play serves this install, so UPDATE opens the Play listing rather than the release page. */
        val fromPlay: Boolean,
        /** The release page to open for a sideload. */
        val url: String? = null,
    )

    private val _available = MutableStateFlow<Available?>(null)
    val available: StateFlow<Available?> = _available.asStateFlow()

    private fun currentLabel() = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

    /** com.android.vending means Play installed it, including from a test track. */
    private fun installedByPlay(ctx: Context): Boolean = runCatching {
        val installer =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
                ctx.packageManager.getInstallSourceInfo(ctx.packageName).installingPackageName
            else
                @Suppress("DEPRECATION") ctx.packageManager.getInstallerPackageName(ctx.packageName)
        installer == "com.android.vending"
    }.getOrDefault(false)

    /** Call once per launch. Never blocks the UI, needs no Google account; the dialog appears only if something is newer. */
    fun check(ctx: Context) {
        val fromPlay = installedByPlay(ctx)
        if (fromPlay) { Diag.log("updates: installed from Play, which updates it"); return }
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                val c = (URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection)
                c.connectTimeout = 8000; c.readTimeout = 8000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                val body = c.inputStream.bufferedReader().use { it.readText() }
                c.disconnect()
                JSONObject(body)
            }.onSuccess { j ->
                // The release workflow publishes a rolling "latest" tag, so compare the version NAME it carries
                // rather than the tag, which never changes.
                val name = j.optString("name")
                val tag = j.optString("tag_name")
                val offered = Regex("v?\\d+\\.\\d+\\.\\d+").find(name)?.value ?: tag
                val url = j.optString("html_url").ifEmpty { "https://github.com/$REPO/releases" }
                if (!isNewer(offered, BuildConfig.VERSION_NAME)) {
                    Diag.log("updates: GitHub release is $offered, installed is ${BuildConfig.VERSION_NAME}")
                    return@onSuccess
                }
                if (skipped(ctx) == offered) {
                    Diag.log("updates: $offered was skipped, staying quiet")
                    return@onSuccess
                }
                _available.value = Available(currentLabel(), offered, fromPlay, url)
                Diag.log("updates: GitHub has $offered, installed is ${BuildConfig.VERSION_NAME}")
            }.onFailure { e -> Diag.log("updates: GitHub check failed — ${e.message}") }
        }
    }

    /** UPDATE: open the Play listing for a Play install, or the release page for a sideload. */
    fun start(activity: Activity) {
        val a = _available.value ?: return
        val target = if (a.fromPlay) "market://details?id=${activity.packageName}" else (a.url ?: "https://github.com/$REPO/releases")
        runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target))) }
            .onFailure { e ->
                Diag.log("updates: could not open $target — ${e.message}")
                // market:// needs the Play app; fall back to the web listing when it is missing
                if (a.fromPlay) runCatching {
                    activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=${activity.packageName}")))
                }.onFailure { e2 -> Diag.log("updates: could not open the web listing — ${e2.message}") }
            }
        _available.value = null
    }

    /** SKIP: silence this one build, ask again on the next. */
    fun skip(ctx: Context) {
        val a = _available.value ?: return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SKIPPED, a.offered).apply()
        Diag.log("updates: skipped ${a.offered}")
        _available.value = null
    }

    fun dismiss() { _available.value = null }

    // numbered parts compared as numbers ("0.9.100" > "0.9.98"); anything unreadable is never offered
    internal fun isNewer(offered: String, installed: String): Boolean {
        val num = Regex("\\d+(\\.\\d+)*")
        val a = num.find(offered)?.value?.split('.')?.map { it.toBigInteger() } ?: return false
        val b = num.find(installed)?.value?.split('.')?.map { it.toBigInteger() } ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val c = (a.getOrNull(i) ?: java.math.BigInteger.ZERO).compareTo(b.getOrNull(i) ?: java.math.BigInteger.ZERO)
            if (c != 0) return c > 0
        }
        return false
    }

    private fun skipped(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SKIPPED, null)
}
