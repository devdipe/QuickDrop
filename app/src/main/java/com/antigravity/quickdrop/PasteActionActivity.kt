package com.antigravity.quickdrop

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class PasteActionActivity : AppCompatActivity() {

    companion object {
        fun extractFirstUrl(text: String?): String? {
            if (text.isNullOrBlank()) return null
            val regex = Regex("https?://\\S+")
            return regex.find(text)?.value?.trimEnd('.', ',', ')', ']', '>', '"', '\'')
        }
    }

    private var handled = false
    private var retriedFallback = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val fallbackRunnable = Runnable {
        if (!handled && !isFinishing) {
            if (!hasWindowFocus() && !retriedFallback) {
                retriedFallback = true
                mainHandler.postDelayed({
                    if (!handled && !isFinishing) {
                        handled = true
                        readClipboardAndProceed()
                    }
                }, 250L)
            } else {
                handled = true
                readClipboardAndProceed()
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            handled = true
            mainHandler.removeCallbacksAndMessages(null)
            readClipboardAndProceed()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!handled) {
            mainHandler.postDelayed(fallbackRunnable, 450L)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        overridePendingTransition(0, 0)
    }

    @Suppress("DEPRECATION")
    private fun finishNoAnim() {
        finish()
        overridePendingTransition(0, 0)
    }

    private fun readClipboardAndProceed() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip
        val rawText = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
        } else {
            null
        }

        val url = extractFirstUrl(rawText)
        if (url.isNullOrBlank()) {
            Toast.makeText(this, "В буфере обмена нет ссылки", Toast.LENGTH_SHORT).show()
            finishNoAnim()
            return
        }

        val rawUri = Prefs.getSaveUri(this)
        val usableUri = Prefs.getUsableSaveUri(this)
        if (usableUri == null) {
            Prefs.setPendingUrl(this, url)
            val msg = if (rawUri != null) {
                "Подтвердите доступ к папке сохранения"
            } else {
                "Выберите папку для сохранения"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            startActivity(Intent(this, FolderPickerActivity::class.java))
            finishNoAnim()
            return
        }

        val serviceIntent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_DOWNLOAD_URL
            putExtra(OverlayService.EXTRA_URL, url)
        }
        startForegroundService(serviceIntent)
        finishNoAnim()
    }
}
