package com.antigravity.quickdrop

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

data class BubbleState(
    val x: Int,
    val y: Int,
    val collapsed: Boolean,
    val dockedRight: Boolean
)

object Prefs {
    private const val PREF_NAME = "quickdrop_prefs"
    private const val KEY_SAVE_URI = "save_tree_uri"
    private const val KEY_PENDING_URL = "pending_download_url"

    private const val KEY_BUBBLE_X = "bubble_x"
    private const val KEY_BUBBLE_Y = "bubble_y"
    private const val KEY_BUBBLE_COLLAPSED = "bubble_collapsed"
    private const val KEY_BUBBLE_DOCKED_RIGHT = "bubble_docked_right"

    private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
    private const val KEY_LAST_NOTIFIED_VERSION = "last_notified_version"

    fun getSaveUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SAVE_URI, null) ?: return null
        return Uri.parse(raw)
    }

    fun setSaveUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVE_URI, uri.toString())
            .commit()
    }

    fun hasPersistedWritePermission(context: Context, uri: Uri): Boolean {
        return try {
            context.contentResolver.persistedUriPermissions.any { perm ->
                perm.uri == uri && perm.isWritePermission
            }
        } catch (_: Exception) {
            false
        }
    }

    fun hasUsableSaveAccess(context: Context, uri: Uri): Boolean {
        if (hasPersistedWritePermission(context, uri)) {
            return true
        }
        return try {
            DocumentFile.fromTreeUri(context, uri)?.canWrite() == true
        } catch (_: Exception) {
            false
        }
    }

    fun getUsableSaveUri(context: Context): Uri? {
        val uri = getSaveUri(context) ?: return null
        return if (hasUsableSaveAccess(context, uri)) uri else null
    }

    fun formatFolderLabel(uri: Uri): String {
        val raw = uri.lastPathSegment.orEmpty()
        return Uri.decode(raw)
            .removePrefix("primary:")
            .replace(':', '/')
            .ifBlank { uri.toString() }
    }

    fun setPendingUrl(context: Context, url: String?) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_URL, url)
            .apply()
    }

    fun consumePendingUrl(context: Context): String? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_PENDING_URL, null)
        if (url != null) {
            prefs.edit().remove(KEY_PENDING_URL).apply()
        }
        return url
    }

    fun getBubbleState(context: Context, defaultX: Int, defaultY: Int): BubbleState {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return BubbleState(
            x = prefs.getInt(KEY_BUBBLE_X, defaultX),
            y = prefs.getInt(KEY_BUBBLE_Y, defaultY),
            collapsed = prefs.getBoolean(KEY_BUBBLE_COLLAPSED, true),
            dockedRight = prefs.getBoolean(KEY_BUBBLE_DOCKED_RIGHT, true)
        )
    }

    fun setBubbleState(context: Context, state: BubbleState) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_BUBBLE_X, state.x)
            .putInt(KEY_BUBBLE_Y, state.y)
            .putBoolean(KEY_BUBBLE_COLLAPSED, state.collapsed)
            .putBoolean(KEY_BUBBLE_DOCKED_RIGHT, state.dockedRight)
            .apply()
    }

    fun getLastUpdateCheckMs(context: Context): Long {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
    }

    fun setLastUpdateCheckMs(context: Context, value: Long) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_LAST_UPDATE_CHECK_MS, value)
            .apply()
    }

    fun getLastNotifiedVersion(context: Context): String? {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_NOTIFIED_VERSION, null)
    }

    fun setLastNotifiedVersion(context: Context, version: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_NOTIFIED_VERSION, version)
            .apply()
    }
}
