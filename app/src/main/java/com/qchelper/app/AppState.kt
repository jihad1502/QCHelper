package com.qchelper.app

import android.content.Context
import java.lang.ref.WeakReference

object AppState {
    private const val PREFS_NAME = "qc_helper_prefs"
    private const val KEY_LAST_DUMP = "last_dump_text"

    var serviceRef: WeakReference<QcHelperAccessibilityService>? = null
    var onDumpUpdated: ((String) -> Unit)? = null
    var onServiceStatusChanged: ((Boolean) -> Unit)? = null

    fun saveLastDump(context: Context, text: String) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_LAST_DUMP, text).apply()
        onDumpUpdated?.invoke(text)
    }

    fun getLastDump(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_LAST_DUMP, "").orEmpty()
    }
}
