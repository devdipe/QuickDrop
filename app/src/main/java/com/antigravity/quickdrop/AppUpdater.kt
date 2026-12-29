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
    val assetApiUrl: String,
    val browserDownloadUrl: String,
    val sizeBytes: Long
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseInfo) : UpdateCheckResult()
    data class UpToDate(val currentVersion: String) : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

object AppUpdater {

    private const val REPO = "devdipe/antigravity-workspace"
    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/$REPO/releases/latest"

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

    fun checkLatest(context: Context): UpdateCheckResult {
        val token = Prefs.getGitHubToken(context)
        val reqBuilder = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "QuickDrop/${BuildConfig.VERSION_NAME}")
        if (token.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer $token")
        }

        return try {
            client.newCall(reqBuilder.build()).execute().use { resp ->
                when (resp.code) {
                    401 -> return UpdateCheckResult.Error("Неверный или истёкший токен GitHub")
                    403 -> return UpdateCheckResult.Error("Нет доступа к репо (проверь токен Contents: Read)")
                    404 -> return if (token.isBlank()) {
                        UpdateCheckResult.Error("Репозиторий приватный — вставь GitHub-токен ниже")
                    } else {
                        UpdateCheckResult.Error("Релизов на GitHub пока нет")
                    }
                    !in 200..299 -> return UpdateCheckResult.Error("GitHub вернул HTTP ${resp.code}")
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
                var apkApiUrl = ""
                var apkBrowserUrl = ""
                var apkSize = 0L
                if (assets != null) {
                    for (i in 0 until assets.length()) {
                        val a = assets.optJSONObject(i) ?: continue
                        val name = a.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            apkApiUrl = a.optString("url")
                            apkBrowserUrl = a.optString("browser_download_url")
                            apkSize = a.optLong("size", 0L)
                            break
                        }
                    }
                }

                if (apkApiUrl.isBlank() && apkBrowserUrl.isBlank()) {
                    return UpdateCheckResult.Error("В релизе $tag не найден APK файл")
                }

                UpdateCheckResult.UpdateAvailable(
                    ReleaseInfo(
                        tagName = tag,
                        versionName = remoteVersion,
                        assetApiUrl = apkApiUrl,
                        browserDownloadUrl = apkBrowserUrl,
                        sizeBytes = apkSize
                    )
                )
            }
        } catch (e: Exception) {
            UpdateCheckResult.Error("Ошибка проверки: ${e.message ?: "нет сети"}")
        }
    }

    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        onProgress: (percent: Int) -> Unit
    ): File {
        val token = Prefs.getGitHubToken(context)
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        // Clean previous APKs
        updatesDir.listFiles()?.forEach { it.delete() }
        val target = File(updatesDir, "QuickDrop-${release.versionName}.apk")

        val downloadUrl = if (token.isNotBlank() && release.assetApiUrl.isNotBlank()) {
            // Request presigned redirect without forwarding Authorization to S3
            val apiReq = Request.Builder()
                .url(release.assetApiUrl)
                .header("Accept", "application/octet-stream")
                .header("Authorization", "Bearer $token")
                .header("User-Agent", "QuickDrop/${BuildConfig.VERSION_NAME}")
                .build()
            noRedirectClient.newCall(apiReq).execute().use { resp ->
                if (resp.code in 300..399) {
                    resp.header("Location")
                        ?: throw IllegalStateException("Нет ссылки редиректа на APK")
                } else if (resp.isSuccessful) {
                    // Direct body returned without redirect
                    val body = resp.body ?: throw IllegalStateException("Пустой APK")
                    val total = body.contentLength().takeIf { it > 0 } ?: release.sizeBytes
                    saveWithProgress(body.byteStream(), target, total, onProgress)
                    return target
                } else {
                    throw IllegalStateException("Ошибка загрузки APK (HTTP ${resp.code})")
                }
            }
        } else {
            release.browserDownloadUrl
        }

        val cdnReq = Request.Builder()
            .url(downloadUrl)
            .header("User-Agent", "QuickDrop/${BuildConfig.VERSION_NAME}")
            .build()

        client.newCall(cdnReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("Не удалось скачать APK (HTTP ${resp.code})")
            }
            val body = resp.body ?: throw IllegalStateException("Пустой APK")
            val total = body.contentLength().takeIf { it > 0 } ?: release.sizeBytes
            saveWithProgress(body.byteStream(), target, total, onProgress)
        }
        return target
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
