package com.tvbridge.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Build
import java.io.File
import java.io.InputStream

internal class WallpaperDraft private constructor(private val owner: Context,private val directory:File) {
    companion object {
        fun create(owner:Context):WallpaperDraft? {
            var dir:File?=null
            return try{
                // System cache trimming must not remove a draft being edited.
                val cache=CacheFiles.workRoot(owner.filesDir)
                val candidate=CacheFiles.wallpaper(cache)
                dir=candidate
                if(!candidate.isDirectory||!candidate.canWrite())throw java.io.IOException()
                WallpaperDraft(owner,candidate)
            }catch(_:Exception){
                dir?.let{runCatching{it.deleteRecursively()};CacheFiles.release(it)}
                null
            }
        }
    }
    private val preferencesName = directory.name
    private val context = object : ContextWrapper(owner) {
        override fun getFilesDir(): File = directory
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            owner.getSharedPreferences(preferencesName, mode)
    }
    var selection = HomeAppearance.mode(owner)
    var busy = false
    var dismissed = false
    init {
        OnlineWallpapers.copyMetadata(context,owner)
        context.getSharedPreferences("appearance", 0).edit()
            .putInt("bing_idx", HomeAppearance.bingIdx(owner)).apply()
    }
    private fun source(mode: String): Context = when (mode) {
        "custom" -> if (HomeAppearance.hasCustom(context)) context else owner
        "bing" -> if (HomeAppearance.hasBing(context)) context else owner
        else -> owner
    }
    fun available(mode: String) = when (mode) {
        "custom" -> HomeAppearance.hasCustom(source(mode))
        "bing" -> HomeAppearance.hasBing(source(mode))
        else -> true
    }
    fun thumbnail(mode: String): Bitmap? = when (mode) {
        "custom" -> HomeAppearance.customThumbnail(source(mode))
        "bing" -> HomeAppearance.bingThumbnail(source(mode))
        else -> ProceduralWallpaper.bitmap(320, 180, true)
    }
    fun importImage(input: InputStream) { HomeAppearance.importImage(context, input) }
    fun refresh(): String? = HomeAppearance.downloadBing(context, available("bing")).also{if(it==null)OnlineWallpapers.copyMetadata(owner,context)}
    fun commit() {
        check(directory.isDirectory&&directory.canWrite()){"背景缓存已失效，请重新选择"}
        when (selection) {
            "custom" -> {
                if (HomeAppearance.hasCustom(context)) HomeAppearance.customFile(context).inputStream().use { HomeAppearance.importImage(owner, it) }
                HomeAppearance.useCustom(owner)
            }
            "bing" -> {
                if (HomeAppearance.hasBing(context)) HomeAppearance.applyBingDraft(owner, context)
                HomeAppearance.setBing(owner)
            }
            else -> HomeAppearance.setGradient(owner)
        }
    }
    fun dispose() {
        val app = owner.applicationContext
        val dir = directory
        val name = preferencesName
        AppThreads.onPersist {
            try{dir.deleteRecursively()}finally{CacheFiles.release(dir)}
            if (Build.VERSION.SDK_INT >= 24) app.deleteSharedPreferences(name)
            else app.getSharedPreferences(name, 0).edit().clear().apply()
        }
    }
}
