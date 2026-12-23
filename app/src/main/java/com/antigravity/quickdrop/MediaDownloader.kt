package com.antigravity.quickdrop

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class MediaItem(
    val url: String,
    val extension: String,
    val mimeType: String
)

sealed class DownloadResult {
    data class Success(val count: Int, val firstFileName: String) : DownloadResult()
    data class Error(val message: String) : DownloadResult()
}

object MediaDownloader {

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    fun download(context: Context, inputUrl: String, folderUri: Uri): DownloadResult {
        val tree = DocumentFile.fromTreeUri(context, folderUri)
            ?: return DownloadResult.Error("Не удалось открыть выбранную папку")

        val items = try {
            resolveMediaItems(inputUrl)
        } catch (e: Exception) {
            return DownloadResult.Error("Ошибка разбора ссылки: ${e.message ?: "неизвестно"}")
        }

        if (items.isEmpty()) {
            return DownloadResult.Error("Не удалось найти фото/видео/GIF по этой ссылке")
        }

        var savedCount = 0
        var firstName = ""
        val stamp = System.currentTimeMillis()

        for ((index, item) in items.withIndex()) {
            val fileName = if (items.size == 1) {
                "quickdrop_$stamp.${item.extension}"
            } else {
                "quickdrop_${stamp}_${index + 1}.${item.extension}"
            }

            val req = Request.Builder()
                .url(item.url)
                .header("User-Agent", USER_AGENT)
                .build()

            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use
                val body = resp.body ?: return@use
                val doc = tree.createFile(item.mimeType, fileName) ?: return@use
                context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                    body.byteStream().copyTo(out)
                } ?: return@use
                if (firstName.isEmpty()) firstName = fileName
                savedCount++
            }
        }

        return if (savedCount > 0) {
            DownloadResult.Success(savedCount, firstName)
        } else {
            DownloadResult.Error("Не удалось сохранить файл в папку")
        }
    }

    private fun resolveMediaItems(rawUrl: String): List<MediaItem> {
        val lower = rawUrl.lowercase()

        // Direct media URL
        val directExt = listOf("mp4", "webm", "mov", "gif", "jpg", "jpeg", "png", "webp")
            .firstOrNull { lower.substringBefore('?').endsWith(".$it") }
        if (directExt != null) {
            return listOf(buildItem(rawUrl, directExt))
        }

        // X / Twitter via FxTwitter public API
        if (lower.contains("x.com/") || lower.contains("twitter.com/")) {
            return resolveX(rawUrl)
        }

        // Reddit via .json endpoint
        if (lower.contains("reddit.com/") || lower.contains("redd.it/")) {
            return resolveReddit(rawUrl)
        }

        // YouTube notice (requires external extractor/yt-dlp backend for most streams)
        if (lower.contains("youtube.com/") || lower.contains("youtu.be/")) {
            throw IllegalStateException("Для YouTube нужен внешний экстрактор (yt-dlp/сервер)")
        }

        return emptyList()
    }

    private fun resolveX(rawUrl: String): List<MediaItem> {
        val match = Regex("https?://(?:www\\.|mobile\\.)?(?:x|twitter)\\.com/([^/]+)/status/(\\d+)")
            .find(rawUrl) ?: return emptyList()
        val user = match.groupValues[1]
        val id = match.groupValues[2]
        val apiUrl = "https://api.fxtwitter.com/$user/status/$id"

        val jsonStr = fetchText(apiUrl) ?: return emptyList()
        val root = JSONObject(jsonStr)
        val tweet = root.optJSONObject("tweet") ?: return emptyList()
        val media = tweet.optJSONObject("media") ?: return emptyList()
        val all = media.optJSONArray("all") ?: return emptyList()

        val result = mutableListOf<MediaItem>()
        for (i in 0 until all.length()) {
            val m = all.optJSONObject(i) ?: continue
            val type = m.optString("type")
            val mediaUrl = m.optString("url")
            if (mediaUrl.isBlank()) continue
            val ext = when (type) {
                "video", "gif" -> "mp4"
                else -> guessExt(mediaUrl, "jpg")
            }
            result.add(buildItem(mediaUrl, ext))
        }
        return result
    }

    private fun resolveReddit(rawUrl: String): List<MediaItem> {
        val redditUa = "android:com.antigravity.quickdrop:v1.0.0 (by /u/quickdrop)"

        // Follow redirects first (handles reddit.com/r/.../s/... share links and redd.it)
        var resolvedUrl = rawUrl.substringBefore('?').trimEnd('/')
        if (resolvedUrl.contains("/s/") || resolvedUrl.contains("redd.it/") || !resolvedUrl.contains("/comments/")) {
            val req = Request.Builder()
                .url(rawUrl)
                .header("User-Agent", redditUa)
                .build()
            client.newCall(req).execute().use { resp ->
                resolvedUrl = resp.request.url.toString().substringBefore('?').trimEnd('/')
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

        if (jsonStr == null) {
            // Fallback: try extracting media directly from Reddit HTML (OpenGraph / direct CDN links)
            val html = htmlFallback ?: fetchText(resolvedUrl, USER_AGENT)
            if (html != null) {
                val extracted = extractMediaFromHtml(html)
                if (extracted.isNotEmpty()) return extracted
            }
            throw IllegalStateException("Reddit вернул HTML вместо JSON и не удалось найти медиа на странице")
        }

        val arr = JSONArray(jsonStr)
        val post = arr.optJSONObject(0)
            ?.optJSONObject("data")
            ?.optJSONArray("children")
            ?.optJSONObject(0)
            ?.optJSONObject("data") ?: return emptyList()

        // 1. Reddit video (also used for animated GIFs on Reddit)
        val redditVideo = post.optJSONObject("secure_media")?.optJSONObject("reddit_video")
            ?: post.optJSONObject("media")?.optJSONObject("reddit_video")
        if (redditVideo != null) {
            val fallback = redditVideo.optString("fallback_url").replace("&amp;", "&")
            if (fallback.isNotBlank()) {
                return listOf(buildItem(fallback, "mp4"))
            }
        }

        // 2. Preview reddit_video_preview (common for GIFs)
        val previewVideo = post.optJSONObject("preview")
            ?.optJSONObject("reddit_video_preview")
        if (previewVideo != null) {
            val fallback = previewVideo.optString("fallback_url").replace("&amp;", "&")
            if (fallback.isNotBlank()) {
                return listOf(buildItem(fallback, "mp4"))
            }
        }

        // 3. Gallery
        val mediaMeta = post.optJSONObject("media_metadata")
        if (mediaMeta != null) {
            val result = mutableListOf<MediaItem>()
            val keys = mediaMeta.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val obj = mediaMeta.optJSONObject(key) ?: continue
                val s = obj.optJSONObject("s") ?: continue
                val u = s.optString("u").ifBlank { s.optString("gif") }.replace("&amp;", "&")
                if (u.isNotBlank()) {
                    result.add(buildItem(u, guessExt(u, "jpg")))
                }
            }
            if (result.isNotEmpty()) return result
        }

        // 4. Direct image/gif in post url
        val urlOverridden = post.optString("url_overridden_by_dest")
            .ifBlank { post.optString("url") }
            .replace("&amp;", "&")
        if (urlOverridden.isNotBlank()) {
            val ext = guessExt(urlOverridden, "jpg")
            return listOf(buildItem(urlOverridden, ext))
        }

        return emptyList()
    }

    private fun extractMediaFromHtml(html: String): List<MediaItem> {
        val unescaped = html.replace("&amp;", "&").replace("\\u002F", "/")

        // 1. Direct v.redd.it MP4 video
        val vreddit = Regex("https?://v\\.redd\\.it/[A-Za-z0-9]+/DASH_[A-Za-z0-9_]+\\.mp4[^\"'\\s<]*")
            .find(unescaped)?.value
        if (!vreddit.isNullOrBlank()) {
            return listOf(buildItem(vreddit, "mp4"))
        }

        // 2. OpenGraph video meta tag
        val ogVideo = Regex("<meta[^>]+property=[\"']og:video(?::secure_url)?[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.get(1)
        if (!ogVideo.isNullOrBlank() && ogVideo.startsWith("http")) {
            return listOf(buildItem(ogVideo, guessExt(ogVideo, "mp4")))
        }

        // 3. Direct i.redd.it image/gif
        val ireddit = Regex("https?://i\\.redd\\.it/[A-Za-z0-9_.-]+\\.(?:gif|mp4|jpg|jpeg|png|webp)", RegexOption.IGNORE_CASE)
            .find(unescaped)?.value
        if (!ireddit.isNullOrBlank()) {
            return listOf(buildItem(ireddit, guessExt(ireddit, "jpg")))
        }

        // 4. OpenGraph image meta tag
        val ogImage = Regex("<meta[^>]+property=[\"']og:image[\"'][^>]+content=[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
            .find(unescaped)?.groupValues?.get(1)
        if (!ogImage.isNullOrBlank() && ogImage.startsWith("http") && !ogImage.contains("redditstatic.com")) {
            return listOf(buildItem(ogImage, guessExt(ogImage, "jpg")))
        }

        return emptyList()
    }

    private fun fetchText(url: String, userAgent: String = USER_AGENT): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .build()
        return client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) null else resp.body?.string()
        }
    }

    private fun guessExt(url: String, defaultExt: String): String {
        val path = url.substringBefore('?').lowercase()
        return listOf("mp4", "webm", "mov", "gif", "png", "webp", "jpeg", "jpg")
            .firstOrNull { path.endsWith(".$it") } ?: defaultExt
    }

    private fun buildItem(url: String, ext: String): MediaItem {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {
                "mp4" -> "video/mp4"
                "gif" -> "image/gif"
                else -> "image/jpeg"
            }
        return MediaItem(url, ext, mime)
    }
}
