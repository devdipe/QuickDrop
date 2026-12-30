package com.antigravity.quickdrop

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var tvFolderStatus: TextView
    private lateinit var tvOverlayStateChip: TextView
    private lateinit var tvOverlayPermChip: TextView
    private lateinit var tvLogsCountChip: TextView
    private lateinit var tvLogsPreview: TextView
    private lateinit var btnToggleOverlay: com.google.android.material.button.MaterialButton
    private lateinit var tvUpdateStatus: TextView
    private lateinit var progressUpdate: ProgressBar
    private lateinit var btnCheckUpdate: com.google.android.material.button.MaterialButton

    private var availableRelease: ReleaseInfo? = null
    private var downloadedApk: DownloadedApk? = null
    private var isUpdating = false
    private var isCheckingUpdate = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(this)
        setContentView(R.layout.activity_main)

        findViewById<TextView>(R.id.tvAppTitle).text = "QuickDrop"
        findViewById<TextView>(R.id.tvVersionBadge).text = "v${BuildConfig.VERSION_NAME}"

        tvFolderStatus = findViewById(R.id.tvFolderStatus)
        tvOverlayStateChip = findViewById(R.id.tvOverlayStateChip)
        tvOverlayPermChip = findViewById(R.id.tvOverlayPermChip)
        tvLogsCountChip = findViewById(R.id.tvLogsCountChip)
        tvLogsPreview = findViewById(R.id.tvLogsPreview)
        tvLogsPreview.movementMethod = android.text.method.ScrollingMovementMethod()

        val btnPickFolder = findViewById<Button>(R.id.btnPickFolder)
        val btnOverlayPerm = findViewById<Button>(R.id.btnOverlayPerm)
        btnToggleOverlay = findViewById(R.id.btnToggleOverlay)

        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        progressUpdate = findViewById(R.id.progressUpdate)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)

        val btnCopyLogs = findViewById<Button>(R.id.btnCopyLogs)
        val btnClearLogs = findViewById<Button>(R.id.btnClearLogs)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        btnPickFolder.setOnClickListener {
            startActivity(Intent(this, FolderPickerActivity::class.java))
        }

        btnOverlayPerm.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        btnToggleOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Сначала разрешите показ поверх других окон",
                    Toast.LENGTH_SHORT
                ).show()
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
                return@setOnClickListener
            }

            if (OverlayService.isRunning) {
                startService(Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_STOP
                })
                AppLogger.log("SVC", "overlay stop requested", this)
                updateOverlayToggleUi(running = false)
                refreshLogsUi()
            } else {
                startForegroundService(Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_START
                })
                AppLogger.log("SVC", "overlay start requested", this)
                updateOverlayToggleUi(running = true)
                moveTaskToBack(true)
            }
        }

        btnCopyLogs.setOnClickListener {
            val ok = AppLogger.copyReportToClipboard(this)
            Toast.makeText(
                this,
                if (ok) "Безопасные логи скопированы" else "Не удалось скопировать логи",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnClearLogs.setOnClickListener {
            AppLogger.clear(this)
            refreshLogsUi()
            Toast.makeText(this, "Логи очищены", Toast.LENGTH_SHORT).show()
        }

        btnCheckUpdate.setOnClickListener {
            if (isUpdating) return@setOnClickListener
            val cached = AppUpdater.findDownloadedApk(this)
            val release = availableRelease

            // If we have a downloaded APK matching (or newer than) the latest known release,
            // open the installer immediately without re-downloading.
            if (cached != null && (release == null || AppUpdater.compareVersions(cached.versionName, release.versionName) >= 0)) {
                downloadedApk = cached
                openInstaller(cached)
            } else if (release != null) {
                downloadAndInstall(release)
            } else {
                checkForUpdates(silent = false)
            }
        }

        refreshDownloadedApkUi()
        // Automatically check public GitHub releases on launch (no token required)
        checkForUpdates(silent = true)
    }

    private fun setUpdateHighlight(highlighted: Boolean) {
        if (highlighted) {
            tvUpdateStatus.setTextColor(android.graphics.Color.parseColor("#A7F3D0"))
            btnCheckUpdate.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#F4F4F5"))
            btnCheckUpdate.setTextColor(android.graphics.Color.parseColor("#0B0B0F"))
            btnCheckUpdate.strokeWidth = 0
        } else {
            tvUpdateStatus.setTextColor(android.graphics.Color.parseColor("#A1A1AA"))
            btnCheckUpdate.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#23232D"))
            btnCheckUpdate.setTextColor(android.graphics.Color.parseColor("#FAFAFA"))
            btnCheckUpdate.strokeColor = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#343442"))
            btnCheckUpdate.strokeWidth = (resources.displayMetrics.density * 1f).toInt()
        }
    }

    private fun refreshDownloadedApkUi() {
        if (isUpdating) return
        val cached = AppUpdater.findDownloadedApk(this)
        downloadedApk = cached
        val release = availableRelease
        if (cached != null && (release == null || AppUpdater.compareVersions(cached.versionName, release.versionName) >= 0)) {
            tvUpdateStatus.text = "Обновление v${cached.versionName} уже скачано"
            btnCheckUpdate.text = "Установить v${cached.versionName}"
            setUpdateHighlight(true)
        }
    }

    private fun checkForUpdates(silent: Boolean) {
        if (isUpdating || isCheckingUpdate) return
        isCheckingUpdate = true
        val hasCached = AppUpdater.findDownloadedApk(this) != null
        if (!silent && !hasCached) {
            tvUpdateStatus.text = "Проверяю обновления…"
        }
        btnCheckUpdate.isEnabled = false
        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                AppUpdater.checkLatest()
            }
            Prefs.setLastUpdateCheckMs(this@MainActivity, System.currentTimeMillis())
            isCheckingUpdate = false
            btnCheckUpdate.isEnabled = true
            when (res) {
                is UpdateCheckResult.UpdateAvailable -> {
                    availableRelease = res.release
                    val cached = AppUpdater.findDownloadedApk(this@MainActivity)
                    downloadedApk = cached
                    if (cached != null && AppUpdater.compareVersions(cached.versionName, res.release.versionName) >= 0) {
                        tvUpdateStatus.text = "Обновление v${cached.versionName} уже скачано"
                        btnCheckUpdate.text = "Установить v${cached.versionName}"
                    } else {
                        tvUpdateStatus.text = "● Доступна новая версия: ${res.release.tagName}"
                        btnCheckUpdate.text = "Скачать и установить ${res.release.tagName}"
                    }
                    setUpdateHighlight(true)
                }
                is UpdateCheckResult.UpToDate -> {
                    availableRelease = null
                    downloadedApk = null
                    AppUpdater.clearDownloadedApks(this@MainActivity)
                    tvUpdateStatus.text = "Установлена последняя версия (v${res.currentVersion})"
                    btnCheckUpdate.text = "Проверить обновления"
                    setUpdateHighlight(false)
                }
                is UpdateCheckResult.Error -> {
                    val cached = AppUpdater.findDownloadedApk(this@MainActivity)
                    downloadedApk = cached
                    if (cached != null) {
                        tvUpdateStatus.text = "Обновление v${cached.versionName} уже скачано"
                        btnCheckUpdate.text = "Установить v${cached.versionName}"
                        setUpdateHighlight(true)
                    } else {
                        availableRelease = null
                        if (!silent) {
                            tvUpdateStatus.text = res.message
                        }
                        btnCheckUpdate.text = "Проверить обновления"
                        setUpdateHighlight(false)
                    }
                }
            }
        }
    }

    private fun openInstaller(apk: DownloadedApk) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                this,
                "Разрешите установку из неизвестных источников для QuickDrop",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        try {
            tvUpdateStatus.text = "Открываю установщик v${apk.versionName}…"
            btnCheckUpdate.text = "Установить v${apk.versionName}"
            AppUpdater.installApk(this, apk.file)
        } catch (e: Exception) {
            tvUpdateStatus.text = "Не удалось открыть установщик: ${e.message ?: "ошибка"}"
            btnCheckUpdate.text = "Установить v${apk.versionName}"
        }
    }

    private fun downloadAndInstall(release: ReleaseInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !packageManager.canRequestPackageInstalls()
        ) {
            Toast.makeText(
                this,
                "Разрешите установку из неизвестных источников для QuickDrop",
                Toast.LENGTH_LONG
            ).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }

        isUpdating = true
        btnCheckUpdate.isEnabled = false
        progressUpdate.visibility = View.VISIBLE
        progressUpdate.progress = 0
        tvUpdateStatus.text = "Загрузка ${release.tagName}… 0%"

        uiScope.launch {
            try {
                val apkFile = withContext(Dispatchers.IO) {
                    AppUpdater.downloadApk(this@MainActivity, release) { pct ->
                        uiScope.launch {
                            progressUpdate.progress = pct
                            tvUpdateStatus.text = "Загрузка ${release.tagName}… $pct%"
                        }
                    }
                }
                val savedApk = DownloadedApk(apkFile, release.versionName)
                downloadedApk = savedApk
                isUpdating = false
                btnCheckUpdate.isEnabled = true
                progressUpdate.visibility = View.GONE
                openInstaller(savedApk)
            } catch (e: Exception) {
                isUpdating = false
                btnCheckUpdate.isEnabled = true
                progressUpdate.visibility = View.GONE
                tvUpdateStatus.text = "Ошибка загрузки: ${e.message ?: "неизвестно"}"
                Toast.makeText(
                    this@MainActivity,
                    "Не удалось скачать обновление",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun updateOverlayToggleUi(running: Boolean) {
        if (running) {
            btnToggleOverlay.text = "Остановить иконку поверх экрана"
            btnToggleOverlay.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#272732"))
            btnToggleOverlay.setTextColor(android.graphics.Color.parseColor("#FAFAFA"))
            btnToggleOverlay.strokeColor = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#444456"))
            btnToggleOverlay.strokeWidth = (resources.displayMetrics.density * 1f).toInt()
            tvOverlayStateChip.text = "● Оверлей: вкл"
            tvOverlayStateChip.setTextColor(android.graphics.Color.parseColor("#A7F3D0"))
        } else {
            btnToggleOverlay.text = "Запустить иконку поверх экрана"
            btnToggleOverlay.backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#F4F4F5"))
            btnToggleOverlay.setTextColor(android.graphics.Color.parseColor("#0B0B0F"))
            btnToggleOverlay.strokeWidth = 0
            tvOverlayStateChip.text = "● Оверлей: выкл"
            tvOverlayStateChip.setTextColor(android.graphics.Color.parseColor("#8A8A98"))
        }
    }

    private fun refreshLogsUi() {
        val count = AppLogger.lineCount(this)
        tvLogsCountChip.text = "Логи: $count"
        tvLogsPreview.text = AppLogger.preview(this, maxLines = 18)
    }

    override fun onResume() {
        super.onResume()
        val uri = Prefs.getSaveUri(this)
        tvFolderStatus.text = when {
            uri == null -> "Папка сохранения: не выбрана (спросим при первой вставке)"
            Prefs.hasUsableSaveAccess(this, uri) -> "Папка: ${Prefs.formatFolderLabel(uri)} ✓"
            else -> "Доступ к папке «${Prefs.formatFolderLabel(uri)}» сброшен — нажмите «Папка»"
        }

        val canOverlay = Settings.canDrawOverlays(this)
        tvOverlayPermChip.text = if (canOverlay) "● Поверх окон: да" else "● Поверх окон: нет"
        tvOverlayPermChip.setTextColor(
            android.graphics.Color.parseColor(if (canOverlay) "#A7F3D0" else "#FCA5A5")
        )

        updateOverlayToggleUi(OverlayService.isRunning)
        refreshLogsUi()
        refreshDownloadedApkUi()

        val lastCheck = Prefs.getLastUpdateCheckMs(this)
        if (!isUpdating && !isCheckingUpdate && (System.currentTimeMillis() - lastCheck) >= 5L * 60L * 1000L) {
            checkForUpdates(silent = true)
        }
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}
