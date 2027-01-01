package com.tvbridge.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build

internal object DesktopPolicy {
    val inputPlayers=setOf("com.tcl.tv","com.xiaomi.mitv.tvplayer","com.skyworth.tv","com.mediatek.wwtv.tvcenter","com.hisilicon.tvui")
    val notLaunchers=setOf("com.stv.appdaemon","com.letv.lekids")
    val sourceSwitchers=setOf("com.tianci.tv","com.droidlogic.tvsource","com.hisense.tv.inputs","com.mstar.tvsetting","com.changhong.SourceMenu")
    private val vidaa=setOf("com.hisense.vidaaassistant","com.jamdeo.tv.vod")
    private val unfiltered=listOf(
        "com.skyworth.panasonichome" to "com.skyworth.panasonichome.MainActivity",
        "com.coocaa.aigc.home" to "com.coocaa.aigc.home.home.rootpage.HomeActivity",
        "com.tianci.movieplatform" to "com.coocaa.homepage.vast.HomePageActivity",
        "com.tianci.movieplatform" to "com.coocaa.aigc.home.home.rootpage.HomeActivity",
        "com.ccos.cooui.movieplatform" to "com.ccos.cooui.movieplatform.ElderMainActivity",
        "com.mylejia.launcher" to "com.mylejia.launcher.activity.DesktopActivity",
        "com.tcl.cyberui" to "com.tcl.cyberui.MainActivity",
        "com.jamdeo.tv.vod" to "com.ju.main.launcher.LauncherActivity",
        "com.xiaomi.eetv.litehome" to "com.xiaomi.eetv.litehome.Launcher",
        "com.mitv.tvhome.atv" to "com.mitv.tvhome.atv.app.PatchWallActivity"
    )
    val FIRMWARE_BOOT_APPS=setOf("com.yunos.tv.bluray")
    private val trampolines=listOf(
        "com.stv.deskplatform" to "com.stv.deskplatform.ui.activity.Launcher",
        "com.ktcp.launcher" to "com.ktcp.launcher.activity.LauncherHomeSingleTaskActivity",
        "com.cos.launcher" to "com.dangbei.tvlauncher.IndexActivity",
        "com.jd.tvos.launcher" to "com.jd.tvos.launcher.MainActivity",
        "com.jd.tvos.launcher" to "com.jd.tvos.launcher.ui.activity.elder.ElderMainActivity"
    )
    fun vendorCategory(category:String)=category.startsWith("android.intent.category.HOME.")||(category.endsWith("_HOME")&&category!="android.intent.category.SECONDARY_HOME"&&!category.endsWith("_AT_HOME"))
    fun acceptsPriority(component:ComponentName,priority:Int)=priority>=0||component==ComponentName("com.keylab.speech.view.vidaa","com.ju.secondscreen.HomeActivity")
    fun installed(context:Context,pkg:String)=runCatching{context.packageManager.getApplicationInfo(pkg,0).enabled}.getOrDefault(false)
    fun isMiui(context:Context)=installed(context,"com.miui.home")
    const val MIUI_BACKGROUND_START_OP=10021
    fun backgroundModeAllowed(mode:Int?)=mode!=android.app.AppOpsManager.MODE_IGNORED&&mode!=android.app.AppOpsManager.MODE_ERRORED
    fun stockHomeBackgroundAllowed(context:Context)=backgroundModeAllowed(backgroundStartMode(context))
    fun backgroundStartMode(context:Context):Int? {
        if(!isMiui(context))return android.app.AppOpsManager.MODE_ALLOWED
        return runCatching{
            val ops=context.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
            val check=ops.javaClass.getMethod("checkOpNoThrow",Int::class.javaPrimitiveType,Int::class.javaPrimitiveType,String::class.java)
            check.invoke(ops,MIUI_BACKGROUND_START_OP,android.os.Process.myUid(),context.packageName) as? Int
        }.getOrNull()
    }
    fun passKeys(context:Context)=vidaa.any{installed(context,it)}
    fun xgimiLockedBootFallback()=Build.VERSION.SDK_INT==28&&Build.DEVICE.equals("pig_chivalrous",true)
    fun volumeFilterUnsafe(context:Context)=installed(context,"com.tianci.system")||
        Build.MANUFACTURER.lowercase(java.util.Locale.US).let{it.contains("skyworth")||it.contains("coocaa")}
    private const val PATCHWALL = "com.mitv.tvhome"
    private val miHomes = setOf(PATCHWALL, "com.xiaomi.eetv.litehome", "com.mitv.tvhome.atv")
    fun xiaomiInput(context: Context) = firmwarePackage(context, PATCHWALL) ||
        firmwarePackage(context, "com.xiaomi.mitv.settings")

