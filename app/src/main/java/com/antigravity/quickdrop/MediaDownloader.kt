package com.antigravity.quickdrop

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.File
import java.util.concurrent.TimeUnit

data class MediaItem(
    val url: String,
    val extension: String,
    val mimeType: String,
    val audioCandidateUrls: List<String> = emptyList(),
    val headers: Map<String, String> = emptyMap(),
    val detectExtFromContentType: Boolean = false,
    val qualityLabel: String = "",
    val fallbackUrl: String? = null
)

sealed class DownloadResult {
    data class Success(
        val count: Int,
        val firstFileName: String,
        val qualityLabel: String = ""
    ) : DownloadResult()
    data class FolderAccessLost(val message: String) : DownloadResult()
    data class Error(val message: String) : DownloadResult()
}

object MediaDownloader {

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val YT_CONSENT_COOKIE = "CONSENT=YES+cb.20231215-08-p0.en+FX+999"

    @Volatile
    private var newPipeInitialized = false

    private fun ensureNewPipeInit() {
        if (!newPipeInitialized) {
            synchronized(this) {
                if (!newPipeInitialized) {
                    NewPipe.init(NewPipeDownloader(client))
                    newPipeInitialized = true
                }
            }
        }
    }

    fun download(
        context: Context,
        inputUrl: String,
        folderUri: Uri,
        onProgress: (percent: Int, statusText: String) -> Unit = { _, _ -> }
    ): DownloadResult {
        val tree = DocumentFile.fromTreeUri(context, folderUri)
            ?: return DownloadResult.FolderAccessLost("Не удалось открыть папку — подтвердите доступ")

        val canWrite = try {
            tree.canWrite()
        } catch (_: SecurityException) {
            false
        }
        if (!canWrite) {
            return DownloadResult.FolderAccessLost("Доступ к папке сброшен — подтвердите выбор папки")
        }

        onProgress(-1, "Поиск медиа…")

        val items = try {
            resolveMediaItems(inputUrl.trim())
        } catch (e: Exception) {
            return DownloadResult.Error("Ошибка разбора ссылки: ${e.message ?: "неизвестно"}")
        }

        if (items.isEmpty()) {
            return DownloadResult.Error("Не удалось найти фото/видео/GIF по этой ссылке")
        }

        var savedCount = 0
        var firstName = ""
        var firstQuality = ""
        val stamp = System.currentTimeMillis()
        var lastError: String? = null
        val total = items.size

        for ((index, item) in items.withIndex()) {
            val suffix = if (total == 1) "" else "_${index + 1}"
            val itemLabel = if (total == 1) "" else " (${index + 1}/$total)"
            val scopedProgress: (Int, String) -> Unit = { itemPct, text ->
                val overall = if (itemPct < 0) {
                    if (total > 1) (index * 100) / total else -1
                } else {
                    (((index * 100) + itemPct.coerceIn(0, 100)) / total).coerceIn(0, 100)
                }
                onProgress(overall, "$text$itemLabel")
            }

            try {
                if (item.audioCandidateUrls.isNotEmpty()) {
                    val savedName = downloadAndMux(
                        context,
                        tree,
                        item,
                        "quickdrop_$stamp$suffix",
                        scopedProgress
                    )
                    if (savedName != null) {
                        if (firstName.isEmpty()) {
                            firstName = savedName
                            firstQuality = item.qualityLabel
                        }
                        savedCount++
                        continue
                    }
                }

                val singleItem = if (!item.fallbackUrl.isNullOrBlank() && item.audioCandidateUrls.isNotEmpty()) {
                    item.copy(url = item.fallbackUrl, audioCandidateUrls = emptyList(), qualityLabel = "360p")
                } else {
                    item
                }
                val savedName = downloadSingle(
                    context,
                    tree,
                    singleItem,
                    "quickdrop_$stamp$suffix",
                    scopedProgress
                )
                if (savedName != null) {
                    if (firstName.isEmpty()) {
                        firstName = savedName
                        firstQuality = singleItem.qualityLabel
                    }
                    savedCount++
                }
            } catch (e: SecurityException) {
                return DownloadResult.FolderAccessLost("Нет доступа к папке — подтвердите выбор папки")
            } catch (e: Exception) {
                lastError = e.message
            }
        }

        return if (savedCount > 0) {
            onProgress(100, "Готово")
            DownloadResult.Success(savedCount, firstName, firstQuality)
        } else {
            val detail = if (!lastError.isNullOrBlank()) ": $lastError" else ""
            DownloadResult.Error("Не удалось сохранить файл$detail")
        }
    }

