package com.tvbridge.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import androidx.core.content.ContextCompat

object Receivers {
    fun register(context: Context, receiver: BroadcastReceiver, filter: IntentFilter, flags: Int): Intent? = try {
        ContextCompat.registerReceiver(context, receiver, filter, flags)
    } catch (e: SecurityException) {
        if (Build.VERSION.SDK_INT >= 33) throw e
        @Suppress("UnspecifiedRegisterReceiverFlag")
        context.registerReceiver(receiver, filter)
    }

    fun register(context: Context, receiver: BroadcastReceiver, filter: IntentFilter, permission: String?, handler: Handler?, flags: Int): Intent? = try {
        ContextCompat.registerReceiver(context, receiver, filter, permission, handler, flags)
    } catch (e: SecurityException) {
        if (Build.VERSION.SDK_INT >= 33) throw e
        @Suppress("UnspecifiedRegisterReceiverFlag")
        context.registerReceiver(receiver, filter, permission, handler)
    }
}
