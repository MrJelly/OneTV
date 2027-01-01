package com.tvbridge.app.cast

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat

/** Both DLNA and AirPlay present their pending request through this policy. */
internal object CastAlerts {
    const val CHANNEL = "cast"
    const val REQUEST = 2403
    enum class Delivery(val label: String) {
        DIRECT("直接打开"), NOTIFICATION("通知提醒"), FOREGROUND("仅前台可用")
    }

    fun mayStart(context: Context) = Build.VERSION.SDK_INT < 29 ||
        runCatching { Settings.canDrawOverlays(context) }.getOrDefault(false)

    private fun needsPermission(context: Context) = Build.VERSION.SDK_INT >= 33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED

    fun canNotify(context: Context): Boolean = runCatching {
        if (needsPermission(context) || !NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT < 26) return true
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)

    fun delivery(context: Context) = when {
        mayStart(context) -> Delivery.DIRECT
        canNotify(context) -> Delivery.NOTIFICATION
        else -> Delivery.FOREGROUND
    }

    fun requestPermission(activity: Activity): Boolean {
        if (delivery(activity) != Delivery.FOREGROUND) return true
        val prefs = activity.getSharedPreferences("cast", Context.MODE_PRIVATE)
        if (Build.VERSION.SDK_INT >= 33 && needsPermission(activity) &&
            (!prefs.getBoolean("asked_notifications", false) ||
                activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            val requested = runCatching {
                activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST)
            }.isSuccess
            if (requested) {
                prefs.edit().putBoolean("asked_notifications", true).apply()
                return true
            }
        }
        return false
    }
}
