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
    private lateinit var btnToggleOverlay: Button
    private lateinit var tvUpdateStatus: TextView
    private lateinit var progressUpdate: ProgressBar
    private lateinit var btnCheckUpdate: Button

    private var availableRelease: ReleaseInfo? = null
    private var downloadedApk: DownloadedApk? = null
    private var isUpdating = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        findViewById<TextView>(R.id.tvAppTitle).text = "QuickDrop v${BuildConfig.VERSION_NAME}"

        tvFolderStatus = findViewById(R.id.tvFolderStatus)
        val btnPickFolder = findViewById<Button>(R.id.btnPickFolder)
        val btnOverlayPerm = findViewById<Button>(R.id.btnOverlayPerm)
        btnToggleOverlay = findViewById(R.id.btnToggleOverlay)

        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        progressUpdate = findViewById(R.id.progressUpdate)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)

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
                btnToggleOverlay.text = "Запустить иконку поверх экрана"
            } else {
                startForegroundService(Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_START
                })
                btnToggleOverlay.text = "Остановить иконку поверх экрана"
                moveTaskToBack(true)
            }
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

    private fun refreshDownloadedApkUi() {
        if (isUpdating) return
        val cached = AppUpdater.findDownloadedApk(this)
        downloadedApk = cached
        val release = availableRelease
        if (cached != null && (release == null || AppUpdater.compareVersions(cached.versionName, release.versionName) >= 0)) {
            tvUpdateStatus.text = "Обновление v${cached.versionName} уже скачано"
            btnCheckUpdate.text = "Установить v${cached.versionName}"
        }
    }

    private fun checkForUpdates(silent: Boolean) {
        if (isUpdating) return
        val hasCached = AppUpdater.findDownloadedApk(this) != null
        if (!silent && !hasCached) {
            tvUpdateStatus.text = "Проверяю обновления…"
        }
        btnCheckUpdate.isEnabled = false
        uiScope.launch {
            val res = withContext(Dispatchers.IO) {
                AppUpdater.checkLatest()
            }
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
                        tvUpdateStatus.text = "Доступна новая версия: ${res.release.tagName}"
                        btnCheckUpdate.text = "Скачать и установить ${res.release.tagName}"
                    }
                }
                is UpdateCheckResult.UpToDate -> {
                    availableRelease = null
                    downloadedApk = null
                    AppUpdater.clearDownloadedApks(this@MainActivity)
                    tvUpdateStatus.text = "Установлена последняя версия (v${res.currentVersion})"
                    btnCheckUpdate.text = "Проверить обновления"
                }
                is UpdateCheckResult.Error -> {
                    val cached = AppUpdater.findDownloadedApk(this@MainActivity)
                    downloadedApk = cached
                    if (cached != null) {
                        tvUpdateStatus.text = "Обновление v${cached.versionName} уже скачано"
                        btnCheckUpdate.text = "Установить v${cached.versionName}"
                    } else {
                        availableRelease = null
                        if (!silent) {
                            tvUpdateStatus.text = res.message
                        }
                        btnCheckUpdate.text = "Проверить обновления"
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

    override fun onResume() {
        super.onResume()
        val uri = Prefs.getSaveUri(this)
        tvFolderStatus.text = when {
            uri == null -> "Папка сохранения: не выбрана (спросим при первой вставке)"
            Prefs.hasUsableSaveAccess(this, uri) -> "Папка: ${Prefs.formatFolderLabel(uri)} ✓"
            else -> "Доступ к папке «${Prefs.formatFolderLabel(uri)}» сброшен — нажмите «Выбрать папку сохранения»"
        }
        btnToggleOverlay.text = if (OverlayService.isRunning) {
            "Остановить иконку поверх экрана"
        } else {
            "Запустить иконку поверх экрана"
        }
        refreshDownloadedApkUi()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }
}
