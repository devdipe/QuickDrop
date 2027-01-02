package com.antigravity.quickdrop

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

class OverlayService : Service() {

    companion object {
        const val ACTION_START = "com.antigravity.quickdrop.START"
        const val ACTION_STOP = "com.antigravity.quickdrop.STOP"
        const val ACTION_DOWNLOAD_URL = "com.antigravity.quickdrop.DOWNLOAD_URL"
        const val EXTRA_URL = "extra_url"

        private const val CHANNEL_OVERLAY = "quickdrop_overlay"
        private const val CHANNEL_DOWNLOAD = "quickdrop_downloads"
        private const val NOTIF_OVERLAY_ID = 1001
        private const val NOTIF_PROGRESS_ID = 1002
        private const val NOTIF_DONE_ID = 1003
        private const val NOTIF_UPDATE_ID = 1004
        private const val UPDATE_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        private const val UPDATE_MIN_GAP_MS = 30L * 60L * 1000L

        @Volatile
        var isRunning: Boolean = false
            private set
    }

    private enum class Mode { COLLAPSED, BUBBLE, PANEL }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val downloadQueue = Channel<String>(Channel.UNLIMITED)
    private val pendingCount = AtomicInteger(0)
    private val batchTotal = AtomicInteger(0)
    private val batchDone = AtomicInteger(0)
    private val batchFailed = AtomicInteger(0)
    private val batchGen = AtomicInteger(0)

    private var hideBadgeJob: Job? = null
    private var lastNotifTimeMs = 0L

    @Volatile
    private var progressVisible = false
    @Volatile
    private var currentBadgeText = ""
    @Volatile
    private var currentPercent = -1

    private lateinit var windowManager: WindowManager

    private var overlayView: View? = null
    private lateinit var overlayRoot: LinearLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var topRow: LinearLayout
    private lateinit var expandedPanel: LinearLayout
    private lateinit var bubbleContainer: FrameLayout
    private lateinit var bubbleScaleGroup: FrameLayout
    private lateinit var bubbleIcon: FillableIconView
    private lateinit var progressRing: CircleProgressRingView
    private lateinit var edgeTabContainer: FrameLayout
    private lateinit var edgeTab: FillableIconView
    private lateinit var tvProgressSide: TextView
    private lateinit var tvProgressBelow: TextView
    private lateinit var params: WindowManager.LayoutParams

    private var dismissView: View? = null
    private var dismissTarget: ImageView? = null
    private var isOverDismiss = false

    private var mode = Mode.COLLAPSED
    private var dockedRight = true
    private var anchorX = 0
    private var anchorY = 0
    private var isReadingClipboard = false

