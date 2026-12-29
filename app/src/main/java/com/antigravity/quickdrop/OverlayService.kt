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
import android.view.HapticFeedbackConstants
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
import kotlin.math.hypot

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

    private enum class Mode { COLLAPSED, BUBBLE, PANEL }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var windowManager: WindowManager

    private var overlayView: View? = null
    private lateinit var overlayRoot: LinearLayout
    private lateinit var expandedPanel: LinearLayout
    private lateinit var bubbleIcon: ImageView
    private lateinit var edgeTab: ImageView
    private lateinit var params: WindowManager.LayoutParams

    private var dismissView: View? = null
    private var dismissTarget: ImageView? = null
    private var isOverDismiss = false

    private var mode = Mode.COLLAPSED
    private var dockedRight = true
    private var anchorX = 0
    private var anchorY = 0

    private var bubbleSizePx = 0
    private var tabWidthPx = 0
    private var tabHeightPx = 0
    private var panelGapPx = 0
    private var edgeSnapPx = 0
    private var dragSlopPx = 0
    private var dismissRadiusPx = 0
    private var minY = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        bubbleSizePx = dp(46)
        tabWidthPx = dp(22)
        tabHeightPx = dp(52)
        panelGapPx = dp(6)
        edgeSnapPx = dp(24)
        dragSlopPx = dp(6)
        dismissRadiusPx = dp(76)
        minY = dp(24)

        createNotificationChannels()
        startForeground(NOTIF_ID, buildOverlayNotification())
        setupDismissOverlay()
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

    @SuppressLint("InflateParams")
    private fun setupDismissOverlay() {
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_dismiss, null)
        dismissTarget = view.findViewById(R.id.dismissTarget)

        val dParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }

        dismissView = view
        windowManager.addView(view, dParams)
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun setupOverlayView() {
        val view = LayoutInflater.from(this).inflate(R.layout.overlay_bubble, null)
        overlayRoot = view.findViewById(R.id.overlayRoot)
        expandedPanel = view.findViewById(R.id.expandedPanel)
        bubbleIcon = view.findViewById(R.id.bubbleIcon)
        edgeTab = view.findViewById(R.id.edgeTab)
        val btnPaste = view.findViewById<ImageButton>(R.id.btnPaste)
        val btnFolder = view.findViewById<ImageButton>(R.id.btnFolder)

        val metrics = resources.displayMetrics
        val defaultY = metrics.heightPixels / 3
        val defaultX = (metrics.widthPixels - bubbleSizePx - dp(10)).coerceAtLeast(0)
        val saved = Prefs.getBubbleState(this, defaultX, defaultY)

        anchorX = clampBubbleX(saved.x)
        anchorY = clampY(saved.y, if (saved.collapsed) tabHeightPx else bubbleSizePx)
        dockedRight = saved.dockedRight
        mode = if (saved.collapsed) Mode.COLLAPSED else Mode.BUBBLE

        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = anchorX
            y = anchorY
        }

        btnPaste.setOnClickListener {
            applyMode(Mode.BUBBLE, persist = true)
            startActivity(Intent(this, PasteActionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }

        btnFolder.setOnClickListener {
            applyMode(Mode.BUBBLE, persist = true)
            startActivity(Intent(this, FolderPickerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
        }

        attachBubbleTouchListener()
        attachEdgeTabTouchListener()

        overlayView = view
        windowManager.addView(view, params)
        applyMode(mode, persist = false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachBubbleTouchListener() {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        bubbleIcon.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = anchorX
                    initialY = anchorY
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!moved && (abs(dx) > dragSlopPx || abs(dy) > dragSlopPx)) {
                        moved = true
                        if (mode == Mode.PANEL) {
                            applyMode(Mode.BUBBLE, persist = false)
                        }
                        showDismissZone(true)
                    }
                    if (moved) {
                        anchorX = clampBubbleX(initialX + dx)
                        anchorY = clampY(initialY + dy, bubbleSizePx)
                        params.x = anchorX
                        params.y = anchorY
                        safeUpdateLayout()
                        updateDismissHover(event.rawX, event.rawY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    showDismissZone(false)
                    if (!moved) {
                        val next = if (mode == Mode.PANEL) Mode.BUBBLE else Mode.PANEL
                        applyMode(next, persist = false)
                    } else if (isOverDismiss) {
                        isOverDismiss = false
                        bubbleIcon.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        stopSelf()
                    } else {
                        val screenW = resources.displayMetrics.widthPixels
                        when {
                            anchorX <= edgeSnapPx -> {
                                dockedRight = false
                                applyMode(Mode.COLLAPSED, persist = true)
                            }
                            anchorX + bubbleSizePx >= screenW - edgeSnapPx -> {
                                dockedRight = true
                                applyMode(Mode.COLLAPSED, persist = true)
                            }
                            else -> {
                                applyMode(Mode.BUBBLE, persist = true)
                            }
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachEdgeTabTouchListener() {
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false
        var poppedToBubble = false

        edgeTab.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialY = anchorY
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    poppedToBubble = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!moved && (abs(dx) > dragSlopPx || abs(dy) > dragSlopPx)) {
                        moved = true
                        showDismissZone(true)
                    }
                    if (moved) {
                        val pulledAway = if (dockedRight) dx < -dp(28) else dx > dp(28)
                        if (pulledAway && !poppedToBubble) {
                            poppedToBubble = true
                            bubbleIcon.visibility = View.VISIBLE
                            edgeTab.visibility = View.GONE
                            expandedPanel.visibility = View.GONE
                        }

                        if (poppedToBubble) {
                            anchorX = clampBubbleX(event.rawX.toInt() - bubbleSizePx / 2)
                            anchorY = clampY(event.rawY.toInt() - bubbleSizePx / 2, bubbleSizePx)
                            params.x = anchorX
                            params.y = anchorY
                        } else {
                            val screenW = resources.displayMetrics.widthPixels
                            anchorY = clampY(initialY + dy, tabHeightPx)
                            params.x = if (dockedRight) (screenW - tabWidthPx).coerceAtLeast(0) else 0
                            params.y = anchorY
                        }
                        safeUpdateLayout()
                        updateDismissHover(event.rawX, event.rawY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    showDismissZone(false)
                    if (!moved) {
                        val screenW = resources.displayMetrics.widthPixels
                        anchorX = if (dockedRight) {
                            (screenW - bubbleSizePx - dp(12)).coerceAtLeast(0)
                        } else {
                            dp(12)
                        }
                        applyMode(Mode.BUBBLE, persist = true)
                    } else if (isOverDismiss) {
                        isOverDismiss = false
                        edgeTab.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        stopSelf()
                    } else if (poppedToBubble) {
                        val screenW = resources.displayMetrics.widthPixels
                        when {
                            anchorX <= edgeSnapPx -> {
                                dockedRight = false
                                applyMode(Mode.COLLAPSED, persist = true)
                            }
                            anchorX + bubbleSizePx >= screenW - edgeSnapPx -> {
                                dockedRight = true
                                applyMode(Mode.COLLAPSED, persist = true)
                            }
                            else -> {
                                applyMode(Mode.BUBBLE, persist = true)
                            }
                        }
                    } else {
                        applyMode(Mode.COLLAPSED, persist = true)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun applyMode(newMode: Mode, persist: Boolean) {
        mode = newMode
        val screenW = resources.displayMetrics.widthPixels

        when (newMode) {
            Mode.COLLAPSED -> {
                expandedPanel.visibility = View.GONE
                bubbleIcon.visibility = View.GONE
                edgeTab.visibility = View.VISIBLE
                if (dockedRight) {
                    edgeTab.setBackgroundResource(R.drawable.bg_edge_tab_right)
                    edgeTab.setImageResource(R.drawable.ic_chevron_left)
                    params.x = (screenW - tabWidthPx).coerceAtLeast(0)
                } else {
                    edgeTab.setBackgroundResource(R.drawable.bg_edge_tab_left)
                    edgeTab.setImageResource(R.drawable.ic_chevron_right)
                    params.x = 0
                }
                anchorY = clampY(anchorY, tabHeightPx)
                params.y = anchorY
            }
            Mode.BUBBLE -> {
                expandedPanel.visibility = View.GONE
                edgeTab.visibility = View.GONE
                bubbleIcon.visibility = View.VISIBLE
                anchorX = clampBubbleX(anchorX)
                anchorY = clampY(anchorY, bubbleSizePx)
                params.x = anchorX
                params.y = anchorY
            }
            Mode.PANEL -> {
                edgeTab.visibility = View.GONE
                bubbleIcon.visibility = View.VISIBLE
                expandedPanel.visibility = View.VISIBLE

                val openLeft = (anchorX + bubbleSizePx / 2) >= screenW / 2
                arrangePanelForSide(openLeft)

                expandedPanel.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
                )
                val panelW = expandedPanel.measuredWidth.coerceAtLeast(dp(94))

                params.x = if (openLeft) {
                    (anchorX - panelW - panelGapPx).coerceAtLeast(0)
                } else {
                    anchorX.coerceAtMost((screenW - bubbleSizePx - panelW - panelGapPx).coerceAtLeast(0))
                }
                anchorY = clampY(anchorY, bubbleSizePx)
                params.y = anchorY
            }
        }

        safeUpdateLayout()

        if (persist) {
            Prefs.setBubbleState(
                this,
                BubbleState(
                    x = anchorX,
                    y = anchorY,
                    collapsed = (mode == Mode.COLLAPSED),
                    dockedRight = dockedRight
                )
            )
        }
    }

    private fun arrangePanelForSide(openLeft: Boolean) {
        val lp = expandedPanel.layoutParams as LinearLayout.LayoutParams
        if (openLeft) {
            lp.marginStart = 0
            lp.marginEnd = panelGapPx
            expandedPanel.layoutParams = lp
            if (overlayRoot.getChildAt(0) !== expandedPanel) {
                overlayRoot.removeView(expandedPanel)
                overlayRoot.addView(expandedPanel, 0)
            }
        } else {
            lp.marginStart = panelGapPx
            lp.marginEnd = 0
            expandedPanel.layoutParams = lp
            val targetIndex = overlayRoot.indexOfChild(bubbleIcon) + 1
            if (overlayRoot.getChildAt(targetIndex) !== expandedPanel) {
                overlayRoot.removeView(expandedPanel)
                overlayRoot.addView(expandedPanel, (overlayRoot.indexOfChild(bubbleIcon) + 1))
            }
        }
    }

    private fun showDismissZone(show: Boolean) {
        val view = dismissView ?: return
        val target = dismissTarget ?: return
        if (show) {
            isOverDismiss = false
            target.setBackgroundResource(R.drawable.bg_dismiss_zone)
            target.scaleX = 1f
            target.scaleY = 1f
            view.alpha = 0f
            view.visibility = View.VISIBLE
            view.animate().alpha(1f).setDuration(140).start()
        } else {
            view.visibility = View.GONE
            target.scaleX = 1f
            target.scaleY = 1f
        }
    }

    private fun updateDismissHover(rawX: Float, rawY: Float) {
        val target = dismissTarget ?: return
        val view = dismissView ?: return
        if (view.visibility != View.VISIBLE) return

        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        val cx = loc[0] + target.width / 2f
        val cy = loc[1] + target.height / 2f
        val dist = hypot((rawX - cx).toDouble(), (rawY - cy).toDouble())
        val nowOver = dist <= dismissRadiusPx

        if (nowOver != isOverDismiss) {
            isOverDismiss = nowOver
            if (nowOver) {
                target.setBackgroundResource(R.drawable.bg_dismiss_zone_active)
                target.animate().scaleX(1.18f).scaleY(1.18f).setDuration(110).start()
                target.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            } else {
                target.setBackgroundResource(R.drawable.bg_dismiss_zone)
                target.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
            }
        }
    }

    private fun safeUpdateLayout() {
        val view = overlayView ?: return
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun clampBubbleX(x: Int): Int {
        val maxX = (resources.displayMetrics.widthPixels - bubbleSizePx).coerceAtLeast(0)
        return x.coerceIn(0, maxX)
    }

    private fun clampY(y: Int, viewHeight: Int): Int {
        val maxY = (resources.displayMetrics.heightPixels - viewHeight - dp(12)).coerceAtLeast(minY)
        return y.coerceIn(minY, maxY)
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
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
        dismissView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        dismissView = null
        dismissTarget = null
        super.onDestroy()
    }
}
