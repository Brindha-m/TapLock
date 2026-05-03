package com.applicationvizhi.taplock

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

/**
 * Enables [android.app.admin.DevicePolicyManager.lockNow] when the user activates this app
 * as a device administrator (optional; lock also works via accessibility global action).
 */
class TapLockDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
    }
}