    private var bubbleSizePx = 0
    private var tabWidthPx = 0
    private var tabHeightPx = 0
    private var panelGapPx = 0
    private var edgeSnapPx = 0
    private var dragSlopPx = 0
    private var dismissRadiusPx = 0
    private var minY = 0
    private var lastScreenW = 0
    private var lastScreenH = 0
    private var inertiaCallback: Choreographer.FrameCallback? = null
    private val settleInterpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppLogger.init(this)
        isRunning = true
        AppLogger.log("SVC", "OverlayService created", this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        bubbleSizePx = dp(56)
        tabWidthPx = dp(22)
        tabHeightPx = dp(62)
        panelGapPx = dp(6)
        edgeSnapPx = dp(24)
        dragSlopPx = dp(6)
        dismissRadiusPx = dp(76)
        minY = 0

        createNotificationChannels()
        startForeground(NOTIF_OVERLAY_ID, buildOverlayNotification())
        setupDismissOverlay()
        setupOverlayView()
        startQueueWorker()
        startPeriodicUpdateChecker()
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
                    enqueueDownload(url)
                }
            }
        }
        return START_STICKY
    }

    private fun enqueueDownload(url: String) {
        val rawUri = Prefs.getSaveUri(this)
        val folderUri = Prefs.getUsableSaveUri(this)
        if (folderUri == null) {
            Prefs.setPendingUrl(this, url)
            val msg = if (rawUri != null) {
                "Подтвердите доступ к папке сохранения"
            } else {
                "Выберите папку для сохранения"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            val intent = Intent(this, FolderPickerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            return
        }

        val nowPending = pendingCount.incrementAndGet()
        val newTotal = batchTotal.incrementAndGet()
        if (nowPending == 1 && newTotal == 1) {
            batchGen.incrementAndGet()
        }
        downloadQueue.trySend(url)

        hideBadgeJob?.cancel()
        if (nowPending > 1) {
            Toast.makeText(this, "В очереди (#$nowPending)", Toast.LENGTH_SHORT).show()
            val badge = currentBadgeText.substringBefore("·").ifBlank { "…" }
            val extra = nowPending - 1
            updateOverlayProgress("$badge·$extra", currentPercent, visible = true)
        } else {
            updateOverlayProgress("…", -1, visible = true)
            updateProgressNotification(-1, "В очереди…", remaining = 0, force = true)
        }
    }

    private fun startQueueWorker() {
        scope.launch {
            for (url in downloadQueue) {
                val activeGen = batchGen.get()
                val folderUri = Prefs.getUsableSaveUri(this@OverlayService)
                if (folderUri == null) {
                    val left = pendingCount.decrementAndGet().coerceAtLeast(0)
                    Prefs.setPendingUrl(this@OverlayService, url)
                    withContext(Dispatchers.Main) {
                        if (left == 0 && batchGen.get() == activeGen && pendingCount.get() == 0) {
                            finishBatch(activeGen, lastMessage = "Подтвердите доступ к папке сохранения", isError = true)
                        }
                        startActivity(Intent(this@OverlayService, FolderPickerActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        })
                    }
                    continue
                }

                val remainingAfterThis = (pendingCount.get() - 1).coerceAtLeast(0)
                withContext(Dispatchers.Main) {
                    if (batchGen.get() == activeGen && pendingCount.get() > 0) {
                        updateOverlayProgress(formatBadgeText(-1, remainingAfterThis), -1, visible = true)
                        updateProgressNotification(-1, "Поиск медиа…", remainingAfterThis, force = true)
                    }
                }

                val startMs = System.currentTimeMillis()
                AppLogger.log("QUEUE", "start gen=$activeGen url=${AppLogger.sanitizeUrl(url)}", this@OverlayService)
                val result = MediaDownloader.download(
                    context = this@OverlayService,
                    inputUrl = url,
                    folderUri = folderUri
                ) { pct, statusText ->
                    val rem = (pendingCount.get() - 1).coerceAtLeast(0)
                    val badge = formatBadgeText(pct, rem)
                    scope.launch(Dispatchers.Main) {
                        if (batchGen.get() == activeGen && pendingCount.get() > 0) {
                            updateOverlayProgress(badge, pct, visible = true)
                            updateProgressNotification(
                                percent = pct,
                                statusText = statusText,
                                remaining = rem,
                                force = (pct == 100)
                            )
                        }
                    }
                }
                val elapsedMs = System.currentTimeMillis() - startMs

                val left = pendingCount.decrementAndGet().coerceAtLeast(0)
                when (result) {
                    is DownloadResult.Success -> {
                        AppLogger.log("QUEUE", "ok count=${result.count} q=${result.qualityLabel.ifBlank { "-" }} ${elapsedMs}ms", this@OverlayService)
                        batchDone.incrementAndGet()
                        val qualitySuffix = if (result.qualityLabel.isNotBlank()) " (${result.qualityLabel})" else ""
                        val msg = if (result.count == 1) {
                            "Сохранено: ${result.firstFileName}$qualitySuffix"
                        } else {
                            "Сохранено файлов: ${result.count}$qualitySuffix"
                        }
                        withContext(Dispatchers.Main) {
                            if (left == 0 && batchGen.get() == activeGen && pendingCount.get() == 0) {
                                finishBatch(activeGen, lastMessage = msg)
                            } else {
                                Toast.makeText(this@OverlayService, msg, Toast.LENGTH_SHORT).show()
                                updateProgressNotification(0, "Следующая ссылка…", (pendingCount.get() - 1).coerceAtLeast(0), force = true)
                            }
                        }
                    }
                    is DownloadResult.FolderAccessLost -> {
                        AppLogger.log("SAF", "access_lost ${elapsedMs}ms: ${result.message}", this@OverlayService)
                        batchFailed.incrementAndGet()
                        Prefs.setPendingUrl(this@OverlayService, url)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@OverlayService, result.message, Toast.LENGTH_LONG).show()
                            if (left == 0 && batchGen.get() == activeGen && pendingCount.get() == 0) {
                                finishBatch(activeGen, lastMessage = result.message, isError = true)
                            }
                            startActivity(Intent(this@OverlayService, FolderPickerActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            })
                        }
                    }
                    is DownloadResult.Error -> {
                        AppLogger.log("ERR", "dl_failed ${elapsedMs}ms: ${result.message}", this@OverlayService)
                        batchFailed.incrementAndGet()
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@OverlayService, result.message, Toast.LENGTH_LONG).show()
                            if (left == 0 && batchGen.get() == activeGen && pendingCount.get() == 0) {
                                finishBatch(activeGen, lastMessage = result.message, isError = true)
                            } else {
                                notifyDone(result.message)
                                updateProgressNotification(0, "Следующая ссылка…", (pendingCount.get() - 1).coerceAtLeast(0), force = true)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun finishBatch(expectedGen: Int, lastMessage: String, isError: Boolean = false) {
        if (batchGen.get() != expectedGen || pendingCount.get() > 0) return

        val total = batchTotal.getAndSet(0)
        val done = batchDone.getAndSet(0)
        val failed = batchFailed.getAndSet(0)

        val nm = getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIF_PROGRESS_ID)

        val summary = if (total > 1) {
            if (failed > 0) {
                "Очередь завершена: $done/$total (ошибок: $failed)"
            } else {
                "Очередь завершена: скачано $done из $total"
            }
        } else {
            lastMessage
        }

        if (!isError || total > 1) {
            Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
        }
        notifyDone(summary)

        val allFailed = failed == total && total > 0
        updateOverlayProgress(if (allFailed) "!" else "100%", if (allFailed) 0 else 100, visible = true)
        hideBadgeJob?.cancel()
        hideBadgeJob = scope.launch(Dispatchers.Main) {
            delay(1600)
            if (batchGen.get() == expectedGen && pendingCount.get() == 0) {
                updateOverlayProgress("", 0, visible = false)
            }
        }
    }

    private fun formatBadgeText(percent: Int, remaining: Int): String {
        val pctPart = if (percent < 0) "…" else "$percent%"
        return if (remaining > 0) "$pctPart·$remaining" else pctPart
    }

    private fun updateOverlayProgress(text: String, percent: Int, visible: Boolean) {
        val prevGravity = params.gravity
        val prevX = params.x
        val prevY = params.y
        val wasVisible = progressVisible

        progressVisible = visible
        currentBadgeText = text
        currentPercent = percent
        if (visible && text.isNotEmpty()) {
            if (tvProgressSide.text.toString() != text) {
                tvProgressSide.text = text
            }
            if (tvProgressBelow.text.toString() != text) {
                tvProgressBelow.text = text
            }
        }
        syncProgressBadgePlacement()

        // Calling updateViewLayout on every percent tick forces WindowManager to
        // re-position the window asynchronously, making the edge arrow jump on OxygenOS/MIUI.
        if (params.gravity != prevGravity || params.x != prevX || params.y != prevY || wasVisible != visible) {
            safeUpdateLayout()
        }
    }

    private fun syncProgressBadgePlacement() {
        if (!progressVisible) {
            if (tvProgressSide.visibility != View.GONE) tvProgressSide.visibility = View.GONE
            if (tvProgressBelow.visibility != View.GONE) tvProgressBelow.visibility = View.GONE
            progressRing.setProgress(0, visible = false)
            bubbleIcon.setFillProgress(0, visible = false)
            edgeTab.setFillProgress(0, visible = false)
            return
        }

        val showIconFill = currentBadgeText != "!"
        if (mode == Mode.COLLAPSED) {
            progressRing.setProgress(0, visible = false)
            if (tvProgressBelow.visibility != View.GONE) tvProgressBelow.visibility = View.GONE
            if (tvProgressSide.visibility != View.VISIBLE) tvProgressSide.visibility = View.VISIBLE
            arrangeSideBadgeForEdge(dockedRight)
            params.gravity = if (dockedRight) {
                Gravity.TOP or Gravity.END
            } else {
                Gravity.TOP or Gravity.START
            }
            params.x = 0
            bubbleIcon.setFillProgress(0, visible = false)
            edgeTab.setFillProgress(currentPercent, visible = showIconFill)
        } else {
            if (tvProgressSide.visibility != View.GONE) tvProgressSide.visibility = View.GONE
            if (tvProgressBelow.visibility != View.VISIBLE) tvProgressBelow.visibility = View.VISIBLE
            progressRing.setProgress(currentPercent, visible = true)
            edgeTab.setFillProgress(0, visible = false)
            bubbleIcon.setFillProgress(currentPercent, visible = showIconFill)
        }
    }

    private fun arrangeSideBadgeForEdge(onRightEdge: Boolean) {
        overlayRoot.gravity = Gravity.CENTER_VERTICAL or if (onRightEdge) Gravity.END else Gravity.START
        if (onRightEdge) {
            if (overlayRoot.getChildAt(0) !== tvProgressSide) {
                overlayRoot.removeView(tvProgressSide)
                overlayRoot.addView(tvProgressSide, 0)
            }
        } else {
            if (overlayRoot.getChildAt(overlayRoot.childCount - 1) !== tvProgressSide) {
                overlayRoot.removeView(tvProgressSide)
                overlayRoot.addView(tvProgressSide)
            }
        }
    }

    private fun updateProgressNotification(
        percent: Int,
        statusText: String,
        remaining: Int,
        force: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastNotifTimeMs) < 220L) return
        lastNotifTimeMs = now

        val title = if (percent < 0) "QuickDrop · Загрузка…" else "QuickDrop · $percent%"
        val queueSuffix = if (remaining > 0) " · в очереди: $remaining" else ""
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val nm = getSystemService(NotificationManager::class.java)
        val n = NotificationCompat.Builder(this, CHANNEL_DOWNLOAD)
            .setSmallIcon(R.drawable.ic_bubble_main)
            .setContentTitle(title)
            .setContentText("$statusText$queueSuffix")
            .setContentIntent(openIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .build()
        nm.notify(NOTIF_PROGRESS_ID, n)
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
        mainColumn = view.findViewById(R.id.mainColumn)
        topRow = view.findViewById(R.id.topRow)
        expandedPanel = view.findViewById(R.id.expandedPanel)
        bubbleContainer = view.findViewById(R.id.bubbleContainer)
        bubbleScaleGroup = view.findViewById(R.id.bubbleScaleGroup)
        bubbleIcon = view.findViewById(R.id.bubbleIcon)
        progressRing = view.findViewById(R.id.progressRing)
        edgeTabContainer = view.findViewById(R.id.edgeTabContainer)
        edgeTab = view.findViewById(R.id.edgeTab)
        tvProgressSide = view.findViewById(R.id.tvProgressSide)
        tvProgressBelow = view.findViewById(R.id.tvProgressBelow)
        val btnPaste = view.findViewById<ImageButton>(R.id.btnPaste)
        val btnFolder = view.findViewById<ImageButton>(R.id.btnFolder)

        val (screenW, screenH) = currentScreenSize()
        lastScreenW = screenW
        lastScreenH = screenH
        val defaultY = screenH / 3
        val defaultX = (screenW - bubbleSizePx - dp(10)).coerceAtLeast(0)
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
            tryReadClipboardFromOverlay()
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

    private fun cancelInertia() {
        inertiaCallback?.let { cb ->
            Choreographer.getInstance().removeFrameCallback(cb)
        }
        inertiaCallback = null
    }

    private fun animateViewScale(view: View, scale: Float, durationMs: Long) {
        view.animate()
            .scaleX(scale)
            .scaleY(scale)
            .setDuration(durationMs)
            .setInterpolator(settleInterpolator)
            .start()
    }

    private fun triggerBounceFeedback(target: View, impactSpeed: Float) {
        if (impactSpeed < 300f) return
        val squash = (0.95f - (impactSpeed / 5000f).coerceIn(0f, 0.08f))
        target.scaleX = squash
        target.scaleY = squash
        animateViewScale(target, 1f, 190L)
        if (impactSpeed > 450f) {
            target.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    private fun shapeThrowComponent(rawPxPerSec: Float, thresholdDp: Float, rangeDp: Float): Float {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val absDp = abs(rawPxPerSec) / density
        val sign = if (rawPxPerSec < 0f) -1f else 1f
        val gain = if (absDp < thresholdDp) {
            // Below threshold: very weak gentle settle so short drags stay accurate
            val t = (absDp / thresholdDp).coerceIn(0f, 1f)
            0.12f * t * t
        } else {
            // Above threshold: smooth exponential ramp for intentional flings
            val over = ((absDp - thresholdDp) / rangeDp).coerceIn(0f, 1.8f)
            val expNorm = (exp(over * 1.15) - 1.0) / (exp(1.15) - 1.0)
            (0.12f + 0.98f * expNorm.toFloat()).coerceAtMost(1.35f)
        }
        return sign * absDp * gain * density
    }

    private fun animateBubbleInertia(initialVx: Float, initialVy: Float) {
        cancelInertia()
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        // Higher threshold on X because phone screens are narrower than they are tall
        var vx = shapeThrowComponent(initialVx, thresholdDp = 540f, rangeDp = 920f)
        var vy = shapeThrowComponent(initialVy, thresholdDp = 420f, rangeDp = 860f)
        val maxPx = 4400f * (density / 2.75f).coerceIn(0.75f, 1.6f)
        vx = vx.coerceIn(-maxPx, maxPx)
        vy = vy.coerceIn(-maxPx, maxPx)

        val releaseSpeed = hypot(vx.toDouble(), vy.toDouble()).toFloat()
        val releaseSpeedDp = releaseSpeed / density

        // Gentle release: tuck immediately if near edge, or stay right where placed
        val initialScreenW = currentScreenSize().first
        if (releaseSpeedDp < 90f) {
            when {
                anchorX <= edgeSnapPx -> {
                    dockedRight = false
                    applyMode(Mode.COLLAPSED, persist = true)
                }
                anchorX + bubbleSizePx >= initialScreenW - edgeSnapPx -> {
                    dockedRight = true
                    applyMode(Mode.COLLAPSED, persist = true)
                }
                else -> applyMode(Mode.BUBBLE, persist = true)
            }
            return
        }

        var posX = anchorX.toFloat()
        var posY = anchorY.toFloat()
        var lastFrameNs = 0L
        val bounceRestitution = 0.58f
        val friction = 3.3f
        val stopSpeed = 48f
        val hardFling = releaseSpeedDp >= 380f

        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!isRunning || overlayView == null || inertiaCallback !== this) return

                if (lastFrameNs == 0L) {
                    lastFrameNs = frameTimeNanos
                    Choreographer.getInstance().postFrameCallback(this)
                    return
                }

                val dt = ((frameTimeNanos - lastFrameNs) / 1_000_000_000.0).toFloat().coerceIn(0.004f, 0.032f)
                lastFrameNs = frameTimeNanos

                val (screenW, screenH) = currentScreenSize()
                val maxX = (screenW - bubbleSizePx).coerceAtLeast(0).toFloat()
                val maxY = (screenH - bubbleSizePx).coerceAtLeast(0).toFloat()
                val minYf = minY.toFloat()

                posX += vx * dt
                posY += vy * dt

                var bounced = false
                var impactSpeed = 0f

                if (posX < 0f) {
                    posX = 0f
                    if (vx < 0f) {
                        impactSpeed = maxOf(impactSpeed, abs(vx))
                        vx = -vx * bounceRestitution
                        bounced = true
                    }
                } else if (posX > maxX) {
                    posX = maxX
                    if (vx > 0f) {
                        impactSpeed = maxOf(impactSpeed, abs(vx))
                        vx = -vx * bounceRestitution
                        bounced = true
                    }
                }

                if (posY < minYf) {
                    posY = minYf
                    if (vy < 0f) {
                        impactSpeed = maxOf(impactSpeed, abs(vy))
                        vy = -vy * bounceRestitution
                        bounced = true
                    }
                } else if (posY > maxY) {
                    posY = maxY
                    if (vy > 0f) {
                        impactSpeed = maxOf(impactSpeed, abs(vy))
                        vy = -vy * bounceRestitution
                        bounced = true
                    }
                }

                if (bounced) {
                    triggerBounceFeedback(bubbleScaleGroup, impactSpeed)
                }

                // Exponential friction for silky gradual fade-out
                val decay = exp((-friction * dt).toDouble()).toFloat()
                vx *= decay
                vy *= decay

                anchorX = posX.toInt()
                anchorY = posY.toInt()
                params.gravity = Gravity.TOP or Gravity.START
                params.x = anchorX
                params.y = anchorY
                safeUpdateLayout()

                val speedNow = hypot(vx.toDouble(), vy.toDouble()).toFloat()
                if (speedNow <= stopSpeed) {
                    inertiaCallback = null
                    when {
                        !hardFling && anchorX <= edgeSnapPx -> {
                            dockedRight = false
                            applyMode(Mode.COLLAPSED, persist = true)
                        }
                        !hardFling && anchorX + bubbleSizePx >= screenW - edgeSnapPx -> {
                            dockedRight = true
                            applyMode(Mode.COLLAPSED, persist = true)
                        }
                        else -> applyMode(Mode.BUBBLE, persist = true)
                    }
                } else {
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
        }
        inertiaCallback = callback
        Choreographer.getInstance().postFrameCallback(callback)
    }

    private fun animateEdgeTabInertia(initialVy: Float) {
        cancelInertia()
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        var vy = shapeThrowComponent(initialVy, thresholdDp = 460f, rangeDp = 860f)
        val maxPx = 4000f * (density / 2.75f).coerceIn(0.75f, 1.6f)
        vy = vy.coerceIn(-maxPx, maxPx)
        if ((abs(vy) / density) < 80f) {
            applyMode(Mode.COLLAPSED, persist = true)
            return
        }

        var posY = anchorY.toFloat()
        var lastFrameNs = 0L
        val bounceRestitution = 0.54f
        val friction = 3.5f
        val stopSpeed = 48f

        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!isRunning || overlayView == null || inertiaCallback !== this) return

                if (lastFrameNs == 0L) {
                    lastFrameNs = frameTimeNanos
                    Choreographer.getInstance().postFrameCallback(this)
                    return
                }

                val dt = ((frameTimeNanos - lastFrameNs) / 1_000_000_000.0).toFloat().coerceIn(0.004f, 0.032f)
                lastFrameNs = frameTimeNanos

                val maxY = (currentScreenSize().second - tabHeightPx).coerceAtLeast(0).toFloat()
                val minYf = minY.toFloat()

                posY += vy * dt
                var impactSpeed = 0f
                if (posY < minYf) {
                    posY = minYf
                    if (vy < 0f) {
                        impactSpeed = abs(vy)
                        vy = -vy * bounceRestitution
                    }
                } else if (posY > maxY) {
                    posY = maxY
                    if (vy > 0f) {
                        impactSpeed = abs(vy)
                        vy = -vy * bounceRestitution
                    }
                }
                if (impactSpeed > 0f) {
                    triggerBounceFeedback(edgeTab, impactSpeed)
                }

                vy *= exp((-friction * dt).toDouble()).toFloat()

                anchorY = posY.toInt()
                params.y = anchorY
                safeUpdateLayout()

                if (abs(vy) <= stopSpeed) {
                    inertiaCallback = null
                    applyMode(Mode.COLLAPSED, persist = true)
                } else {
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
        }
        inertiaCallback = callback
        Choreographer.getInstance().postFrameCallback(callback)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachBubbleTouchListener() {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false
        var velocityTracker: VelocityTracker? = null
        var smoothVx = 0f
        var smoothVy = 0f

        bubbleIcon.setOnTouchListener { _, event ->
            val rawEvent = MotionEvent.obtain(event)
            rawEvent.setLocation(event.rawX, event.rawY)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelInertia()
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(rawEvent) }
                    smoothVx = 0f
                    smoothVy = 0f

                    initialX = anchorX
                    initialY = anchorY
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    animateViewScale(bubbleScaleGroup, 1.05f, 95L)
                    rawEvent.recycle()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.let { vt ->
                        vt.addMovement(rawEvent)
                        vt.computeCurrentVelocity(1000, 4600f)
                        // Low-pass filter keeps momentum feeling smooth and organic
                        smoothVx = smoothVx * 0.55f + vt.xVelocity * 0.45f
                        smoothVy = smoothVy * 0.55f + vt.yVelocity * 0.45f
                    }
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (!moved && (abs(dx) > dragSlopPx || abs(dy) > dragSlopPx)) {
                        moved = true
                        if (mode == Mode.PANEL) {
                            mode = Mode.BUBBLE
                            expandedPanel.visibility = View.GONE
                            syncProgressBadgePlacement()
                        }
                        showDismissZone(true)
                    }
                    if (moved) {
                        anchorX = clampBubbleX(initialX + dx)
                        anchorY = clampY(initialY + dy, bubbleSizePx)
                        params.gravity = Gravity.TOP or Gravity.START
                        params.x = anchorX
                        params.y = anchorY
                        safeUpdateLayout()
                        updateDismissHover(event.rawX, event.rawY)

                        val speed = hypot(smoothVx.toDouble(), smoothVy.toDouble()).toFloat()
                        val density = resources.displayMetrics.density.coerceAtLeast(1f)
                        val speedDp = speed / density
                        val targetScale = (1.03f + ((speedDp - 250f) / 1500f).coerceIn(0f, 0.06f))
                        bubbleScaleGroup.scaleX = bubbleScaleGroup.scaleX * 0.7f + targetScale * 0.3f
                        bubbleScaleGroup.scaleY = bubbleScaleGroup.scaleY * 0.7f + targetScale * 0.3f
                    }
                    rawEvent.recycle()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.let { vt ->
                        vt.addMovement(rawEvent)
                        vt.computeCurrentVelocity(1000, 4600f)
                        smoothVx = smoothVx * 0.5f + vt.xVelocity * 0.5f
                        smoothVy = smoothVy * 0.5f + vt.yVelocity * 0.5f
                        vt.recycle()
                    }
                    velocityTracker = null
                    rawEvent.recycle()

                    animateViewScale(bubbleScaleGroup, 1f, 240L)
                    showDismissZone(false)
                    if (!moved) {
                        val next = if (mode == Mode.PANEL) Mode.BUBBLE else Mode.PANEL
                        applyMode(next, persist = false)
                    } else if (isOverDismiss) {
                        isOverDismiss = false
                        bubbleIcon.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        stopSelf()
                    } else {
                        animateBubbleInertia(smoothVx, smoothVy)
                    }
                    true
                }
                else -> {
                    rawEvent.recycle()
                    false
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachEdgeTabTouchListener() {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false
        var poppedToBubble = false
        var velocityTracker: VelocityTracker? = null
        var smoothVx = 0f
        var smoothVy = 0f

        edgeTab.setOnTouchListener { _, event ->
            val rawEvent = MotionEvent.obtain(event)
            rawEvent.setLocation(event.rawX, event.rawY)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelInertia()
                    velocityTracker?.recycle()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(rawEvent) }
                    smoothVx = 0f
                    smoothVy = 0f

                    val screenW = currentScreenSize().first
                    initialX = if (dockedRight) (screenW - bubbleSizePx).coerceAtLeast(0) else 0
                    initialY = anchorY
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    poppedToBubble = false
                    animateViewScale(edgeTab, 1.06f, 95L)
                    rawEvent.recycle()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.let { vt ->
                        vt.addMovement(rawEvent)
                        vt.computeCurrentVelocity(1000, 4600f)
                        smoothVx = smoothVx * 0.55f + vt.xVelocity * 0.45f
                        smoothVy = smoothVy * 0.55f + vt.yVelocity * 0.45f
                    }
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
                            mode = Mode.BUBBLE
                            edgeTab.scaleX = 1f
                            edgeTab.scaleY = 1f
                            params.gravity = Gravity.TOP or Gravity.START
                            bubbleContainer.visibility = View.VISIBLE
                            edgeTabContainer.visibility = View.GONE
                            expandedPanel.visibility = View.GONE
                            syncProgressBadgePlacement()
                            animateViewScale(bubbleScaleGroup, 1.05f, 110L)
                        }

                        if (poppedToBubble) {
                            // Use relative deltas instead of event.rawY so status bar height never causes a vertical teleport
                            params.gravity = Gravity.TOP or Gravity.START
                            anchorX = clampBubbleX(initialX + dx)
                            anchorY = clampY(initialY + dy, bubbleSizePx)
                            params.x = anchorX
                            params.y = anchorY
                        } else {
                            anchorY = clampY(initialY + dy, tabHeightPx)
                            params.y = anchorY
                            syncProgressBadgePlacement()
                        }
                        safeUpdateLayout()
                        updateDismissHover(event.rawX, event.rawY)
                    }
                    rawEvent.recycle()
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.let { vt ->
                        vt.addMovement(rawEvent)
                        vt.computeCurrentVelocity(1000, 4600f)
                        smoothVx = smoothVx * 0.5f + vt.xVelocity * 0.5f
                        smoothVy = smoothVy * 0.5f + vt.yVelocity * 0.5f
                        vt.recycle()
                    }
                    velocityTracker = null
                    rawEvent.recycle()

                    animateViewScale(edgeTab, 1f, 220L)
                    animateViewScale(bubbleScaleGroup, 1f, 240L)
                    showDismissZone(false)
                    if (!moved) {
                        val screenW = currentScreenSize().first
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
                        animateBubbleInertia(smoothVx, smoothVy)
                    } else {
                        animateEdgeTabInertia(smoothVy)
                    }
                    true
                }
                else -> {
                    rawEvent.recycle()
                    false
                }
            }
        }
    }

    private fun applyMode(newMode: Mode, persist: Boolean) {
        mode = newMode
        val screenW = currentScreenSize().first

        when (newMode) {
            Mode.COLLAPSED -> {
                expandedPanel.visibility = View.GONE
                bubbleContainer.visibility = View.GONE
                edgeTabContainer.visibility = View.VISIBLE
                val tabLp = edgeTab.layoutParams as FrameLayout.LayoutParams
                if (dockedRight) {
                    edgeTab.setBackgroundResource(R.drawable.bg_edge_tab_right)
                    edgeTab.setImageResource(R.drawable.ic_chevron_left)
                    tabLp.marginStart = dp(4)
                    tabLp.marginEnd = 0
                    edgeTab.pivotX = tabWidthPx.toFloat()
                    params.gravity = Gravity.TOP or Gravity.END
                } else {
                    edgeTab.setBackgroundResource(R.drawable.bg_edge_tab_left)
                    edgeTab.setImageResource(R.drawable.ic_chevron_right)
                    tabLp.marginStart = 0
                    tabLp.marginEnd = dp(4)
                    edgeTab.pivotX = 0f
                    params.gravity = Gravity.TOP or Gravity.START
                }
                edgeTab.pivotY = dp(26).toFloat()
                edgeTab.layoutParams = tabLp
                params.x = 0
                anchorY = clampY(anchorY, tabHeightPx)
                params.y = anchorY
            }
            Mode.BUBBLE -> {
                expandedPanel.visibility = View.GONE
                edgeTabContainer.visibility = View.GONE
                bubbleContainer.visibility = View.VISIBLE
                params.gravity = Gravity.TOP or Gravity.START
                anchorX = clampBubbleX(anchorX)
                anchorY = clampY(anchorY, bubbleSizePx)
                params.x = anchorX
                params.y = anchorY
            }
            Mode.PANEL -> {
                edgeTabContainer.visibility = View.GONE
                bubbleContainer.visibility = View.VISIBLE
                expandedPanel.visibility = View.VISIBLE
                params.gravity = Gravity.TOP or Gravity.START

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

        syncProgressBadgePlacement()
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
            if (topRow.getChildAt(0) !== expandedPanel) {
                topRow.removeView(expandedPanel)
                topRow.addView(expandedPanel, 0)
            }
        } else {
            lp.marginStart = panelGapPx
            lp.marginEnd = 0
            expandedPanel.layoutParams = lp
            val targetIndex = topRow.indexOfChild(bubbleContainer) + 1
            if (topRow.getChildAt(targetIndex) !== expandedPanel) {
                topRow.removeView(expandedPanel)
                topRow.addView(expandedPanel, (topRow.indexOfChild(bubbleContainer) + 1))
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

    private fun currentScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val bounds = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
            val w = (bounds.width() - insets.left - insets.right).coerceAtLeast(100)
            val h = (bounds.height() - insets.top - insets.bottom).coerceAtLeast(100)
            Pair(w, h)
        } else {
            val dm = resources.displayMetrics
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        cancelInertia()
        repositionForCurrentScreen()
        // Some OEMs (OnePlus/ColorOS/MIUI) finalize WindowMetrics one frame after onConfigurationChanged
        mainHandler.postDelayed({ repositionForCurrentScreen() }, 90L)
    }

    private fun repositionForCurrentScreen() {
        if (!isRunning || overlayView == null) return
        val (newW, newH) = currentScreenSize()
        if (newW <= 0 || newH <= 0) return

        val oldW = lastScreenW
        val oldH = lastScreenH
        if (oldH > 0 && newH != oldH) {
            anchorY = ((anchorY.toLong() * newH) / oldH).toInt()
        }
        if (oldW > 0 && newW != oldW) {
            anchorX = ((anchorX.toLong() * newW) / oldW).toInt()
        }
        lastScreenW = newW
        lastScreenH = newH
        applyMode(mode, persist = false)
    }

    private fun clampBubbleX(x: Int): Int {
        val maxX = (currentScreenSize().first - bubbleSizePx).coerceAtLeast(0)
        return x.coerceIn(0, maxX)
    }

    private fun clampY(y: Int, viewHeight: Int): Int {
        val maxY = (currentScreenSize().second - viewHeight).coerceAtLeast(minY)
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
                    NotificationManager.IMPORTANCE_LOW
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

    private fun notifyDone(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        val n = NotificationCompat.Builder(this, CHANNEL_DOWNLOAD)
            .setSmallIcon(R.drawable.ic_bubble_main)
            .setContentTitle("QuickDrop")
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_DONE_ID, n)
    }

    private fun startPeriodicUpdateChecker() {
        scope.launch {
            delay(5000L)
            while (isRunning) {
                val now = System.currentTimeMillis()
                val lastCheck = Prefs.getLastUpdateCheckMs(this@OverlayService)
                if (now - lastCheck >= UPDATE_MIN_GAP_MS) {
                    Prefs.setLastUpdateCheckMs(this@OverlayService, now)
                    val res = try {
                        AppUpdater.checkLatest()
                    } catch (_: Exception) {
                        null
                    }
                    if (res is UpdateCheckResult.UpdateAvailable) {
                        val ver = res.release.versionName
                        if (Prefs.getLastNotifiedVersion(this@OverlayService) != ver) {
                            Prefs.setLastNotifiedVersion(this@OverlayService, ver)
                            AppLogger.log("UPD", "new_version_found v$ver", this@OverlayService)
                            notifyUpdateAvailable(res.release.tagName)
                        }
                    }
                }
                delay(UPDATE_CHECK_INTERVAL_MS)
            }
        }
    }

    private fun notifyUpdateAvailable(tagName: String) {
        val openIntent = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val nm = getSystemService(NotificationManager::class.java)
        val n = NotificationCompat.Builder(this, CHANNEL_DOWNLOAD)
            .setSmallIcon(R.drawable.ic_bubble_main)
            .setContentTitle("Доступно обновление QuickDrop $tagName")
            .setContentText("Нажмите, чтобы скачать и установить поверх")
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        nm.notify(NOTIF_UPDATE_ID, n)
    }

    private fun tryReadClipboardFromOverlay() {
        if (isReadingClipboard) {
            AppLogger.log("CLIP", "ignored_already_reading", this)
            return
        }
        val view = overlayView ?: return
        val tapStartMs = System.currentTimeMillis()

        // Fast path: clipboard might already be readable (e.g. Android < 10 or app focused)
        val immediateText = readClipboardText()
        if (!immediateText.isNullOrBlank()) {
            AppLogger.log("CLIP", "overlay_immediate len=${immediateText.length}", this)
            handlePastedText(immediateText)
            return
        }

        // Briefly allow the overlay window to receive focus so Android lets us read
        // ClipboardManager without launching an Activity (which triggers YouTube PiP).
        isReadingClipboard = true
        params.flags = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        safeUpdateLayout()

        fun attemptRead(attempt: Int) {
            if (!isRunning || overlayView == null) {
                isReadingClipboard = false
                return
            }

            val hasFocus = view.hasWindowFocus()
            val hasClip = try {
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).hasPrimaryClip()
            } catch (_: Exception) {
                false
            }
            val text = readClipboardText()
            val elapsed = System.currentTimeMillis() - tapStartMs

            AppLogger.log(
                "CLIP",
                "try=$attempt focus=$hasFocus hasClip=$hasClip len=${text?.length ?: -1} ${elapsed}ms",
                this
            )

            if (text.isNullOrBlank() && attempt < 3) {
                val nextDelay = 70L + (attempt + 1) * 30L
                mainHandler.postDelayed({ attemptRead(attempt + 1) }, nextDelay)
                return
            }

            try {
                when {
                    !text.isNullOrBlank() -> handlePastedText(text)
                    hasFocus -> {
                        AppLogger.log("CLIP", "empty_with_focus ${elapsed}ms", this)
                        Toast.makeText(this, "В буфере обмена нет ссылки", Toast.LENGTH_SHORT).show()
                    }
                    else -> {
                        AppLogger.log("CLIP", "fallback_activity ${elapsed}ms", this)
                        launchPasteFallback()
                    }
                }
            } finally {
                params.flags = (params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) and
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL.inv()
                safeUpdateLayout()
                isReadingClipboard = false
            }
        }

        mainHandler.postDelayed({ attemptRead(0) }, 70L)
    }

    private fun readClipboardText(): String? {
        return try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = clipboard.primaryClip ?: return null
            if (clip.itemCount <= 0) return null
            clip.getItemAt(0).coerceToText(this)?.toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun handlePastedText(rawText: String) {
        val url = PasteActionActivity.extractFirstUrl(rawText)
        if (url.isNullOrBlank()) {
            AppLogger.log("CLIP", "no_url_in_text len=${rawText.length}", this)
            Toast.makeText(this, "В буфере обмена нет ссылки", Toast.LENGTH_SHORT).show()
        } else {
            AppLogger.log("CLIP", "url_ok ${AppLogger.sanitizeUrl(url)}", this)
            enqueueDownload(url)
        }
    }

    private fun launchPasteFallback() {
        startActivity(Intent(this, PasteActionActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_USER_ACTION or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            )
        })
    }

    override fun onDestroy() {
        isRunning = false
        isReadingClipboard = false
        cancelInertia()
        mainHandler.removeCallbacksAndMessages(null)
        hideBadgeJob?.cancel()
        downloadQueue.close()
        scope.cancel()
        val nm = getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIF_PROGRESS_ID)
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
