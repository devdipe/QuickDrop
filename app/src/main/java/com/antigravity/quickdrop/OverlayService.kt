package com.antigravity.quickdrop

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.antigravity.quickdrop.START"
        const val ACTION_STOP = "com.antigravity.quickdrop.STOP"
        const val ACTION_DOWNLOAD_URL = "com.antigravity.quickdrop.DOWNLOAD_URL"
        const val EXTRA_URL = "extra_url"

        private const val CHANNEL_OVERLAY = "quickdrop_overlay"
        private const val CHANNEL_DOWNLOAD = "quickdrop_downloads"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var windowManager: WindowManager
    private var overlayView: View? = null
    private lateinit var params: WindowManager.LayoutParams
    private var isExpanded = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannels()
        startForeground(NOTIF_ID, buildOverlayNotification())
        setupOverlayView()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_DOWNLOAD_URL -> {
                val url = intent.getStringExtra(EXTRA_URL)
                if (!url.isNullOrBlank()) {
                    handleDownload(url)
                }
            }
        }
        return START_STICKY
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun setupOverlayView() {
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_bubble, null)
        val bubble = view.findViewById<ImageView>(R.id.bubbleIcon)
        val panel = view.findViewById<LinearLayout>(R.id.expandedPanel)
        val btnPaste = view.findViewById<ImageButton>(R.id.btnPaste)
        val btnFolder = view.findViewById<ImageButton>(R.id.btnFolder)

        val metrics = resources.displayMetrics
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 0
            y = metrics.heightPixels / 3
        }

        btnPaste.setOnClickListener {
            togglePanel(panel, false)
            val intent = Intent(this, PasteActionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }

        btnFolder.setOnClickListener {
            togglePanel(panel, false)
            val intent = Intent(this, FolderPickerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (initialTouchX - event.rawX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 10 || abs(dy) > 10) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        togglePanel(panel, !isExpanded)
                    } else {
                        // Snap to nearest side edge
                        val screenW = resources.displayMetrics.widthPixels
                        params.x = if (params.x > screenW / 2) screenW - view.width else 0
                        windowManager.updateViewLayout(view, params)
                    }
                    true
                }
                else -> false
            }
        }

        overlayView = view
        windowManager.addView(view, params)
    }

    private fun togglePanel(panel: View, expand: Boolean) {
        isExpanded = expand
        panel.visibility = if (expand) View.VISIBLE else View.GONE
    }

    private fun handleDownload(url: String) {
        val folderUri = Prefs.getSaveUri(this)
        if (folderUri == null) {
            Prefs.setPendingUrl(this, url)
            val intent = Intent(this, FolderPickerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            return
        }

        Toast.makeText(this, "Скачиваю…", Toast.LENGTH_SHORT).show()
        scope.launch {
            val result = MediaDownloader.download(this@OverlayService, url, folderUri)
            withContext(Dispatchers.Main) {
                when (result) {
                    is DownloadResult.Success -> {
                        val msg = if (result.count == 1) {
                            "Сохранено: ${result.firstFileName}"
                        } else {
                            "Сохранено файлов: ${result.count}"
                        }
                        Toast.makeText(this@OverlayService, msg, Toast.LENGTH_LONG).show()
                        notifyDownload(msg)
                    }
                    is DownloadResult.Error -> {
                        Toast.makeText(this@OverlayService, result.message, Toast.LENGTH_LONG).show()
                        notifyDownload(result.message)
                    }
                }
            }
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_OVERLAY,
                    getString(R.string.overlay_channel_name),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_DOWNLOAD,
                    getString(R.string.download_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
    }

    private fun buildOverlayNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_OVERLAY)
            .setSmallIcon(R.drawable.ic_bubble_main)
            .setContentTitle("QuickDrop активен")
            .setContentText("Иконка закреплена поверх экрана")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    private fun notifyDownload(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val n = NotificationCompat.Builder(this, CHANNEL_DOWNLOAD)
            .setSmallIcon(R.drawable.ic_bubble_main)
            .setContentTitle("QuickDrop")
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        nm.notify((System.currentTimeMillis() and 0xFFFF).toInt(), n)
    }

    override fun onDestroy() {
        isRunning = false
        scope.cancel()
        overlayView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        super.onDestroy()
    }
}
