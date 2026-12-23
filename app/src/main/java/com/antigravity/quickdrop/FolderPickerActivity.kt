package com.antigravity.quickdrop

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity

class FolderPickerActivity : AppCompatActivity() {

    private val openTreeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, flags)
            } catch (_: SecurityException) {
                // Some providers may not support persistable flags
            }
            Prefs.setSaveUri(this, uri)
            Toast.makeText(this, "Папка сохранения обновлена", Toast.LENGTH_SHORT).show()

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
            Prefs.consumePendingUrl(this)
            Toast.makeText(this, "Выбор папки отменён", Toast.LENGTH_SHORT).show()
            setResult(Activity.RESULT_CANCELED)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            openTreeLauncher.launch(Prefs.getSaveUri(this))
        }
    }
}
