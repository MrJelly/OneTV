package com.tvbridge.app

import android.content.Context

object VendorSources {
    private class Provider(val needsStandardEmpty: Boolean, val load: (Context) -> List<SystemControls.Input>)

    private val providers = listOf(
        Provider(false) { XgimiInputAdapter.load(it) },
        Provider(false) { KonkaInputAdapter.load(it) },
        Provider(false) { HisenseInputAdapter.load(it) },
        Provider(false) { HisenseInputAdapter.loadLegacy(it) },
        Provider(false) { philips(it) },
        Provider(true) { VendorInputFallbacks.tcl(it) },
        Provider(true) { VendorInputFallbacks.whaley(it) },
        Provider(true) { VendorInputFallbacks.dangbei(it) },
        Provider(false) { InputRoutes.skyworth(it) }
    )

    private const val PHILIPS_SWITCH = "com.tencent.changeSignal"
    private val philipsReceiver = android.content.ComponentName("com.ktcp.launcher", "com.ktcp.launcher.receiver.SignalSourceReceiver")

    private fun supportsPhilips(context: Context): Boolean = runCatching {
        if (!java.io.File("/proc/hisi/msp/hdmirx").exists()) return@runCatching false
        val receiver = context.packageManager.getReceiverInfo(philipsReceiver, 0)
        receiver.enabled && receiver.exported && receiver.applicationInfo.enabled &&
            (receiver.permission.isNullOrEmpty() || context.checkCallingOrSelfPermission(receiver.permission) == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }.getOrDefault(false)

    private fun philips(context: Context): List<SystemControls.Input> {
        if (!supportsPhilips(context)) return emptyList()
        return (1..3).map { port ->
            val intent = android.content.Intent(PHILIPS_SWITCH).setComponent(philipsReceiver).putExtra("signal", "HDMI$port")
            SystemControls.Input("philips-hdmi$port", "HDMI $port", intent, SystemControls.Kind.Hdmi)
        }
    }

    fun openBroadcast(context: Context, intent: android.content.Intent): Boolean {
        if (intent.action != PHILIPS_SWITCH || intent.component != philipsReceiver ||
            intent.getStringExtra("signal") !in setOf("HDMI1", "HDMI2", "HDMI3") || !supportsPhilips(context)) return false
        return runCatching { context.sendBroadcast(intent) }.isSuccess
    }

    fun load(context: Context, standardEmpty: Boolean): List<SystemControls.Input> {
        for (provider in providers) {
            if (provider.needsStandardEmpty && !standardEmpty) continue
            val found = provider.load(context)
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }
}
