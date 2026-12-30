package com.antigravity.quickdrop

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Privacy-safe rolling diagnostic logger stored locally in app internal storage.
 * Never records IP addresses, cookies, tokens, query parameters, auth headers,
 * device identifiers, or raw non-URL clipboard contents.
 */
object AppLogger {

    private const val LOG_FILE_NAME = "quickdrop_diag.log"
    private const val MAX_LINES = 220
    private const val MAX_BYTES = 48 * 1024
    private const val MAX_ISSUE_LOG_CHARS = 3800
    private const val REPO_ISSUES_NEW = "https://github.com/devdipe/QuickDrop/issues/new"

    private val lock = Any()
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val ipv4Regex = Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")
    private val ipv6Regex = Regex("\\b[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{0,4}){2,7}\\b")
    private val urlWithQueryRegex = Regex("(https?://[^\\s?#]+)[?#][^\\s]*")
    private val secretParamRegex = Regex("(?i)(token|sig|signature|key|auth|cookie|bearer|password)=[^\\s&]+")

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun log(tag: String, message: String, context: Context? = null) {
        val ctx = context?.applicationContext ?: appContext ?: return
        appContext = ctx
        val cleanTag = tag.uppercase(Locale.US).take(10)
        val cleanMsg = sanitize(message)
        val line = "${formatTime()} [$cleanTag] $cleanMsg"
        synchronized(lock) {
            try {
                val file = File(ctx.filesDir, LOG_FILE_NAME)
                val existing = if (file.exists()) file.readLines() else emptyList()
                val updated = (existing + line).let { lines ->
                    if (lines.size > MAX_LINES) lines.takeLast(MAX_LINES) else lines
                }
                var text = updated.joinToString("\n")
                if (text.toByteArray().size > MAX_BYTES) {
                    text = text.takeLast(MAX_BYTES / 2)
                }
                file.writeText(text)
            } catch (_: Exception) {
            }
        }
    }

    fun sanitizeUrl(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return "(empty)"
        return try {
            val uri = Uri.parse(rawUrl.trim())
            val host = uri.host?.lowercase(Locale.US)?.removePrefix("www.") ?: return "(url)"
            val path = uri.path.orEmpty().take(56)
            sanitize("$host$path")
        } catch (_: Exception) {
            "(url)"
        }
    }

    fun sanitize(raw: String): String {
        return raw
            .replace("\r", " ")
            .replace("\n", " ")
            .replace(urlWithQueryRegex, "$1")
            .replace(secretParamRegex, "$1=<redacted>")
            .replace(ipv4Regex, "<ip>")
            .replace(ipv6Regex, "<ip>")
            .trim()
            .take(240)
    }

    fun readLines(context: Context): List<String> {
        val ctx = context.applicationContext
        synchronized(lock) {
            return try {
                val file = File(ctx.filesDir, LOG_FILE_NAME)
                if (!file.exists()) emptyList() else file.readLines().filter { it.isNotBlank() }
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    fun lineCount(context: Context): Int = readLines(context).size

    fun preview(context: Context, maxLines: Int = 24): String {
        val lines = readLines(context)
        if (lines.isEmpty()) return "Логов пока нет.\nНажмите кнопку вставки в оверлее — события появятся здесь."
        return lines.takeLast(maxLines).joinToString("\n")
    }

    fun clear(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            try {
                File(ctx.filesDir, LOG_FILE_NAME).delete()
            } catch (_: Exception) {
            }
        }
    }

    fun buildReport(context: Context): String {
        val lines = readLines(context)
        val header = buildString {
            appendLine("QuickDrop Diagnostic Report")
            appendLine("App: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Lines: ${lines.size}")
            appendLine("Privacy: no IP, cookies, tokens, query params, or device IDs")
            appendLine("---")
        }
        val body = lines.joinToString("\n").let {
            if (it.length > MAX_ISSUE_LOG_CHARS) "…(truncated)…\n" + it.takeLast(MAX_ISSUE_LOG_CHARS) else it
        }.ifBlank { "(no events recorded yet)" }
        return "$header$body"
    }

    fun copyReportToClipboard(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("QuickDrop Logs", buildReport(context)))
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openGitHubIssue(context: Context): Boolean {
        val report = buildReport(context)
        val title = "Диагностика QuickDrop v${BuildConfig.VERSION_NAME}"
        val body = "Опишите проблему (например: скачало со 2-го раза):\n\n```\n$report\n```"
        val issueUrl = Uri.parse(REPO_ISSUES_NEW).buildUpon()
            .appendQueryParameter("title", title)
            .appendQueryParameter("body", body)
            .build()
        return try {
            val intent = Intent(Intent.ACTION_VIEW, issueUrl).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun formatTime(): String {
        return synchronized(timeFmt) {
            timeFmt.format(Date())
        }
    }
}
