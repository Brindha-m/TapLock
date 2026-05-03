package com.applicationvizhi.taplock

import android.content.Context

object TapLockPreferences {
    private const val PREFS_NAME = "taplock_prefs"
    private const val KEY_WAKE = "double_tap_wake_enabled"
    private const val KEY_LOCK = "double_tap_lock_enabled"

    fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isWakeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WAKE, true)

    fun isLockEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LOCK, true)

    fun setWakeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_WAKE, enabled).apply()
    }

    fun setLockEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LOCK, enabled).apply()
    }
}
