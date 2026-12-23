package com.snapfetch.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class AppReleaseInfo(
    val versionName: String,
    val downloadUrl: String,
    val releaseNotes: String
)

object AppUpdater {
    private const val LATEST_API =
        "https://api.github.com/repos/Galaxy-A20-KernelsuNext/SnapFetch/releases/latest"

    fun currentVersion(context: Context): String {
        return runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "1.0.0"
        }.getOrDefault("1.0.0")
    }

    suspend fun checkLatestRelease(context: Context): AppReleaseInfo? = withContext(Dispatchers.IO) {
        val client = DownloaderImpl.clientOrNull() ?: OkHttpClient()
        val req = Request.Builder()
            .url(LATEST_API)
            .addHeader("Accept", "application/vnd.github+json")
            .build()

        runCatching {
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@withContext null
                val json = JSONObject(res.body?.string().orEmpty())
                val tag = json.optString("tag_name").removePrefix("v").trim()
                if (tag.isBlank() || !isNewerVersion(tag, currentVersion(context))) {
                    return@withContext null
                }

                val assets = json.optJSONArray("assets") ?: return@withContext null
                val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
                var matchedUrl = ""
                var fallbackApkUrl = ""

                for (i in 0 until assets.length()) {
                    val obj = assets.getJSONObject(i)
                    val name = obj.optString("name")
                    val dlUrl = obj.optString("browser_download_url")
                    if (name.endsWith(".apk", true)) {
                        if (fallbackApkUrl.isBlank()) fallbackApkUrl = dlUrl
                        if (primaryAbi.isNotBlank() && name.contains(primaryAbi, true)) {
                            matchedUrl = dlUrl
                            break
                        }
                    }
                }

                val finalUrl = matchedUrl.ifBlank { fallbackApkUrl }
                if (finalUrl.isBlank()) return@withContext null

                AppReleaseInfo(
                    versionName = tag,
                    downloadUrl = finalUrl,
                    releaseNotes = json.optString("body").take(300)
                )
            }
        }.getOrNull()
    }

    suspend fun downloadAndInstallApk(
        context: Context,
        apkUrl: String,
        onProgress: (Int) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        val client = DownloaderImpl.clientOrNull() ?: OkHttpClient()
        val outFile = File(context.cacheDir, "snapfetch_update.apk")
        val ok = runCatching {
            val req = Request.Builder().url(apkUrl).build()
            client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) return@withContext false
                val body = res.body ?: return@withContext false
                val total = body.contentLength()
                var readSum = 0L
                body.byteStream().use { inp ->
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(16 * 1024)
                        var n: Int
                        while (inp.read(buf).also { n = it } != -1) {
                            out.write(buf, 0, n)
                            readSum += n
                            if (total > 0) {
                                onProgress(((readSum * 100) / total).toInt().coerceIn(0, 100))
                            }
                        }
                    }
                }
            }
            outFile.exists() && outFile.length() > 100_000L
        }.getOrDefault(false)

        if (!ok) return@withContext false

        withContext(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !context.packageManager.canRequestPackageInstalls()
            ) {
                val permIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(permIntent)
            } else {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.provider", outFile)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(installIntent)
            }
        }
        true
    }

    private fun isNewerVersion(remote: String, local: String): Boolean {
        val rParts = remote.split(".").map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val lParts = local.split(".").map { it.filter { c -> c.isDigit() }.toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r > l) return true
            if (r < l) return false
        }
        return false
    }
}
