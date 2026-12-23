package com.antigravity.quickdrop

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var tvFolderStatus: TextView
    private lateinit var btnToggleOverlay: Button

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvFolderStatus = findViewById(R.id.tvFolderStatus)
        val btnPickFolder = findViewById<Button>(R.id.btnPickFolder)
        val btnOverlayPerm = findViewById<Button>(R.id.btnOverlayPerm)
        btnToggleOverlay = findViewById(R.id.btnToggleOverlay)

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
    }

    override fun onResume() {
        super.onResume()
        val uri = Prefs.getSaveUri(this)
        tvFolderStatus.text = if (uri != null) {
            "Папка сохранения выбрана ✓"
        } else {
            "Папка сохранения: не выбрана (спросим при первой вставке)"
        }
        btnToggleOverlay.text = if (OverlayService.isRunning) {
            "Остановить иконку поверх экрана"
        } else {
            "Запустить иконку поверх экрана"
        }
    }
}
