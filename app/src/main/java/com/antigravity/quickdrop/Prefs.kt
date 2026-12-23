package com.antigravity.quickdrop

import android.content.Context
import android.net.Uri

object Prefs {
    private const val PREF_NAME = "quickdrop_prefs"
    private const val KEY_SAVE_URI = "save_tree_uri"
    private const val KEY_PENDING_URL = "pending_download_url"

    fun getSaveUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SAVE_URI, null) ?: return null
        return Uri.parse(raw)
    }

    fun setSaveUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SAVE_URI, uri.toString())
            .apply()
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
}
