package com.antigravity.quickdrop

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val versionName: String,
    val downloadUrl: String,
    val sizeBytes: Long = 0L
)

data class DownloadedApk(
    val file: File,
    val versionName: String
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

object AppUpdater {

    private const val REPO = "devdipe/QuickDrop"
    private const val LATEST_WEB_URL = "https://github.com/$REPO/releases/latest"
    private const val LATEST_API_URL = "https://api.github.com/repos/$REPO/releases/latest"
    private const val APK_ASSET_NAME = "QuickDrop.apk"

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val noRedirectClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    fun checkLatest(): UpdateCheckResult {
        // Primary: follow /releases/latest redirect (no API rate limits)
        try {
            val tag = fetchLatestTagFromRedirect()
            if (!tag.isNullOrBlank()) {
                val remoteVersion = tag.removePrefix("v").removePrefix("V").trim()
                if (remoteVersion.isNotBlank()) {
                    if (compareVersions(remoteVersion, BuildConfig.VERSION_NAME) <= 0) {
                        return UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME)
                    }
                    val apkUrl = "https://github.com/$REPO/releases/download/$tag/$APK_ASSET_NAME"
                    return UpdateCheckResult.UpdateAvailable(
                        ReleaseInfo(
                            tagName = tag,
                            versionName = remoteVersion,
                            downloadUrl = apkUrl
                        )
                    )
                }
            }
        } catch (_: Exception) {
            // Fall through to REST API fallback
        }

        // Fallback: public GitHub REST API
        return try {
            val req = Request.Builder()
                .url(LATEST_API_URL)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "QuickDrop/${BuildConfig.VERSION_NAME}")
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return UpdateCheckResult.Error("Не удалось проверить обновления (HTTP ${resp.code})")
                }
                val body = resp.body?.string()
                    ?: return UpdateCheckResult.Error("Пустой ответ от GitHub")
                val json = JSONObject(body)
                val tag = json.optString("tag_name").trim()
                val remoteVersion = tag.removePrefix("v").removePrefix("V").trim()
                if (remoteVersion.isBlank()) {
                    return UpdateCheckResult.Error("Не удалось определить версию релиза")
                }
                if (compareVersions(remoteVersion, BuildConfig.VERSION_NAME) <= 0) {
                    return UpdateCheckResult.UpToDate(BuildConfig.VERSION_NAME)
                }

                val assets = json.optJSONArray("assets")
                var apkUrl = ""
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        if (a.optString("name").endsWith(".apk", ignoreCase = true)) {
                            apkUrl = a.optString("browser_download_url")
                            apkSize = a.optLong("size", 0L)
                            break
                        }
                    }
                }
                if (apkUrl.isBlank()) {
                    apkUrl = "https://github.com/$REPO/releases/download/$tag/$APK_ASSET_NAME"
                }

                UpdateCheckResult.UpdateAvailable(
                    ReleaseInfo(
                        tagName = tag,
                        versionName = remoteVersion,
                        downloadUrl = apkUrl,
                        sizeBytes = apkSize
                    )
                )
            }
        } catch (e: Exception) {
            UpdateCheckResult.Error("Ошибка проверки: ${e.message ?: "нет сети"}")
        }
    }

    private fun fetchLatestTagFromRedirect(): String? {
        val req = Request.Builder()
            .url(LATEST_WEB_URL)
            .header("User-Agent", "QuickDrop/${BuildConfig.VERSION_NAME}")
            .build()
        return noRedirectClient.newCall(req).execute().use { resp ->
            val loc = resp.header("Location") ?: return null
            Regex("/releases/tag/([^/?#]+)").find(loc)?.groupValues?.get(1)
        }
    }

    fun findDownloadedApk(context: Context): DownloadedApk? {
        val updatesDir = File(context.cacheDir, "updates")
        if (!updatesDir.exists()) return null

        val files = updatesDir.listFiles() ?: return null
        val versionRegex = Regex("^QuickDrop-(.+)\\.apk$")
        var best: DownloadedApk? = null

        for (file in files) {
            if (!file.isFile) continue
            // Clean up leftover partial downloads older than current check only if empty
            if (file.name.endsWith(".part")) continue
            val match = versionRegex.find(file.name) ?: continue
            val ver = match.groupValues[1]
            if (file.length() <= 1024L || compareVersions(ver, BuildConfig.VERSION_NAME) <= 0) {
                file.delete()
                continue
            }
            if (best == null || compareVersions(ver, best.versionName) > 0) {
                best = DownloadedApk(file, ver)
            }
        }
        return best
    }

    fun clearDownloadedApks(context: Context) {
        val updatesDir = File(context.cacheDir, "updates")
        if (!updatesDir.exists()) return
        updatesDir.listFiles()?.forEach { it.delete() }
    }

    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (percent: Int) -> Unit
    ): File {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { it.delete() }
        val target = File(updatesDir, "QuickDrop-${release.versionName}.apk")
        val partFile = File(updatesDir, "QuickDrop-${release.versionName}.apk.part")

        val req = Request.Builder()
            .url(release.downloadUrl)
            .header("User-Agent", "QuickDrop/${BuildConfig.VERSION_NAME}")
            .build()

        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Не удалось скачать APK (HTTP ${resp.code})")
                }
                val body = resp.body ?: throw IllegalStateException("Пустой APK")
                val total = body.contentLength().takeIf { it > 0 } ?: release.sizeBytes
                saveWithProgress(body.byteStream(), partFile, total, onProgress)
            }
            if (!partFile.renameTo(target)) {
                partFile.copyTo(target, overwrite = true)
                partFile.delete()
            }
            return target
        } catch (e: Exception) {
            partFile.delete()
            target.delete()
            throw e
        }
    }

    fun installApk(context: Context, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    private fun saveWithProgress(
        input: java.io.InputStream,
        target: File,
        totalBytes: Long,
        onProgress: (Int) -> Unit
    ) {
        val buf = ByteArray(16 * 1024)
        var readTotal = 0L
        var lastPct = -1
        target.outputStream().use { out ->
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                out.write(buf, 0, n)
                readTotal += n
                if (totalBytes > 0L) {
                    val pct = ((readTotal * 100L) / totalBytes).toInt().coerceIn(0, 100)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct)
                    }
                }
            }
            out.flush()
        }
        onProgress(100)
    }

    fun compareVersions(remote: String, local: String): Int {
        val rParts = remote.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val lParts = local.split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val r = rParts.getOrElse(i) { 0 }
            val l = lParts.getOrElse(i) { 0 }
            if (r != l) return r.compareTo(l)
        }
        return 0
    }
}