    private fun firmwarePackage(context:Context,pkg:String)=runCatching {
        val info=context.packageManager.getApplicationInfo(pkg,0)
        info.enabled && info.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0
    }.getOrDefault(false)

    fun isMiTv(context:Context)=miHomes.any { firmwarePackage(context,it) } ||
        firmwarePackage(context,"com.xiaomi.mitv.settings")

    // Resolve actual launcher entries (including aliases). Other screens in the same
    // package, e.g. settings and video details, must not trigger a takeover.
    private fun miHomeEntries(context: Context, known: Set<ComponentName>): Set<ComponentName> {
        val pm = context.packageManager
        val entries = mutableSetOf<ComponentName>()
        for (pkg in miHomes) {
            if (!firmwarePackage(context, pkg)) continue
            val launch = runCatching {
                (if (Build.VERSION.SDK_INT >= 21) pm.getLeanbackLaunchIntentForPackage(pkg) else null)
                    ?: pm.getLaunchIntentForPackage(pkg)
            }.getOrNull()?.component ?: continue
            if (launch.packageName != pkg || bundledPage(launch, known)) continue
            val info = runCatching { pm.getActivityInfo(launch, 0) }.getOrNull() ?: continue
            if (!info.enabled || !info.exported) continue
            entries += launch
            info.targetActivity?.let { entries += ComponentName(pkg, it) }
        }
        return entries
    }
    // On some PatchWall versions the TV launcher is a bundled app's welcome page.
    // Only an independently declared Home in the same package is evidence of that.
    private fun bundledPage(entry: ComponentName, homes: Set<ComponentName>) =
        entry.packageName == PATCHWALL && !entry.className.startsWith("$PATCHWALL.") &&
            entry !in homes && homes.any { it.packageName == PATCHWALL }