    private fun downloadSingle(
        context: Context,
        tree: DocumentFile,
        item: MediaItem,
        baseName: String,
        onProgress: (Int, String) -> Unit
    ): String? {
        val maxAttempts = 3
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            onProgress(0, if (attempt == 1) "Скачивание…" else "Повтор загрузки…")
            var createdDoc: DocumentFile? = null
            try {
                val req = buildRequest(item.url, item.headers)
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        if (isRetryableStatus(resp.code) && attempt < maxAttempts) {
                            sleepBackoff(attempt)
                            return@use
                        }
                        throw IllegalStateException("HTTP ${resp.code}")
                    }
                    val body = resp.body ?: return null
                    val contentType = resp.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
                    val finalExt = if (item.detectExtFromContentType) {
                        extFromMime(contentType) ?: item.extension
                    } else {
                        item.extension
                    }
                    val finalMime = if (item.detectExtFromContentType && !contentType.isNullOrBlank()) {
                        contentType
                    } else {
                        item.mimeType
                    }
                    val fileName = "$baseName.$finalExt"
                    val doc = tree.createFile(finalMime, fileName)
                        ?: throw SecurityException("Нет доступа к выбранной папке")
                    createdDoc = doc
                    val totalBytes = body.contentLength()
                    val out = context.contentResolver.openOutputStream(doc.uri)
                    if (out == null) {
                        try {
                            doc.delete()
                        } catch (_: Exception) {
                        }
                        return null
                    }
                    out.use { stream ->
                        copyStreamWithProgress(body.byteStream(), stream, totalBytes) { pct ->
                            onProgress(pct, "Скачивание…")
                        }
                    }
                    return fileName
                }
            } catch (e: SecurityException) {
                throw e
            } catch (e: java.io.IOException) {
                try {
                    createdDoc?.delete()
                } catch (_: Exception) {
                }
                lastError = e
                if (attempt < maxAttempts) {
                    sleepBackoff(attempt)
                }
            } catch (e: Exception) {
                try {
                    createdDoc?.delete()
                } catch (_: Exception) {
                }
                throw e
            }
        }
        throw lastError ?: IllegalStateException("Сетевая ошибка при скачивании")
    }

    private fun downloadAndMux(
        context: Context,
        tree: DocumentFile,
        item: MediaItem,
        baseName: String,
        onProgress: (Int, String) -> Unit
    ): String? {
        val videoTemp = File.createTempFile("qd_vid_", ".mp4", context.cacheDir)
        val audioTemp = File.createTempFile("qd_aud_", ".m4a", context.cacheDir)
        val outTemp = File.createTempFile("qd_out_", ".mp4", context.cacheDir)
        return try {
            onProgress(0, "Скачивание видео…")
            val videoOk = downloadToFile(item.url, item.headers, videoTemp) { pct ->
                val scaled = if (pct < 0) -1 else (pct * 75) / 100
                onProgress(scaled, "Скачивание видео…")
            }
            if (!videoOk) return null

            var audioOk = false
            for (audioUrl in item.audioCandidateUrls) {
                onProgress(76, "Скачивание звука…")
                if (downloadToFile(audioUrl, item.headers, audioTemp) { pct ->
                        val scaled = if (pct < 0) 80 else 75 + (pct * 17) / 100
                        onProgress(scaled, "Скачивание звука…")
                    }
                ) {
                    audioOk = true
                    break
                }
            }

            val fileToSave = if (audioOk) {
                onProgress(94, "Склейка видео и звука…")
                if (MediaMuxerHelper.muxVideoAndAudio(videoTemp, audioTemp, outTemp)) {
                    outTemp
                } else {
                    videoTemp
                }
            } else {
                videoTemp
            }

            onProgress(97, "Сохранение…")
            val fileName = "$baseName.mp4"
            val doc = tree.createFile("video/mp4", fileName)
                ?: throw SecurityException("Нет доступа к выбранной папке")
            val saveTotal = fileToSave.length()
            try {
                val out = context.contentResolver.openOutputStream(doc.uri)
                if (out == null) {
                    try {
                        doc.delete()
                    } catch (_: Exception) {
                    }
                    return null
                }
                out.use { stream ->
                    fileToSave.inputStream().use { input ->
                        copyStreamWithProgress(input, stream, saveTotal) { pct ->
                            val scaled = if (pct < 0) 98 else 97 + (pct * 3) / 100
                            onProgress(scaled, "Сохранение…")
                        }
                    }
                }
            } catch (e: Exception) {
                try {
                    doc.delete()
                } catch (_: Exception) {
                }
                throw e
            }
            fileName
        } finally {
            videoTemp.delete()
            audioTemp.delete()
            outTemp.delete()
        }
    }

    private fun downloadToFile(
        url: String,
        headers: Map<String, String>,
        target: File,
        onProgress: (Int) -> Unit = {}
    ): Boolean {
        val maxAttempts = 3
        for (attempt in 1..maxAttempts) {
            val req = buildRequest(url, headers)
            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        if (isRetryableStatus(resp.code) && attempt < maxAttempts) {
                            sleepBackoff(attempt)
                            return@use
                        }
                        return false
                    }
                    val body = resp.body ?: return false
                    val totalBytes = body.contentLength()
                    target.outputStream().use { out ->
                        copyStreamWithProgress(body.byteStream(), out, totalBytes, onProgress)
                    }
                    if (target.length() > 0L) return true
                }
            } catch (_: java.io.IOException) {
                target.delete()
                if (attempt < maxAttempts) {
                    sleepBackoff(attempt)
                }
            } catch (_: Exception) {
                target.delete()
                return false
            }
        }
        return false
    }

    private fun copyStreamWithProgress(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        totalBytes: Long,
        onProgress: (Int) -> Unit
    ) {
        val buffer = ByteArray(16 * 1024)
        var bytesRead = 0L
        var lastPct = -2
        var lastNotifyMs = 0L

        if (totalBytes <= 0L) {
            onProgress(-1)
        }

        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            output.write(buffer, 0, read)
            bytesRead += read

            if (totalBytes > 0L) {
                val pct = ((bytesRead * 100L) / totalBytes).toInt().coerceIn(0, 100)
                val now = System.currentTimeMillis()
                if (pct != lastPct && (now - lastNotifyMs >= 140L || pct == 100)) {
                    lastPct = pct
                    lastNotifyMs = now
                    onProgress(pct)
                }
            }
        }
        output.flush()
    }

    private fun buildRequest(url: String, headers: Map<String, String>): Request {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    private fun resolveMediaItems(rawUrl: String): List<MediaItem> {
        val lower = rawUrl.lowercase()

        // Direct media URL (exclude Reddit/YouTube/TikTok pages)
        val cleanPath = lower.substringBefore('?').substringBefore('#')
        val directExt = listOf("mp4", "webm", "mov", "gif", "jpg", "jpeg", "png", "webp")
            .firstOrNull { cleanPath.endsWith(".$it") }
        if (directExt != null) {
            return listOf(buildItem(rawUrl, directExt))
        }

        // Redgifs direct link
        if (lower.contains("redgifs.com/")) {
            return resolveRedgifs(rawUrl)
        }

        // X / Twitter (including fxtwitter, vxtwitter, fixupx, and t.co short links)
        if (isXUrl(lower)) {
            return resolveX(rawUrl)
        }

        // TikTok videos & photo slideshows via TikWM API
        if (lower.contains("tiktok.com/")) {
            return resolveTikTok(rawUrl)
        }

        // Reddit posts (videos with audio, GIFs, images, galleries, Redgifs embeds)
        if (lower.contains("reddit.com/") || lower.contains("redd.it/")) {
            return resolveReddit(rawUrl)
        }

        // YouTube Community posts (images, GIFs, multi-image carousels, attached videos)
        if (isYouTubeCommunityUrl(rawUrl)) {
            return resolveYouTubeCommunity(rawUrl)
        }

        // YouTube Videos & Shorts via NewPipeExtractor + MediaMuxer
        if (lower.contains("youtube.com/") || lower.contains("youtu.be/")) {
            return resolveYouTubeVideo(rawUrl)
        }

        return emptyList()
    }

    private fun isXUrl(lower: String): Boolean {
        return lower.contains("x.com/") ||
            lower.contains("twitter.com/") ||
            lower.contains("fxtwitter.com/") ||
            lower.contains("vxtwitter.com/") ||
            lower.contains("fixupx.com/") ||
            lower.contains("t.co/")
    }

    private fun isYouTubeCommunityUrl(rawUrl: String): Boolean {
        val lower = rawUrl.lowercase()
        if (!lower.contains("youtube.com/")) return false
        return lower.contains("/post/") || (lower.contains("/community") && lower.contains("lb="))
    }

    // -------------------------------------------------------------------------
    // X / Twitter (FxTwitter v2 API + v1 fallback + quote tweets + facets + HTML)
    // -------------------------------------------------------------------------

    private fun resolveX(rawUrl: String, depth: Int = 0): List<MediaItem> {
        if (depth > 2) return emptyList()

        // Resolve t.co short links first
        var targetUrl = rawUrl
        if (rawUrl.lowercase().contains("t.co/")) {
            targetUrl = followRedirectUrl(rawUrl) ?: rawUrl
        }

        val match = Regex("https?://(?:www\\.|mobile\\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx)\\.com/(?:i/web|([^/]+))/status/(\\d+)", RegexOption.IGNORE_CASE)
            .find(targetUrl) ?: return emptyList()
        val user = match.groupValues[1].ifBlank { "i" }
        val id = match.groupValues[2]

        // 1. Primary (parallel): FxTwitter API v2 + VxTwitter API.
        //    Prefer FxTwitter v2 when it has media (preserves 4K/high-bitrate formats),
        //    but if FxTwitter returns 404/tombstone, VxTwitter is already ready (~0.5s instead of ~6s).
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        val (fxItems, vxItems) = try {
            val fxFuture = pool.submit<List<MediaItem>> {
                val v2Json = fetchText("https://api.fxtwitter.com/2/status/$id", "QuickDrop/${BuildConfig.VERSION_NAME}", retries = 1)
                if (!v2Json.isNullOrBlank()) {
                    try {
                        val root = JSONObject(v2Json)
                        val status = root.optJSONObject("status") ?: root.optJSONObject("tweet")
                        if (status != null) {
                            return@submit extractXMediaFromStatus(status, depth)
                        }
                    } catch (_: Exception) {
                    }
                }
                emptyList()
            }
            val vxFuture = pool.submit<List<MediaItem>> {
                val vxJson = fetchText("https://api.vxtwitter.com/$user/status/$id", "QuickDrop/${BuildConfig.VERSION_NAME}", retries = 1)
                if (!vxJson.isNullOrBlank()) {
                    try {
                        return@submit extractXMediaFromVxJson(vxJson, depth)
                    } catch (_: Exception) {
                    }
                }
                emptyList()
            }
            val fxRes = try {
                fxFuture.get(15, java.util.concurrent.TimeUnit.SECONDS)
            } catch (_: Exception) {
                emptyList()
            }
            if (fxRes.isNotEmpty()) {
                vxFuture.cancel(true)
                Pair(fxRes, emptyList<MediaItem>())
            } else {
                val vxRes = try {
                    vxFuture.get(15, java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: Exception) {
                    emptyList()
                }
                Pair(emptyList<MediaItem>(), vxRes)
            }
        } finally {
            pool.shutdownNow()
        }

        if (fxItems.isNotEmpty()) {
            AppLogger.log("RESOLVE", "x_fx_v2 ok count=${fxItems.size} id=$id")
            return fxItems
        }
        if (vxItems.isNotEmpty()) {
            AppLogger.log("RESOLVE", "x_vx ok count=${vxItems.size} id=$id")
            return vxItems
        }

        // 2. Fallback: FxTwitter API v1 (/<user>/status/<id>)
        val v1Json = fetchText("https://api.fxtwitter.com/$user/status/$id", "QuickDrop/${BuildConfig.VERSION_NAME}", retries = 1)
        if (!v1Json.isNullOrBlank()) {
            try {
                val root = JSONObject(v1Json)
                val tweet = root.optJSONObject("tweet") ?: root.optJSONObject("status")
                if (tweet != null) {
                    val items = extractXMediaFromStatus(tweet, depth)
                    if (items.isNotEmpty()) {
                        AppLogger.log("RESOLVE", "x_fx_v1 ok count=${items.size} id=$id")
                        return items
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 3. Fallback: VxTwitter /i/status/<id> (when username differs or renamed)
        if (!user.equals("i", ignoreCase = true)) {
            val vxAltJson = fetchText("https://api.vxtwitter.com/i/status/$id", "QuickDrop/${BuildConfig.VERSION_NAME}", retries = 1)
            if (!vxAltJson.isNullOrBlank()) {
                try {
                    val vxAltItems = extractXMediaFromVxJson(vxAltJson, depth)
                    if (vxAltItems.isNotEmpty()) {
                        AppLogger.log("RESOLVE", "x_vx_i ok count=${vxAltItems.size} id=$id")
                        return vxAltItems
                    }
                } catch (_: Exception) {
                }
            }
        }

        // 4. Fallback: FxTwitter HTML embed page (Discordbot UA)
        val html = fetchText("https://fxtwitter.com/$user/status/$id", "Discordbot/2.0", retries = 1)
        if (!html.isNullOrBlank()) {
            val extracted = extractXMediaFromHtml(html)
            if (extracted.isNotEmpty()) {
                AppLogger.log("RESOLVE", "x_fx_html ok count=${extracted.size} id=$id")
                return extracted
            }
        }

        AppLogger.log("RESOLVE", "x_empty id=$id")
        return emptyList()
    }

    private fun extractXMediaFromVxJson(jsonStr: String, depth: Int): List<MediaItem> {
        val root = JSONObject(jsonStr)
        val result = mutableListOf<MediaItem>()

        val extended = root.optJSONArray("media_extended")
        if (extended != null && extended.length() > 0) {
            for (i in 0 until extended.length()) {
                val m = extended.optJSONObject(i) ?: continue
                val type = m.optString("type").lowercase()
                val rawMediaUrl = m.optString("url")
                if (rawMediaUrl.isBlank()) continue
                val isVideo = type == "video" || type == "gif"
                val finalUrl = if (!isVideo) upgradeTwitterImageUrl(rawMediaUrl) else rawMediaUrl
                val ext = if (isVideo) "mp4" else guessExt(finalUrl, "jpg")
                val sizeObj = m.optJSONObject("size")
                val w = sizeObj?.optInt("width", 0) ?: 0
                val h = sizeObj?.optInt("height", 0) ?: 0
                val qualityLabel = if (isVideo) {
                    val dimMatch = Regex("/(\\d{2,4})x(\\d{2,4})/").find(finalUrl)
                    if (dimMatch != null) {
                        val dw = dimMatch.groupValues[1].toIntOrNull() ?: 0
                        val dh = dimMatch.groupValues[2].toIntOrNull() ?: 0
                        if (dw > 0 && dh > 0) "${minOf(dw, dh)}p" else ""
                    } else if (w > 0 && h > 0) {
                        "${minOf(w, h)}p"
                    } else {
                        ""
                    }
                } else {
                    ""
                }
                result.add(
                    buildItem(
                        url = finalUrl,
                        ext = ext,
                        detectExtFromContentType = !isVideo,
                        qualityLabel = qualityLabel
                    )
                )
            }
            if (result.isNotEmpty()) return result
        }

        val mediaUrls = root.optJSONArray("mediaURLs")
        if (mediaUrls != null && mediaUrls.length() > 0) {
            for (i in 0 until mediaUrls.length()) {
                val rawMediaUrl = mediaUrls.optString(i)
                if (rawMediaUrl.isBlank()) continue
                val isVideo = rawMediaUrl.contains("video.twimg.com", ignoreCase = true) ||
                    rawMediaUrl.substringBefore('?').endsWith(".mp4", ignoreCase = true)
                val finalUrl = if (!isVideo) upgradeTwitterImageUrl(rawMediaUrl) else rawMediaUrl
                val ext = if (isVideo) "mp4" else guessExt(finalUrl, "jpg")
                result.add(buildItem(finalUrl, ext, detectExtFromContentType = !isVideo))
            }
            if (result.isNotEmpty()) return result
        }

        if (depth < 2) {
            val qrt = root.optJSONObject("qrt")
            if (qrt != null) {
                val nested = extractXMediaFromVxJson(qrt.toString(), depth + 1)
                if (nested.isNotEmpty()) return nested
            }
            val qrtUrl = if (!root.isNull("qrtURL")) root.optString("qrtURL") else ""
            if (qrtUrl.isNotBlank() && qrtUrl.contains("/status/")) {
                val nested = resolveX(qrtUrl, depth + 1)
                if (nested.isNotEmpty()) return nested
            }
        }

        return emptyList()
    }

    private fun extractXMediaFromStatus(status: JSONObject, depth: Int): List<MediaItem> {
        val result = mutableListOf<MediaItem>()

        // 1. Direct media attached to this post
        val media = status.optJSONObject("media")
        if (media != null) {
            val all = media.optJSONArray("all")
            if (all != null && all.length() > 0) {
                for (i in 0 until all.length()) {
                    val m = all.optJSONObject(i) ?: continue
                    parseXMediaObject(m)?.let { result.add(it) }
                }
                if (result.isNotEmpty()) return result
            }

            val videos = media.optJSONArray("videos")
            if (videos != null) {
                for (i in 0 until videos.length()) {
                    val m = videos.optJSONObject(i) ?: continue
                    parseXMediaObject(m)?.let { result.add(it) }
                }
            }
            val photos = media.optJSONArray("photos")
            if (photos != null) {
                for (i in 0 until photos.length()) {
                    val m = photos.optJSONObject(i) ?: continue
                    parseXMediaObject(m)?.let { result.add(it) }
                }
            }
            if (result.isNotEmpty()) return result
        }

        // 2. Quoted/attached post (when outer post has no media of its own)
        if (depth < 2) {
            val quote = status.optJSONObject("quote")
            if (quote != null) {
                val quotedItems = extractXMediaFromStatus(quote, depth + 1)
                if (quotedItems.isNotEmpty()) return quotedItems
            }

            // 3. Embedded X status links inside raw_text.facets (e.g. reposted/attached video links)
            val facets = status.optJSONObject("raw_text")?.optJSONArray("facets")
            if (facets != null) {
                val seenIds = mutableSetOf(status.optString("id"))
                for (i in 0 until facets.length()) {
                    val facet = facets.optJSONObject(i) ?: continue
                    val candidateUrl = facet.optString("replacement")
                        .ifBlank { facet.optString("expanded_url") }
                        .ifBlank { facet.optString("original") }
                    if (candidateUrl.isBlank()) continue
                    if (candidateUrl.contains("/status/")) {
                        val refId = Regex("/status/(\\d+)").find(candidateUrl)?.groupValues?.get(1)
                        if (!refId.isNullOrBlank() && seenIds.add(refId)) {
                            val nested = resolveX(candidateUrl, depth + 1)
                            if (nested.isNotEmpty()) return nested
                        }
                    } else if (candidateUrl.contains("redgifs.com/", ignoreCase = true)) {
                        val rg = resolveRedgifs(candidateUrl)
                        if (rg.isNotEmpty()) return rg
                    }
                }
            }
        }

        return emptyList()
    }

    private fun parseXMediaObject(m: JSONObject): MediaItem? {
        val type = m.optString("type")
        val isVideo = type == "video" || type == "gif"
        var bestUrl = m.optString("url")
        var width = m.optInt("width", 0)
        var height = m.optInt("height", 0)

        if (isVideo) {
            val formats = m.optJSONArray("formats")
            var bestBitrate = -1L
            if (formats != null) {
                for (i in 0 until formats.length()) {
                    val f = formats.optJSONObject(i) ?: continue
                    val container = f.optString("container")
                    val fUrl = f.optString("url")
                    if (container.equals("mp4", ignoreCase = true) && fUrl.isNotBlank()) {
                        val bitrate = f.optLong("bitrate", 0L)
                        if (bitrate >= bestBitrate) {
                            bestBitrate = bitrate
                            bestUrl = fUrl
                        }
                    }
                }
            }
        }

        if (bestUrl.isBlank()) return null

        val finalUrl = if (!isVideo) upgradeTwitterImageUrl(bestUrl) else bestUrl
        val ext = if (isVideo) "mp4" else guessExt(finalUrl, "jpg")
        val qualityLabel = if (isVideo && width > 0 && height > 0) {
            "${minOf(width, height)}p"
        } else {
            ""
        }
        return buildItem(
            url = finalUrl,
            ext = ext,
            detectExtFromContentType = !isVideo,
            qualityLabel = qualityLabel
        )
    }

    private fun upgradeTwitterImageUrl(rawUrl: String): String {
        if (!rawUrl.contains("pbs.twimg.com/media/", ignoreCase = true)) return rawUrl
        return when {
            Regex("([?&])name=[^&]*").containsMatchIn(rawUrl) ->
                rawUrl.replace(Regex("([?&])name=[^&]*"), "$1name=orig")
            rawUrl.contains('?') -> "$rawUrl&name=orig"
            else -> "$rawUrl?name=orig"
        }
    }

    private fun extractXMediaFromHtml(html: String): List<MediaItem> {
        val unescaped = html.replace("&amp;", "&")
        val videoMatches = Regex("https?://video\\.twimg\\.com/[^\"'\\s<]+\\.mp4[^\"'\\s<]*", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { it.value }
            .distinct()
            .toList()
        if (videoMatches.isNotEmpty()) {
            val bestVideo = videoMatches.maxByOrNull { url ->
                val dim = Regex("/(\\d{2,4})x(\\d{2,4})/").find(url)
                if (dim != null) {
                    val w = dim.groupValues[1].toIntOrNull() ?: 0
                    val h = dim.groupValues[2].toIntOrNull() ?: 0
                    minOf(w, h)
                } else {
                    0
                }
            } ?: videoMatches.first()
            return listOf(buildItem(bestVideo, "mp4"))
        }

        val ogVideo = Regex("<meta[^>]+property=[\"'](?:og:video(?::secure_url)?|twitter:player:stream)[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.get(1)
        if (!ogVideo.isNullOrBlank() && ogVideo.startsWith("http")) {
            return listOf(buildItem(ogVideo, guessExt(ogVideo, "mp4")))
        }

        val pbsImages = Regex("https?://pbs\\.twimg\\.com/media/[^\"'\\s<]+", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { upgradeTwitterImageUrl(it.value) }
            .distinct()
            .toList()
        if (pbsImages.isNotEmpty()) {
            return pbsImages.map { buildItem(it, guessExt(it, "jpg"), detectExtFromContentType = true) }
        }

        return emptyList()
    }

    private fun followRedirectUrl(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                resp.request.url.toString()
            }
        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // TikTok (Videos without watermark + Photo slideshows)
    // -------------------------------------------------------------------------

    private fun resolveTikTok(rawUrl: String): List<MediaItem> {
        val formBody = FormBody.Builder()
            .add("url", rawUrl)
            .add("hd", "1")
            .build()

        val req = Request.Builder()
            .url("https://www.tikwm.com/api/")
            .post(formBody)
            .header("User-Agent", DESKTOP_USER_AGENT)
            .header("Accept", "application/json")
            .build()

        var jsonStr: String? = null
        var lastError: Exception? = null
        for (attempt in 1..2) {
            try {
                val respStr = client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        if (isRetryableStatus(resp.code) && attempt == 1) {
                            return@use null
                        }
                        throw IllegalStateException("TikWM вернул HTTP ${resp.code}")
                    }
                    resp.body?.string()
                }
                if (!respStr.isNullOrBlank()) {
                    val probe = JSONObject(respStr)
                    if (probe.optInt("code", -1) != 0 && attempt == 1) {
                        // TikWM free API rate-limits to ~1 req/sec or occasionally glitches
                        sleepBackoff(attempt, baseMs = 1100L)
                        continue
                    }
                    jsonStr = respStr
                    break
                }
            } catch (e: java.io.IOException) {
                lastError = e
            } catch (e: Exception) {
                if (attempt == 2) throw e
                lastError = e
            }
            if (attempt == 1) {
                sleepBackoff(attempt, baseMs = 1100L)
            }
        }
        val finalJsonStr = jsonStr
            ?: throw (lastError ?: IllegalStateException("Пустой ответ от TikWM"))

        val root = JSONObject(finalJsonStr)
        val code = root.optInt("code", -1)
        if (code != 0) {
            val msg = root.optString("msg", "не удалось разобрать ссылку TikTok")
            throw IllegalStateException("TikTok: $msg")
        }

        val data = root.optJSONObject("data") ?: return emptyList()
        val ttHeaders = mapOf("Referer" to "https://www.tikwm.com/")

        // 1. Photo slideshow (TikTok carousel)
        val images = data.optJSONArray("images")
        if (images != null && images.length() > 0) {
            val items = mutableListOf<MediaItem>()
            for (i in 0 until images.length()) {
                val imgUrl = normalizeTikWmUrl(images.optString(i)) ?: continue
                items.add(
                    buildItem(
                        imgUrl,
                        guessExt(imgUrl, "jpg"),
                        headers = ttHeaders,
                        detectExtFromContentType = true
                    )
                )
            }
            if (items.isNotEmpty()) return items
        }

        // 2. Video (prefer HD no-watermark, then standard no-watermark, then watermarked fallback)
        val hdUrl = normalizeTikWmUrl(data.optString("hdplay"))
        val playUrl = normalizeTikWmUrl(data.optString("play"))
        val wmUrl = normalizeTikWmUrl(data.optString("wmplay"))
        val videoUrl = hdUrl ?: playUrl ?: wmUrl ?: return emptyList()
        val qualityLabel = when {
            hdUrl != null -> "HD"
            playUrl != null -> ""
            else -> "WM"
        }

        return listOf(buildItem(videoUrl, "mp4", headers = ttHeaders, qualityLabel = qualityLabel))
    }

    private fun normalizeTikWmUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        return if (raw.startsWith("/")) "https://www.tikwm.com$raw" else raw
    }

    // -------------------------------------------------------------------------
    // Reddit (Videos with audio, GIFs, Images, Galleries, Redgifs)
    // -------------------------------------------------------------------------

    private fun resolveReddit(rawUrl: String): List<MediaItem> {
        val redditUa = "android:com.antigravity.quickdrop:v1.1.0 (by /u/quickdrop)"

        // Follow redirects first (handles reddit.com/r/.../s/... share links and redd.it)
        var resolvedUrl = rawUrl.substringBefore('?').trimEnd('/')
        if (resolvedUrl.contains("/s/") || resolvedUrl.contains("redd.it/") || !resolvedUrl.contains("/comments/")) {
            val req = Request.Builder()
                .url(rawUrl)
                .header("User-Agent", redditUa)
                .build()
            for (attempt in 1..2) {
                try {
                    client.newCall(req).execute().use { resp ->
                        if (isRetryableStatus(resp.code) && attempt == 1) {
                            return@use
                        }
                        resolvedUrl = resp.request.url.toString().substringBefore('?').trimEnd('/')
                        return@use
                    }
                    if (!resolvedUrl.contains("/s/") && resolvedUrl.contains("/comments/")) {
                        break
                    }
                } catch (_: Exception) {
                }
                if (attempt == 1) {
                    sleepBackoff(attempt)
                }
            }
        }

        val jsonPath = if (resolvedUrl.endsWith(".json")) {
            resolvedUrl
        } else {
            "$resolvedUrl.json"
        }

        val candidateUrls = listOf(
            jsonPath.replace(Regex("https?://(?:www\\.|m\\.|new\\.)?reddit\\.com"), "https://old.reddit.com") + "?raw_json=1",
            jsonPath.replace(Regex("https?://(?:old\\.|m\\.|new\\.)?reddit\\.com"), "https://www.reddit.com") + "?raw_json=1"
        ).distinct()

        var jsonStr: String? = null
        var htmlFallback: String? = null
        for (candidate in candidateUrls) {
            val body = fetchText(candidate, redditUa)?.trimStart()
            if (body != null) {
                if (body.startsWith("[") || body.startsWith("{")) {
                    jsonStr = body
                    break
                } else if (htmlFallback == null) {
                    htmlFallback = body
                }
            }
        }

        if (jsonStr != null && jsonStr.startsWith("[")) {
            val parsed = try {
                parseRedditJson(jsonStr)
            } catch (_: Exception) {
                emptyList()
            }
            if (parsed.isNotEmpty()) return parsed
        }

        // Fallback 1: vxreddit.com embed proxy (bypasses Reddit 403 on share links & 18+ posts)
        val vxUrl = rawUrl.replace(
            Regex("https?://(?:www\\.|old\\.|m\\.|new\\.)?reddit\\.com"),
            "https://vxreddit.com"
        )
        val vxHtml = fetchText(vxUrl, "Discordbot/2.0")
        if (vxHtml != null) {
            val redgifsLink = Regex("https?://(?:www\\.|v3\\.)?redgifs\\.com/(?:watch|ifr)/([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
                .find(vxHtml)?.value
            if (!redgifsLink.isNullOrBlank()) {
                val rgItems = resolveRedgifs(redgifsLink)
                if (rgItems.isNotEmpty()) return rgItems
            }
            val extracted = extractMediaFromHtml(vxHtml)
            if (extracted.isNotEmpty()) return extracted
        }

        // Fallback 2: direct Reddit HTML
        val html = htmlFallback ?: fetchText(resolvedUrl, DESKTOP_USER_AGENT)
        if (html != null) {
            val redgifsLink = Regex("https?://(?:www\\.|v3\\.)?redgifs\\.com/(?:watch|ifr)/([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
                .find(html)?.value
            if (!redgifsLink.isNullOrBlank()) {
                val rgItems = resolveRedgifs(redgifsLink)
                if (rgItems.isNotEmpty()) return rgItems
            }
            val extracted = extractMediaFromHtml(html)
            if (extracted.isNotEmpty()) return extracted
        }

        throw IllegalStateException("Не удалось извлечь медиа с Reddit (возможно пост удалён или закрыт)")
    }

    private fun parseRedditJson(jsonStr: String): List<MediaItem> {
        val arr = JSONArray(jsonStr)
        val post = arr.optJSONObject(0)
            ?.optJSONObject("data")
            ?.optJSONArray("children")
            ?.optJSONObject(0)
            ?.optJSONObject("data") ?: return emptyList()

        // Follow crosspost if current post has no direct media
        val target = post.optJSONArray("crosspost_parent_list")?.optJSONObject(0) ?: post

        // 1. Reddit hosted video (with DASH audio muxing candidates)
        val redditVideo = target.optJSONObject("secure_media")?.optJSONObject("reddit_video")
            ?: target.optJSONObject("media")?.optJSONObject("reddit_video")
        if (redditVideo != null) {
            val fallback = redditVideo.optString("fallback_url").replace("&amp;", "&")
            if (fallback.isNotBlank()) {
                val isGif = redditVideo.optBoolean("is_gif", false)
                val audioUrls = if (isGif) emptyList() else buildRedditAudioCandidates(fallback)
                return listOf(buildItem(fallback, "mp4", audioCandidateUrls = audioUrls))
            }
        }

        // 2. Preview reddit_video_preview (animated GIFs)
        val previewVideo = target.optJSONObject("preview")
            ?.optJSONObject("reddit_video_preview")
        if (previewVideo != null) {
            val fallback = previewVideo.optString("fallback_url").replace("&amp;", "&")
            if (fallback.isNotBlank()) {
                return listOf(buildItem(fallback, "mp4"))
            }
        }

        // 3. Redgifs link inside post
        val destUrl = target.optString("url_overridden_by_dest")
            .ifBlank { target.optString("url") }
            .replace("&amp;", "&")
        if (destUrl.contains("redgifs.com/", ignoreCase = true)) {
            val rgItems = resolveRedgifs(destUrl)
            if (rgItems.isNotEmpty()) return rgItems
        }

        // 4. Multi-image / GIF gallery (preserve exact order via gallery_data)
        val mediaMeta = target.optJSONObject("media_metadata")
        if (mediaMeta != null) {
            val orderedIds = mutableListOf<String>()
            val galleryItems = target.optJSONObject("gallery_data")?.optJSONArray("items")
            if (galleryItems != null) {
                for (i in 0 until galleryItems.length()) {
                    val id = galleryItems.optJSONObject(i)?.optString("media_id")
                    if (!id.isNullOrBlank()) orderedIds.add(id)
                }
            }
            if (orderedIds.isEmpty()) {
                val keys = mediaMeta.keys()
                while (keys.hasNext()) orderedIds.add(keys.next())
            }

            val result = mutableListOf<MediaItem>()
            for (key in orderedIds) {
                val obj = mediaMeta.optJSONObject(key) ?: continue
                val s = obj.optJSONObject("s") ?: continue
                val mp4 = s.optString("mp4").replace("&amp;", "&")
                val gif = s.optString("gif").replace("&amp;", "&")
                val img = s.optString("u").replace("&amp;", "&")
                val chosen = gif.ifBlank { mp4 }.ifBlank { img }
                if (chosen.isNotBlank()) {
                    val defaultExt = when {
                        gif.isNotBlank() -> "gif"
                        mp4.isNotBlank() -> "mp4"
                        else -> "jpg"
                    }
                    result.add(
                        buildItem(
                            chosen,
                            guessExt(chosen, defaultExt),
                            detectExtFromContentType = true
                        )
                    )
                }
            }
            if (result.isNotEmpty()) return result
        }

        // 5. Preview variants (mp4 / gif)
        val previewVariants = target.optJSONObject("preview")
            ?.optJSONArray("images")
            ?.optJSONObject(0)
            ?.optJSONObject("variants")
        if (previewVariants != null) {
            val mp4Url = previewVariants.optJSONObject("mp4")
                ?.optJSONObject("source")
                ?.optString("url")
                ?.replace("&amp;", "&")
            if (!mp4Url.isNullOrBlank()) {
                return listOf(buildItem(mp4Url, "mp4"))
            }
            val gifUrl = previewVariants.optJSONObject("gif")
                ?.optJSONObject("source")
                ?.optString("url")
                ?.replace("&amp;", "&")
            if (!gifUrl.isNullOrBlank()) {
                return listOf(buildItem(gifUrl, "gif"))
            }
        }

        // 6. Direct image/gif/video in post url
        if (destUrl.isNotBlank()) {
            val lowerDest = destUrl.substringBefore('?').lowercase()
            val directExt = listOf("mp4", "webm", "mov", "gif", "png", "webp", "jpeg", "jpg")
                .firstOrNull { lowerDest.endsWith(".$it") }
            if (directExt != null) {
                return listOf(buildItem(destUrl, directExt, detectExtFromContentType = true))
            }
        }

        return emptyList()
    }

    private fun buildRedditAudioCandidates(videoFallbackUrl: String): List<String> {
        val base = videoFallbackUrl.substringBefore('?').substringBeforeLast('/')
        if (!base.contains("v.redd.it")) return emptyList()
        val query = if (videoFallbackUrl.contains('?')) "?${videoFallbackUrl.substringAfter('?')}" else ""
        return listOf(
            "$base/DASH_AUDIO_128.mp4$query",
            "$base/DASH_AUDIO_64.mp4$query",
            "$base/DASH_audio.mp4$query",
            "$base/audio$query",
            "$base/DASH_AUDIO_128.mp4",
            "$base/DASH_AUDIO_64.mp4",
            "$base/DASH_audio.mp4"
        ).distinct()
    }

    private fun extractMediaFromHtml(html: String): List<MediaItem> {
        val unescaped = html.replace("&amp;", "&").replace("\\u002F", "/")

        // 1. Direct v.redd.it MP4 video (pick highest DASH resolution, with audio muxing candidates)
        val vreddit = Regex("https?://v\\.redd\\.it/[A-Za-z0-9]+/DASH_(\\d+)\\.mp4[^\"'\\s<]*")
            .findAll(unescaped)
            .maxByOrNull { it.groupValues[1].toIntOrNull() ?: 0 }
            ?.value
            ?: Regex("https?://v\\.redd\\.it/[A-Za-z0-9]+/DASH_[A-Za-z0-9_]+\\.mp4[^\"'\\s<]*")
                .find(unescaped)?.value
        if (!vreddit.isNullOrBlank()) {
            val dashRes = Regex("DASH_(\\d+)\\.mp4").find(vreddit)?.groupValues?.get(1)
            val qualityLabel = if (!dashRes.isNullOrBlank()) "${dashRes}p" else ""
            return listOf(
                buildItem(
                    vreddit,
                    "mp4",
                    audioCandidateUrls = buildRedditAudioCandidates(vreddit),
                    qualityLabel = qualityLabel
                )
            )
        }

        // 2. OpenGraph video meta tag
        val ogVideo = Regex("<meta[^>]+property=[\"']og:video(?::secure_url)?[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.get(1)
        if (!ogVideo.isNullOrBlank() && ogVideo.startsWith("http")) {
            val audioUrls = if (ogVideo.contains("v.redd.it")) buildRedditAudioCandidates(ogVideo) else emptyList()
            return listOf(
                buildItem(
                    ogVideo,
                    guessExt(ogVideo, "mp4"),
                    audioCandidateUrls = audioUrls
                )
            )
        }

        // 3. All unique direct i.redd.it images/gifs/videos (supports multi-image galleries)
        val iredditMatches = Regex("https?://i\\.redd\\.it/[A-Za-z0-9_.-]+\\.(?:gif|mp4|jpg|jpeg|png|webp)", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { it.value }
            .distinct()
            .toList()
        if (iredditMatches.isNotEmpty()) {
            return iredditMatches.map { buildItem(it, guessExt(it, "jpg"), detectExtFromContentType = true) }
        }

        // 4. All unique OpenGraph image meta tags
        val ogImages = Regex("<meta[^>]+property=[\"']og:image[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .findAll(unescaped)
            .map { it.groupValues[1] }
            .filter { it.startsWith("http") && !it.contains("redditstatic.com") }
            .distinct()
            .toList()
        if (ogImages.isNotEmpty()) {
            return ogImages.map { buildItem(it, guessExt(it, "jpg"), detectExtFromContentType = true) }
        }

        return emptyList()
    }

    private fun resolveRedgifs(rawUrl: String): List<MediaItem> {
        val id = Regex("redgifs\\.com/(?:watch|ifr)/([A-Za-z0-9]+)", RegexOption.IGNORE_CASE)
            .find(rawUrl)?.groupValues?.get(1)?.lowercase() ?: return emptyList()

        val authReq = Request.Builder()
            .url("https://api.redgifs.com/v2/auth/temporary")
            .header("User-Agent", USER_AGENT)
            .build()
        val token = client.newCall(authReq).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val body = resp.body?.string() ?: return emptyList()
            JSONObject(body).optString("token")
        }
        if (token.isBlank()) return emptyList()

        val gifReq = Request.Builder()
            .url("https://api.redgifs.com/v2/gifs/$id")
            .header("Authorization", "Bearer $token")
            .header("User-Agent", USER_AGENT)
            .build()
        val gifJson = client.newCall(gifReq).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body?.string()
        } ?: return emptyList()

        val urls = JSONObject(gifJson).optJSONObject("gif")?.optJSONObject("urls") ?: return emptyList()
        val hdUrl = urls.optString("hd")
        val mp4Url = hdUrl.ifBlank { urls.optString("sd") }
        val qualityLabel = if (hdUrl.isNotBlank()) "HD" else ""
        return if (mp4Url.isNotBlank()) listOf(buildItem(mp4Url, "mp4", qualityLabel = qualityLabel)) else emptyList()
    }

    // -------------------------------------------------------------------------
    // YouTube Community Posts (images, animated GIFs, carousels, attached video)
    // -------------------------------------------------------------------------

    private fun resolveYouTubeCommunity(rawUrl: String): List<MediaItem> {
        val postId = Regex("/post/([A-Za-z0-9_-]+)").find(rawUrl)?.groupValues?.get(1)
            ?: Regex("[?&]lb=([A-Za-z0-9_-]+)").find(rawUrl)?.groupValues?.get(1)
        val fetchUrl = if (!postId.isNullOrBlank()) {
            "https://www.youtube.com/post/$postId"
        } else {
            rawUrl.replace("m.youtube.com", "www.youtube.com")
        }

        val req = Request.Builder()
            .url(fetchUrl)
            .header("User-Agent", DESKTOP_USER_AGENT)
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", YT_CONSENT_COOKIE)
            .build()

        val html = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("YouTube вернул HTTP ${resp.code}")
            }
            resp.body?.string()
        } ?: throw IllegalStateException("Пустой ответ от YouTube")

        val dataMatch = Regex("var ytInitialData = (\\{.*?\\});</script>", RegexOption.DOT_MATCHES_ALL)
            .find(html)

        if (dataMatch != null) {
            val root = JSONObject(dataMatch.groupValues[1])
            val foundImages = LinkedHashSet<String>()
            var attachedVideoId: String? = null

            fun collectFromJson(node: Any?) {
                when (node) {
                    is JSONObject -> {
                        val backstageImg = node.optJSONObject("backstageImageRenderer")
                        if (backstageImg != null) {
                            bestThumbnailUrl(backstageImg.optJSONObject("image"))?.let {
                                foundImages.add(upgradeGoogleImageUrl(it))
                            }
                        }

                        val poll = node.optJSONObject("pollRenderer")
                        if (poll != null) {
                            val choices = poll.optJSONArray("choices")
                            if (choices != null) {
                                for (i in 0 until choices.length()) {
                                    val choice = choices.optJSONObject(i) ?: continue
                                    bestThumbnailUrl(choice.optJSONObject("image"))?.let {
                                        foundImages.add(upgradeGoogleImageUrl(it))
                                    }
                                }
                            }
                        }

                        if (attachedVideoId == null) {
                            val backstagePost = node.optJSONObject("backstagePostRenderer")
                            val vidId = backstagePost
                                ?.optJSONObject("backstageAttachment")
                                ?.optJSONObject("videoRenderer")
                                ?.optString("videoId")
                            if (!vidId.isNullOrBlank()) {
                                attachedVideoId = vidId
                            }
                        }

                        val keys = node.keys()
                        while (keys.hasNext()) {
                            collectFromJson(node.opt(keys.next()))
                        }
                    }
                    is JSONArray -> {
                        for (i in 0 until node.length()) {
                            collectFromJson(node.opt(i))
                        }
                    }
                }
            }

            collectFromJson(root)

            if (foundImages.isNotEmpty()) {
                return foundImages.map {
                    buildItem(it, "jpg", detectExtFromContentType = true)
                }
            }

            if (!attachedVideoId.isNullOrBlank()) {
                return resolveYouTubeVideo("https://www.youtube.com/watch?v=$attachedVideoId")
            }
        }

        // Fallback to og:image (ignore small channel avatars)
        val ogImages = Regex("<meta[^>]+property=[\"']og:image[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .findAll(html)
            .map { it.groupValues[1].replace("&amp;", "&") }
            .filter { it.contains("yt3.ggpht.com") || it.contains("yt3.googleusercontent.com") }
            .filter { !it.contains("=s200-c-k-") && !it.contains("-no-rj") }
            .map { upgradeGoogleImageUrl(it) }
            .distinct()
            .toList()

        if (ogImages.isNotEmpty()) {
            return ogImages.map { buildItem(it, "jpg", detectExtFromContentType = true) }
        }

        throw IllegalStateException("В этом посте сообщества YouTube не найдены картинки или GIF")
    }

    private fun bestThumbnailUrl(imageObj: JSONObject?): String? {
        val thumbs = imageObj?.optJSONArray("thumbnails") ?: return null
        var bestUrl: String? = null
        var bestWidth = -1
        for (i in 0 until thumbs.length()) {
            val t = thumbs.optJSONObject(i) ?: continue
            val u = t.optString("url")
            val w = t.optInt("width", 0)
            if (u.isNotBlank() && w >= bestWidth) {
                bestWidth = w
                bestUrl = u
            }
        }
        return bestUrl
    }

    private fun upgradeGoogleImageUrl(url: String): String {
        val clean = url.substringBefore('?')
        return if (clean.contains("yt3.ggpht.com") || clean.contains("yt3.googleusercontent.com")) {
            clean.replace(Regex("=[^/?#]+$"), "=s0")
        } else {
            url
        }
    }

    // -------------------------------------------------------------------------
    // YouTube Videos & Shorts (via NewPipeExtractor + MediaMuxer)
    // -------------------------------------------------------------------------

    private val h264Itags = setOf(160, 133, 134, 135, 212, 136, 298, 137, 299)

    private fun resolveYouTubeVideo(rawUrl: String): List<MediaItem> {
        ensureNewPipeInit()

        val videoId = extractYouTubeId(rawUrl)
        val canonicalUrl = if (!videoId.isNullOrBlank()) {
            "https://www.youtube.com/watch?v=$videoId"
        } else {
            rawUrl
        }

        val info = StreamInfo.getInfo(canonicalUrl)
        val ytHeaders = mapOf("User-Agent" to NewPipeDownloader.DEFAULT_USER_AGENT)

        val videoOnlyCandidates = info.videoOnlyStreams
            .filter { it.isUrl && it.content.isNotBlank() && it.format == MediaFormat.MPEG_4 }

        val bestMuxed = info.videoStreams
            .filter { it.isUrl && it.content.isNotBlank() && it.format == MediaFormat.MPEG_4 }
            .maxByOrNull { resolveQualityTier(it) }

        val bestAudio = info.audioStreams
            .filter { it.isUrl && it.content.isNotBlank() && it.format == MediaFormat.M4A }
            .sortedWith(
                compareByDescending<org.schabi.newpipe.extractor.stream.AudioStream> {
                    when (it.audioTrackType) {
                        AudioTrackType.ORIGINAL -> 2
                        null -> 1
                        else -> 0
                    }
                }.thenByDescending { it.averageBitrate }
            )
            .firstOrNull()

        // Prefer adaptive MP4 up to 1080p (using shorter side so 1080x1920 Shorts count as 1080p),
        // then H.264 (codec OR known H.264 itag), then highest resolution, fps, and bitrate.
        val bestAdaptive = videoOnlyCandidates
            .sortedWith(
                compareByDescending<VideoStream> {
                    val tier = resolveQualityTier(it)
                    if (tier in 1..1080) 1 else 0
                }.thenByDescending {
                    if (isH264Stream(it)) 1 else 0
                }.thenByDescending {
                    resolveQualityTier(it)
                }.thenByDescending {
                    maxOf(it.fps, it.itagItem?.fps ?: 0)
                }.thenByDescending {
                    maxOf(it.bitrate, it.itagItem?.bitrate ?: 0)
                }
            )
            .firstOrNull()

        val adaptiveTier = bestAdaptive?.let { resolveQualityTier(it) } ?: 0
        val muxedTier = bestMuxed?.let { resolveQualityTier(it) } ?: 0

        // 1. Best adaptive MP4 (HD / 1080p60 / Shorts) + original M4A audio -> muxed on device
        if (bestAdaptive != null && bestAudio != null && adaptiveTier >= muxedTier) {
            return listOf(
                buildItem(
                    url = bestAdaptive.content,
                    ext = "mp4",
                    audioCandidateUrls = listOf(bestAudio.content),
                    headers = ytHeaders,
                    qualityLabel = formatStreamQuality(bestAdaptive, adaptiveTier),
                    fallbackUrl = bestMuxed?.content
                )
            )
        }

        // 2. Fallback: progressive muxed MP4 stream (already has audio)
        if (bestMuxed != null) {
            return listOf(
                buildItem(
                    url = bestMuxed.content,
                    ext = "mp4",
                    headers = ytHeaders,
                    qualityLabel = formatStreamQuality(bestMuxed, muxedTier)
                )
            )
        }

        // 3. Last resort: adaptive stream with/without audio
        if (bestAdaptive != null) {
            return listOf(
                buildItem(
                    url = bestAdaptive.content,
                    ext = "mp4",
                    audioCandidateUrls = bestAudio?.let { listOf(it.content) } ?: emptyList(),
                    headers = ytHeaders,
                    qualityLabel = formatStreamQuality(bestAdaptive, adaptiveTier)
                )
            )
        }

        throw IllegalStateException("Не найден доступный MP4 поток для этого видео YouTube")
    }

    private fun isH264Stream(stream: VideoStream): Boolean {
        val codec = stream.codec.orEmpty().ifBlank { stream.itagItem?.codec.orEmpty() }
        if (codec.startsWith("avc1", ignoreCase = true)) return true
        if (stream.itag in h264Itags) return true
        return false
    }

    private fun resolveQualityTier(stream: VideoStream): Int {
        val fromLabel = Regex("(\\d{3,4})p")
            .find(stream.resolution.orEmpty())
            ?.groupValues
            ?.get(1)
            ?.toIntOrNull()
        if (fromLabel != null && fromLabel > 0) return fromLabel

        val w = maxOf(stream.width, stream.itagItem?.width ?: 0)
        val h = maxOf(stream.height, stream.itagItem?.height ?: 0)
        // Use shorter side so vertical Shorts (1080x1920) rank as 1080p, not >1080p
        if (w > 0 && h > 0) return minOf(w, h)
        return maxOf(w, h)
    }

    private fun formatStreamQuality(stream: VideoStream, tier: Int): String {
        val fps = maxOf(stream.fps, stream.itagItem?.fps ?: 0)
        return when {
            tier > 0 && fps >= 50 -> "${tier}p${fps}"
            tier > 0 -> "${tier}p"
            !stream.resolution.isNullOrBlank() -> stream.resolution
            else -> ""
        }
    }

    private fun extractYouTubeId(rawUrl: String): String? {
        val patterns = listOf(
            Regex("(?:youtu\\.be/|youtube\\.com/(?:shorts|embed|live)/)([A-Za-z0-9_-]{11})"),
            Regex("[?&]v=([A-Za-z0-9_-]{11})")
        )
        for (p in patterns) {
            val match = p.find(rawUrl)?.groupValues?.get(1)
            if (!match.isNullOrBlank()) return match
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun fetchText(url: String, userAgent: String = USER_AGENT, retries: Int = 2): String? {
        val maxAttempts = retries.coerceAtLeast(1)
        val safeUrl = AppLogger.sanitizeUrl(url)
        for (attempt in 1..maxAttempts) {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        AppLogger.log("HTTP", "$safeUrl code=${resp.code} try=$attempt/$maxAttempts")
                        if (isRetryableStatus(resp.code) && attempt < maxAttempts) {
                            sleepBackoff(attempt)
                            return@use
                        }
                        return null
                    }
                    val body = resp.body?.string()
                    if (!body.isNullOrBlank()) return body
                    AppLogger.log("HTTP", "$safeUrl empty_body try=$attempt/$maxAttempts")
                }
            } catch (e: java.io.IOException) {
                AppLogger.log("HTTP", "$safeUrl io=${e.javaClass.simpleName} try=$attempt/$maxAttempts")
                if (attempt < maxAttempts) {
                    sleepBackoff(attempt)
                }
            } catch (e: Exception) {
                AppLogger.log("HTTP", "$safeUrl err=${e.javaClass.simpleName}")
                return null
            }
        }
        return null
    }

    private fun isRetryableStatus(code: Int): Boolean {
        return code == 429 || code == 500 || code == 502 || code == 503 || code == 504
    }

    private fun sleepBackoff(attempt: Int, baseMs: Long = 450L) {
        try {
            Thread.sleep(baseMs * attempt)
        } catch (_: InterruptedException) {
        }
    }

    private fun guessExt(url: String, defaultExt: String): String {
        val path = url.substringBefore('?').lowercase()
        return listOf("mp4", "webm", "mov", "gif", "png", "webp", "jpeg", "jpg")
            .firstOrNull { path.endsWith(".$it") } ?: defaultExt
    }

    private fun extFromMime(mime: String?): String? {
        return when (mime) {
            "image/gif" -> "gif"
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/jpeg", "image/jpg" -> "jpg"
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            "video/quicktime" -> "mov"
            "audio/mp4", "audio/x-m4a" -> "m4a"
            else -> null
        }
    }

    private fun buildItem(
        url: String,
        ext: String,
        audioCandidateUrls: List<String> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        detectExtFromContentType: Boolean = false,
        qualityLabel: String = "",
        fallbackUrl: String? = null
    ): MediaItem {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {
                "mp4" -> "video/mp4"
                "webm" -> "video/webm"
                "gif" -> "image/gif"
                "png" -> "image/png"
                "webp" -> "image/webp"
                else -> "image/jpeg"
            }
        return MediaItem(url, ext, mime, audioCandidateUrls, headers, detectExtFromContentType, qualityLabel, fallbackUrl)
    }
}
