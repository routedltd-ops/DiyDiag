package com.diydiag.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * In-app updates. Every cloud build is published as a GitHub release ("build-N")
 * with the APK attached. We compare N with this app's version number.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/routedltd-ops/DiyDiag/releases/latest"

    data class Release(val build: Int, val apkUrl: String, val notes: String)

    fun installedBuild(ctx: Context): Int =
        PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0)).toInt()

    /** Latest published build, or null if GitHub can't be reached. */
    fun latest(): Release? {
        val c = URL(LATEST).openConnection() as HttpURLConnection
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.connectTimeout = 10000; c.readTimeout = 10000
        try {
            if (c.responseCode != 200) return null
            val j = JSONObject(c.inputStream.bufferedReader().readText())
            val build = j.getString("tag_name").removePrefix("build-").toIntOrNull() ?: return null
            val assets = j.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk")) return Release(build, a.getString("browser_download_url"), j.optString("body"))
            }
            return null
        } finally { c.disconnect() }
    }

    /** Downloads the APK into the app's cache, reporting progress 0-100. */
    fun download(ctx: Context, url: String, progress: (Int) -> Unit): File {
        val out = File(ctx.cacheDir, "DiyDiag-update.apk")
        var link = url
        var c: HttpURLConnection
        var hops = 0
        while (true) { // GitHub redirects the download to its file server
            c = URL(link).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000; c.readTimeout = 30000
            val code = c.responseCode
            if (code in 300..399 && hops++ < 5) { link = c.getHeaderField("Location"); c.disconnect(); continue }
            if (code != 200) throw Exception("Download failed (HTTP $code)")
            break
        }
        val total = c.contentLengthLong
        c.inputStream.use { input ->
            out.outputStream().use { o ->
                val buf = ByteArray(16384); var done = 0L; var n: Int
                while (input.read(buf).also { n = it } > 0) {
                    o.write(buf, 0, n); done += n
                    if (total > 0) progress((done * 100 / total).toInt())
                }
            }
        }
        c.disconnect()
        return out
    }

    /**
     * Hands the APK to Android's installer. Returns false if the user first needs to
     * allow DIYDIAG to install apps (we open that settings page for them).
     */
    fun install(ctx: Context, apk: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return false
        }
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apk)
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
        return true
    }
}