    fun launchTarget(context: Context, entry: ComponentName, homes: Set<ComponentName>): ComponentName? {
        if (!bundledPage(entry, homes) || !firmwarePackage(context, PATCHWALL)) return entry
        val pm = context.packageManager
        val targets = homes.filter { it.packageName == PATCHWALL }
        fun allowed(info: ActivityInfo) = info.packageName == PATCHWALL &&
            info.enabled && info.applicationInfo?.enabled == true && info.exported &&
            (info.permission.isNullOrEmpty() || runCatching {
                pm.checkPermission(info.permission, context.packageName) == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false))
        targets.firstOrNull { home ->
            runCatching { allowed(pm.getActivityInfo(home, 0)) }.getOrDefault(false)
        }?.let { return it }

        // A protected Home variant (e.g. MainActivityUserMode) may also expose its base
        // activity to apps. Never guess a component or send a user to the unrelated page.
        val pages = runCatching { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).setPackage(PATCHWALL), 0) }
            .getOrNull().orEmpty()
        return pages.mapNotNull { it.activityInfo }.filter { page ->
            allowed(page) && page.name.startsWith("$PATCHWALL.") && page.name.endsWith("Activity") &&
                targets.any { it.className.startsWith(page.name) }
        }.maxByOrNull { it.name.length }?.let { ComponentName(PATCHWALL, it.name) }
    }

    fun usageAllowed(context:Context):Boolean {
        if(Build.VERSION.SDK_INT<21)return false
        return runCatching{(context.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager).checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,android.os.Process.myUid(),context.packageName)==android.app.AppOpsManager.MODE_ALLOWED}.getOrDefault(false)
    }
    fun backOnPause(context: Context) = Build.VERSION.SDK_INT >= 31 && firmwarePackage(context, PATCHWALL)
    fun watchDelay(guardNeeded:Boolean,settling:Boolean,watchForeground:Boolean,usageFallback:Boolean):Long = when{
        !guardNeeded->5000L
        settling||watchForeground->1000L
        usageFallback->2000L
        else->5000L
    }
    fun standbyNeedsUnbind(model:String=Build.MODEL,sdk:Int=Build.VERSION.SDK_INT)=sdk==30&&model.equals("tc8000_ay30a2",true)
    fun dangbeiStandbyDisable(manufacturer:String=Build.MANUFACTURER,brand:String=Build.BRAND)=manufacturer.equals("dangbei",true)||brand.equals("dangbei",true)
    fun isJmgoInput(component: ComponentName) =
        component.packageName == "com.jmgo.tv" && component.className.endsWith(".AmlogicTvActivity")

    fun isXiaomiExternalInput(component:ComponentName) =
        component.packageName=="com.xiaomi.mitv.tvplayer"&&component.className.endsWith(".ExternalSourceActivity")

    fun isHomeChooser(component: ComponentName?) =
        component != null && (((component.packageName == "com.xgimi.xgimiframeworkui" || component.packageName == "com.xgimi.framework") &&
            component.className.endsWith(".resolver.ResolverActivity")) ||
            (component.packageName == "android" && component.className == "com.android.internal.app.ResolverActivity"))

    fun startsOnSignalSource(context:Context):Boolean=runCatching{
        context.packageManager.getApplicationInfo("com.jmgo.tv",0)
        val getter=Class.forName("android.os.SystemProperties").getMethod("getInt",String::class.java,Int::class.javaPrimitiveType)
        (getter.invoke(null,"persist.sys.boot.source",0) as Int)!=0
    }.getOrDefault(false)

    fun bootPlaceholder(pkg:String,cls:String)=pkg in setOf("com.android.tv.settings","com.android.settings")&&cls.endsWith(".FallbackHome")
    fun bootCover(component:ComponentName)=android.os.SystemClock.elapsedRealtime()<180000&&
        (component==ComponentName("com.mitv.tvhome","com.mitv.tvhome.BootActivity")||bootPlaceholder(component.packageName,component.className))
    fun coocaaHome(context:Context):ComponentName? {
        if(!volumeFilterUnsafe(context))return null
        val fromProps=runCatching{
            val getter=Class.forName("android.os.SystemProperties").getMethod("get",String::class.java)
            val pkg=(getter.invoke(null,"persist.service.homepage.pkg") as? String)?.trim().orEmpty()
            val cls=(getter.invoke(null,"persist.service.homepage.cls") as? String)?.trim().orEmpty()
            if(pkg.isNotEmpty()&&cls.isNotEmpty())ComponentName(pkg,cls)else null
        }.getOrNull()
        val found=fromProps?:runCatching{
            val file=java.io.File("/system/pcfg/${Build.MODEL}/config/general_config.xml")
            if(!file.isFile)null else {
                val tag=file.readText().split('<').firstOrNull{it.contains("DEFAULT_HOMEPAGE")}
                tag?.let{Regex("[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+").find(it)?.value}?.let{ComponentName.unflattenFromString(it)}
            }
        }.getOrNull()
        return found?.takeIf{component->component.packageName!=context.packageName&&
            runCatching{context.packageManager.getActivityInfo(component,0).enabled}.getOrDefault(false)}
    }
    fun extras(context:Context,known:Set<ComponentName>):Set<ComponentName> {
        val packages=known.map{it.packageName}.toSet()
        val candidates = unfiltered + trampolines.filter { it.first in packages }
        val resolved = candidates.mapNotNull { (pkg, cls) ->
            if (pkg in miHomes && !firmwarePackage(context, pkg)) return@mapNotNull null
            val component = ComponentName(pkg, cls)
            val info = runCatching { context.packageManager.getActivityInfo(component, 0) }.getOrNull()
            component.takeIf { info != null && info.enabled && info.applicationInfo.enabled }
        }
        return miHomeEntries(context,known) + resolved
    }
}
