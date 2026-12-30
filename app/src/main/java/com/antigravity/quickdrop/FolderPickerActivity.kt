package com.antigravity.quickdrop

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class FolderPickerActivity : AppCompatActivity() {

    private val persistableTreeContract = object : ActivityResultContracts.OpenDocumentTree() {
        override fun createIntent(context: Context, input: Uri?): Intent {
            return super.createIntent(context, input).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                )
            }
        }
    }

    private val openTreeLauncher = registerForActivityResult(persistableTreeContract) { uri: Uri? ->
        if (uri != null) {
            val previousUri = Prefs.getSaveUri(this)
            val rwFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION

            var persisted = false
            try {
                contentResolver.takePersistableUriPermission(uri, rwFlags)
                persisted = Prefs.hasPersistedWritePermission(this, uri)
            } catch (_: SecurityException) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    persisted = Prefs.hasPersistedWritePermission(this, uri)
                } catch (_: SecurityException) {
                    persisted = false
                }
            }

            // Release old grant only when switching to a different folder
            if (previousUri != null && previousUri != uri) {
                try {
                    contentResolver.releasePersistableUriPermission(previousUri, rwFlags)
                } catch (_: Exception) {
                }
            }

            Prefs.setSaveUri(this, uri)

            val label = Prefs.formatFolderLabel(uri)
            AppLogger.log("SAF", "picked persisted=$persisted label=${label.take(36)}", this)
            val msg = if (persisted) {
                "Папка сохранения: $label"
            } else {
                "Папка выбрана ($label), но система может сбросить доступ — выберите через системный проводник"
            }
            Toast.makeText(
                this,
                msg,
                if (persisted) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
            ).show()

            val pending = Prefs.consumePendingUrl(this)
            if (!pending.isNullOrBlank()) {
                val serviceIntent = Intent(this, OverlayService::class.java).apply {
                    action = OverlayService.ACTION_DOWNLOAD_URL
                    putExtra(OverlayService.EXTRA_URL, pending)
                }
                startForegroundService(serviceIntent)
            }
            setResult(Activity.RESULT_OK)
        } else {
            AppLogger.log("SAF", "picker cancelled", this)
            Prefs.consumePendingUrl(this)
            Toast.makeText(this, "Выбор папки отменён", Toast.LENGTH_SHORT).show()
            setResult(Activity.RESULT_CANCELED)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLogger.init(this)
        if (savedInstanceState == null) {
            openTreeLauncher.launch(Prefs.getSaveUri(this))
        }
    }
}
