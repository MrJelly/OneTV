package com.tvbridge.app

import android.content.Context

internal object InstallHandoff {
    private const val KEY="installer_started"
    private const val LEFT="installer_left_home"
    private const val RETURN="self_update_return_pending"
    private fun prefs(context:Context)=context.getSharedPreferences("startup",0)
    fun begin(context:Context){DesktopTakeover.cancel(context);prefs(context).edit().putLong(KEY,System.currentTimeMillis()).remove(LEFT).remove(RETURN).commit()}
    fun opened(context:Context){if(active(context))prefs(context).edit().putLong(KEY,System.currentTimeMillis()).putBoolean(LEFT,true).commit()}
    fun returnedToStock(context:Context,stockInFront:Boolean):Boolean {
        if(!stockInFront||!active(context)||!prefs(context).getBoolean(LEFT,false))return false
        val updated=try{context.packageManager.getPackageInfo(context.packageName,0).lastUpdateTime}catch(_:Exception){return false}
        if(updated<prefs(context).getLong(KEY,Long.MAX_VALUE))return false
        finish(context);return true
    }
    fun pendingAfterSelfUpdate(context:Context):Boolean {
        if(!active(context))return false
        val started=prefs(context).getLong(KEY,Long.MAX_VALUE)
        if(prefs(context).getBoolean(RETURN,false))return true
        val updated=try{context.packageManager.getPackageInfo(context.packageName,0).lastUpdateTime}catch(_:Exception){return false}
        if(updated<started||System.currentTimeMillis()-updated !in 0..2*60_000L)return false
        prefs(context).edit().putBoolean(RETURN,true).apply();return true
    }
    fun acknowledgeSelfUpdate(context:Context){if(pendingAfterSelfUpdate(context))finish(context)}
    fun active(context:Context):Boolean {
        if(!DesktopTakeover.unlocked(context))return false
        val at=prefs(context).getLong(KEY,0)
        return at>0&&System.currentTimeMillis()-at in 0..15*60_000L
    }
    fun finish(context:Context){prefs(context).edit().remove(KEY).remove(LEFT).remove(RETURN).apply()}
}
