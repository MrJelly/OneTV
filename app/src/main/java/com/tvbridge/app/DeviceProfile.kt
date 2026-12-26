package com.tvbridge.app

import android.content.Context
import android.os.Build

object DeviceProfile {
    fun lowRam(context: Context) = Build.VERSION.SDK_INT <= 21 ||
        (context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager)?.isLowRamDevice == true

    private class Snapshot(
        val owner: Context,
        val passKeys: Boolean,
        val volumeFilterUnsafe: Boolean,
        val xiaomiInput: Boolean,
        val backOnPause: Boolean,
        val watchForeground: Boolean,
        val otherFilter: Boolean
    )

    @Volatile private var snapshot: Snapshot? = null
    val passKeys get() = snapshot?.passKeys == true
    val volumeFilterUnsafe get() = snapshot?.volumeFilterUnsafe == true
    val xiaomiInput get() = snapshot?.xiaomiInput == true
    val backOnPause get() = snapshot?.backOnPause == true
    val watchForeground get() = snapshot?.watchForeground == true
    val otherFilter get() = snapshot?.otherFilter == true

    fun warm(context: Context) {
        val app = context.applicationContext
        if (snapshot?.owner === app) return
        AppThreads.onState { compute(app); DesktopGuardService.policyChanged() }
    }

    fun ensure(context: Context) {
        val app = context.applicationContext
        if (snapshot?.owner === app) return
        compute(app)
    }

    fun invalidate(context: Context) {
        snapshot = null
        val app = context.applicationContext
        AppThreads.onState { compute(app); DesktopGuardService.policyChanged() }
    }

    private fun compute(context: Context) {
        val pk = DesktopPolicy.passKeys(context)
        val vfu = DesktopPolicy.volumeFilterUnsafe(context)
        val xi = DesktopPolicy.xiaomiInput(context)
        val bop = DesktopPolicy.backOnPause(context)
        val wf = Build.VERSION.SDK_INT in 21..23 || pk || vfu
        var of = false
        if (Build.VERSION.SDK_INT <= 23) {
            val flag = android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
            val others = runCatching { manager?.installedAccessibilityServiceList }.getOrNull().orEmpty()
            val enabled = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                .split(':').mapNotNull { android.content.ComponentName.unflattenFromString(it) }.toSet()
            of = others.any {
                android.content.ComponentName.unflattenFromString(it.id) in enabled &&
                    it.resolveInfo?.serviceInfo?.packageName != context.packageName &&
                    it.flags and flag != 0 &&
                    it.flags and android.accessibilityservice.AccessibilityServiceInfo.DEFAULT == 0
            }
        }
        snapshot = Snapshot(context, pk, vfu, xi, bop, wf, of)
    }
}
