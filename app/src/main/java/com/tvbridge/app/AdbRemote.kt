package com.tvbridge.app

import android.content.Context
import android.content.ComponentName
import android.os.SystemClock
import java.io.*
import java.net.*
import java.nio.*
import java.security.*
import java.security.interfaces.*
import java.security.spec.*
import java.math.BigInteger
import android.util.Base64
import javax.crypto.Cipher

class AdbRemote(context:Context){
    private val appContext=context.applicationContext
    private val prefs=context.getSharedPreferences("remote-adb",Context.MODE_PRIVATE)
    private val keyDir=File(context.filesDir,"adb-key").apply{mkdirs()}
    @Volatile var ready=false;private set
    @Volatile var message="未连接。先开启设备 ADB 调试，再确认屏幕上的授权请求。";private set
    private val keyPair:KeyPair by lazy {
        val privateFile=File(keyDir,"private.der");val publicFile=File(keyDir,"public.der")
        if(privateFile.exists()&&publicFile.exists()){
            try{
                KeyPair(KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(publicFile.readBytes())),KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(privateFile.readBytes())))
            }catch(_:Throwable){
                try{privateFile.delete()}catch(_:Throwable){}
                try{publicFile.delete()}catch(_:Throwable){}
                KeyPairGenerator.getInstance("RSA").apply{initialize(2048)}.generateKeyPair().also{privateFile.writeBytes(it.private.encoded);publicFile.writeBytes(it.public.encoded)}
            }
        }
        else KeyPairGenerator.getInstance("RSA").apply{initialize(2048)}.generateKeyPair().also{privateFile.writeBytes(it.private.encoded);publicFile.writeBytes(it.public.encoded)}
    }
    private val adbLock=Any()
    @Volatile private var adbSocket:Socket?=null
    private var lastAdbUse=0L
    @Volatile private var connectingSocket:Socket?=null
    @Volatile private var connectionGeneration=0L
    private val connectionStateLock=Any()
    private var adbInput:DataInputStream?=null
    private var adbOutput:OutputStream?=null
    private var adbPort=-1
    private var adbLocalId=1
    @Volatile private var lastAutoProbeAt=0L
    fun enabled()=prefs.getBoolean("enabled",false)
    fun port()=prefs.getInt("port",5555)
    fun disconnect(){
        synchronized(connectionStateLock){connectionGeneration++;prefs.edit().putBoolean("enabled",false).putBoolean("manual_disconnect",true).apply();ready=false}
        runCatching{adbSocket?.close()}
        runCatching{connectingSocket?.close()}
        needsPairing = false
        message="已关闭 ADB 系统遥控"
        AppThreads.onIo{synchronized(adbLock){if(!enabled())closeAdb()}}
    }
    @Synchronized fun restore():Boolean {
        if (!enabled()) return false
        if (ready && adbSocket?.isClosed == false) return true
        return connectAvailable(connectionGeneration, false)
    }

    val supportsPairing get() = !BuildConfig.KITKAT_APK && WirelessAdbBackend.pairingSupported()

    @Synchronized fun pairWireless(code: String): Boolean {
        if (!supportsPairing || code.length != 6 || code.any { it !in '0'..'9' }) {
            message = "请检查设备是否支持无线配对及六位配对码"
            return false
        }
        val generation = connectionGeneration
        try {
            WirelessAdbBackend.pair(appContext, keyPair, keyDir, code)
        } catch (error: IllegalStateException) {
            message = error.message ?: "无线配对未完成"
            return false
        } catch (_: Exception) {
            message = "配对失败，请核对六位配对码并保持配对页面打开"
            return false
        }
        synchronized(connectionStateLock) {
            if (generation != connectionGeneration) return false
            prefs.edit().putBoolean("enabled", true).putBoolean("manual_disconnect", false).apply()
        }
        lastAutoProbeAt = 0L
        if (connectAvailable(generation, false)) return true
        message = "已配对，暂未连上无线调试，请保持无线调试开启后再按一次遥控键"
        return false
    }

    @Synchronized fun tryAutoConnect():Boolean {
        if(ready && adbSocket?.isClosed == false)return true
        if(prefs.getBoolean("manual_disconnect",false))return false
        val now=SystemClock.elapsedRealtime()
        if(lastAutoProbeAt!=0L&&now-lastAutoProbeAt<10_000L)return false
        lastAutoProbeAt=now
        val connected=connectAvailable(connectionGeneration, true)
        lastAutoProbeAt=if(connected)0L else SystemClock.elapsedRealtime()
        return connected
    }
    private fun connectAvailable(generation: Long, authorize: Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + 12_000L
        fun remaining() = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        fun probe(port: Int) = generation == connectionGeneration && remaining() > 0 &&
            connect(port, generation, remaining().toInt(), authorize)
        val saved = port()
        if (probe(saved)) return true
        if (needsPairing || generation != connectionGeneration) return false
        if (saved != 5555 && probe(5555)) return true
        if (!WirelessAdbBackend.supported() || remaining() == 0L || needsPairing) return false
        val discovered = WirelessAdbBackend.discoverConnectPort(appContext, minOf(3500L, remaining()))
        return discovered in 1024..65535 && discovered != saved && discovered != 5555 && probe(discovered)
    }

    @Volatile var needsPairing = false
        private set

    fun connect(port:Int):Boolean = connect(port,connectionGeneration,60_000)
    private fun connect(port:Int,generation:Long,timeoutMs:Int,authorize:Boolean=true):Boolean = synchronized(adbLock) {
        if(port !in 1024..65535){message="端口应为 1024–65535";return false}
        if(generation!=connectionGeneration||timeoutMs<=0)return false
        needsPairing = false
        try {
            val result = shell("echo tvbridge-adb-ready", port, authorize, timeoutMs)
            check(result.contains("tvbridge-adb-ready")) { "ADB 测试未通过" }
            synchronized(connectionStateLock) {
                check(generation == connectionGeneration) { "连接已取消" }
                prefs.edit().putInt("port", port).putBoolean("enabled", true)
                    .putBoolean("manual_disconnect", false).apply()
                ready = true
                message = "ADB 已授权，可跨应用遥控"
            }
            true
        } catch (error: Exception) {
            closeAdb()
            if (generation != connectionGeneration) return@synchronized false
            ready = false
            needsPairing = supportsPairing && error is javax.net.ssl.SSLException
            message = when (error) {
                is javax.net.ssl.SSLException -> "One 未获得本机无线调试授权，请先完成配对"
                is EOFException -> "ADB 连接已断开，请检查调试服务或其他设备占用情况"
                is ConnectException -> "本机 ADB 端口 $port 拒绝连接，请检查调试服务和端口"
                is SocketTimeoutException -> "连接本机 ADB 端口 $port 超时，请检查无线调试状态"
                else -> "ADB 不可用：${error.message ?: "请检查调试端口和屏幕授权"}"
            }
            false
        }
    }
    @Volatile var authReport:List<Pair<String,Boolean>> = emptyList()
        private set
    fun clearAuthReport(){authReport=emptyList()}
    private fun appOpsAllowed(op:String):Boolean {
        if(android.os.Build.VERSION.SDK_INT<21)return false
        return runCatching{(appContext.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager)
            .checkOpNoThrow(op,android.os.Process.myUid(),appContext.packageName)==android.app.AppOpsManager.MODE_ALLOWED}.getOrDefault(false)
    }
    private fun bootAppApplicable():Boolean {
        if(cleanSetting(shell("settings get system boot_app_componentname",port(),false))!="none")return true
        return shell("pm path com.tcl.ttvs",port(),false).contains("package:")
    }
    fun authorizeDesktop():Boolean {
        if(!enabled()||!ready)return false
        return try{
            val pkg=appContext.packageName;check(pkg=="com.tvbridge.app")
            val report=linkedMapOf<String,Boolean>()
            shell("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS",port(),false)
            report["系统设置写入"]=androidx.core.content.ContextCompat.checkSelfPermission(appContext,android.Manifest.permission.WRITE_SECURE_SETTINGS)==android.content.pm.PackageManager.PERMISSION_GRANTED
            if(android.os.Build.VERSION.SDK_INT>=21){
                shell("appops set $pkg GET_USAGE_STATS allow",port(),false)
                report["使用情况访问"]=DesktopPolicy.usageAllowed(appContext)
            }
            if(android.os.Build.VERSION.SDK_INT>=23){
                runCatching{shell("appops set $pkg SYSTEM_ALERT_WINDOW allow",port(),false)}
                report["悬浮窗"]=appOpsAllowed(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW)
            }
            runCatching{
                for(op in listOf("APP_AUTO_START","APP_ASSOC_START","AUTO_START","ASSOC_START","REQUEST_INSTALL_PACKAGES"))shell("appops set $pkg $op allow",port(),false)
                if(android.os.Build.VERSION.SDK_INT>=33)shell("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow",port(),false)
            }
            if(DesktopPolicy.volumeFilterUnsafe(appContext)&&runCatching{shell("service list",port(),false).contains("skyresource")}.getOrDefault(false)){
                runCatching{
                    shell("service call skyresource 5 s16 $pkg i32 0 i32 1",port(),false)
                    shell("service call skyresource 5 s16 $pkg i32 1 i32 2",port(),false)
                }
                report["厂商自启/后台放行"]=runCatching{
                    val mine=shell("dumpsys skyresource app_strategy",port(),false).lineSequence().filter{it.contains(pkg)}.joinToString(" ")
                    mine.contains("autoallow:1")&&mine.contains("backstrate:2")
                }.getOrDefault(false)
            }
            if(DesktopPolicy.stockHomeMustRemainDefault(appContext)){
                runCatching{shell("appops set $pkg ${DesktopPolicy.MIUI_BACKGROUND_START_OP} allow",port(),false)}
                report["后台弹出界面"]=DesktopPolicy.stockHomeBackgroundAllowed(appContext)
            }
            runCatching{
                val guard=ComponentName(appContext,DesktopGuardService::class.java)
                val current=cleanSetting(shell("settings get secure enabled_accessibility_services",port(),false))
                val listed=current.split(':').mapNotNull{ComponentName.unflattenFromString(it)}
                if(guard !in listed){
                    val joined=(listed.map{it.flattenToString()}+guard.flattenToString()).joinToString(":")
                    shell("settings put secure enabled_accessibility_services ${ShellArgument.quote(joined)}",port(),false)
                }
                shell("settings put secure accessibility_enabled 1",port(),false)
            }
            report["无障碍 · One 桌面守护"]=runCatching{
                val guard=ComponentName(appContext,DesktopGuardService::class.java)
                val now=android.provider.Settings.Secure.getString(appContext.contentResolver,android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
                now.split(':').any{ComponentName.unflattenFromString(it)==guard}&&
                    android.provider.Settings.Secure.getInt(appContext.contentResolver,android.provider.Settings.Secure.ACCESSIBILITY_ENABLED,0)==1
            }.getOrDefault(false)
            if(android.os.Build.VERSION.SDK_INT>=24){
                runCatching{
                    if(android.os.Build.VERSION.SDK_INT>=26){
                        shell("cmd notification allow_listener $pkg/.DesktopRevivalService",port(),false)
                    }else{
                        val listenerComp=ComponentName(appContext,DesktopRevivalService::class.java)
                        val cur=cleanSetting(shell("settings get secure enabled_notification_listeners",port(),false))
                        val listed=cur.split(':').mapNotNull{ComponentName.unflattenFromString(it)}
                        if(listenerComp !in listed){
                            val joined=(listed.map{it.flattenToString()}+listenerComp.flattenToString()).joinToString(":")
                            shell("settings put secure enabled_notification_listeners ${ShellArgument.quote(joined)}",port(),false)
                        }
                    }
                }
                val listener=ComponentName(appContext,DesktopRevivalService::class.java)
                report["通知监听"]=android.provider.Settings.Secure.getString(appContext.contentResolver,"enabled_notification_listeners").orEmpty()
                    .split(':').any{ComponentName.unflattenFromString(it)==listener}
            }
            if(bootAppApplicable())report["开机启动项"]=applyBootApp()
            authReport=report.toList()
            val failed=report.filterValues{!it}.keys
            message=if(failed.isEmpty())"桌面授权已配置" else "授权未全部完成：${failed.joinToString("、")}未生效"
            failed.isEmpty()
        }catch(_:Exception){message="授权未完成，请检查系统遥控连接";false}
    }
    private fun cleanSetting(value:String)=value.trim().let{if(it.isEmpty()||it=="null")"none" else it}
    private val bootBackupValue=Regex("^[A-Za-z0-9_./$]+$")

    private fun localDesktopBackup(key:String):String? =
        runCatching{android.provider.Settings.Global.getString(appContext.contentResolver,key)?.trim()?.takeUnless{it.isEmpty()||it=="null"}}.getOrNull()

    private fun readDesktopBackup(key:String):String? {
        val value=shell("settings get global $key",port(),false).trim()
        check(value.isNotEmpty()){ "无法读取桌面配置备份" }
        return value.takeUnless{it=="null"}
    }

    private fun saveDesktopBackup(key:String,value:String):Boolean {
        val existing=readDesktopBackup(key)
        if(existing!=null)return existing==value
        shell("settings put global $key ${ShellArgument.quote(value)}",port(),false)
        return readDesktopBackup(key)==value
    }

    private fun clearDesktopBackup(key:String):Boolean {
        shell("settings delete global $key",port(),false)
        return readDesktopBackup(key)==null
    }

    @Synchronized
    fun applyBootApp():Boolean {
        if(!ready)return false
        val own="${appContext.packageName}/.MainActivity"
        val current=cleanSetting(shell("settings get system boot_app_componentname",port(),false))

        val tcl=shell("pm path com.tcl.ttvs",port(),false).contains("package:")
        if(!tcl&&current=="none")return false
        val mode=cleanSetting(shell("settings get system boot_app_mode",port(),false))
        val prefs=appContext.getSharedPreferences("startup",Context.MODE_PRIVATE)
        val backup=readDesktopBackup("onetv_boot_previous")?.split('|')
        val previousApp=backup?.getOrNull(0)?:prefs.getString("boot_app_previous",null)?:current
        val previousMode=backup?.getOrNull(1)?:prefs.getString("boot_mode_previous",null)?:mode
        if(previousApp==own){
            if(current!=own)return false
            if(backup==null){
                val originalMode=if(bootBackupValue.matches(mode))mode else "none"
                if(!saveDesktopBackup("onetv_boot_previous","none|$originalMode"))return false
                if(!prefs.edit().putString("boot_app_previous","none").putString("boot_mode_previous",originalMode).commit())return false
            }
            return true
        }
        if(!bootBackupValue.matches(previousApp)||!bootBackupValue.matches(previousMode))return false
        if(!saveDesktopBackup("onetv_boot_previous","$previousApp|$previousMode"))return false
        if(!prefs.edit().putString("boot_app_previous",previousApp).putString("boot_mode_previous",previousMode).commit())return false
        if(current==own)return true
        if(mode=="none")shell("settings put system boot_app_mode boot_launcher",port(),false)
        shell("settings put system boot_app_componentname ${ShellArgument.quote(own)}",port(),false)
        return cleanSetting(shell("settings get system boot_app_componentname",port(),false))==own
    }
    fun bootAppPending():Boolean=appContext.getSharedPreferences("startup",Context.MODE_PRIVATE).contains("boot_app_previous")||
        localDesktopBackup("onetv_boot_previous")!=null
    fun vendorHomePending():Boolean=appContext.getSharedPreferences("startup",Context.MODE_PRIVATE).contains("desktop_vt_previous")||
        localDesktopBackup("onetv_vt_home_previous")!=null||localDesktopBackup("onetv_vt_boot_source_previous")!=null
    @Synchronized
    fun restoreBootApp():Boolean {
        if(!bootAppPending())return true
        if(!ready)return false
        val prefs=appContext.getSharedPreferences("startup",Context.MODE_PRIVATE)
        return try{
            val backup=readDesktopBackup("onetv_boot_previous")?.split('|')
            if(backup!=null&&backup.size!=2)return false
            val app=backup?.get(0)?:prefs.getString("boot_app_previous",null)?:return true
            val mode=backup?.get(1)?:prefs.getString("boot_mode_previous","none").orEmpty()
            if(!bootBackupValue.matches(app)||!bootBackupValue.matches(mode)||app=="${appContext.packageName}/.MainActivity")return false
            val current=cleanSetting(shell("settings get system boot_app_componentname",port(),false))
            if(current!="${appContext.packageName}/.MainActivity"&&current!=app){
                if(!clearDesktopBackup("onetv_boot_previous"))return false
                return prefs.edit().remove("boot_app_previous").remove("boot_mode_previous").commit()
            }
            if(app=="none")shell("settings delete system boot_app_componentname",port(),false)
            else shell("settings put system boot_app_componentname ${ShellArgument.quote(app)}",port(),false)
            if(mode=="none")shell("settings delete system boot_app_mode",port(),false)
            else shell("settings put system boot_app_mode ${ShellArgument.quote(mode)}",port(),false)
            val nowApp=cleanSetting(shell("settings get system boot_app_componentname",port(),false))
            val nowMode=cleanSetting(shell("settings get system boot_app_mode",port(),false))
            if(nowApp!=app||nowMode!=mode)return false
            if(!clearDesktopBackup("onetv_boot_previous"))return false
            prefs.edit().remove("boot_app_previous").remove("boot_mode_previous").commit()
        }catch(_:Exception){false}
    }
    @Synchronized
    fun setDefaultHome(component:ComponentName):Boolean {
        if(!ready||android.os.Build.VERSION.SDK_INT<21)return false
        if(component.packageName==appContext.packageName&&DesktopPolicy.keepStockHome(appContext))return false
        val id=component.flattenToString()
        if(!Regex("^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$").matches(id))return false
        return try{
            val pkg=component.packageName
            val startup=appContext.getSharedPreferences("startup",Context.MODE_PRIVATE)
            val packagePattern=Regex("^[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+$")
            var vendorHome=false
            if(pkg==appContext.packageName&&DesktopPolicy.passKeys(appContext)){
                vendorHome=runCatching{
                    val before=shell("getprop persist.vt.use_home_pkg",port(),false).trim()
                    val hasVidaaLauncher=DesktopPolicy.installed(appContext,"com.jamdeo.tv.vod")
                    val originallyEmpty=before.isEmpty()&&hasVidaaLauncher
                    if(packagePattern.matches(before)||originallyEmpty){
                        val previous=readDesktopBackup("onetv_vt_home_previous")
                            ?:startup.getString("desktop_vt_previous",null)
                            ?:if(originallyEmpty||before==pkg)"-" else before
                        if(previous!=null&&previous!=pkg&&(previous=="-"||packagePattern.matches(previous))&&
                            saveDesktopBackup("onetv_vt_home_previous",previous)&&
                            startup.edit().putString("desktop_vt_previous",previous).commit()&&before!=pkg){
                            shell("setprop persist.vt.use_home_pkg ${ShellArgument.quote(pkg)}",port(),false)
                        }
                        val homeApplied=shell("getprop persist.vt.use_home_pkg",port(),false).trim()==pkg
                        if(homeApplied&&android.os.Build.VERSION.SDK_INT>=30&&hasVidaaLauncher){
                            runCatching{applyVidaaBootSource(pkg)}.onFailure{android.util.Log.w("OneDesktop","VIDAA boot source was not configured",it)}
                        }
                        homeApplied
                    }else false
                }.getOrDefault(false)
            }else if(pkg!=appContext.packageName){
                restoreVendorHomePkg()
            }
            val command=if(android.os.Build.VERSION.SDK_INT>=24)"cmd package"else "pm"
            if(android.os.Build.VERSION.SDK_INT>=29)runCatching{shell("cmd role add-role-holder --user 0 android.app.role.HOME '$pkg'",port(),false,timeout=2500)}
            shell("$command set-home-activity --user 0 '$id'",port(),false)
            val result=shell("$command resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME",port(),false)
            vendorHome||result.lineSequence().mapNotNull{ComponentName.unflattenFromString(it.trim())}.lastOrNull()?.packageName==component.packageName
        }catch(_:Exception){false}
    }
    private fun applyVidaaBootSource(packageName:String) {
        val current=shell("getprop persist.sys.boot.source_pkg",port(),false).trim()
        if(current.isNotEmpty()){
            if(current==packageName&&readDesktopBackup("onetv_vt_boot_source_previous")==null){
                saveDesktopBackup("onetv_vt_boot_source_previous","-")
            }
            return
        }
        if(saveDesktopBackup("onetv_vt_boot_source_previous","-")){
            shell("setprop persist.sys.boot.source_pkg ${ShellArgument.quote(packageName)}",port(),false)
            check(shell("getprop persist.sys.boot.source_pkg",port(),false).trim()==packageName)
        }
    }

    private fun restoreVidaaProperty(property:String,key:String,previous:String):Boolean {
        val original=if(previous=="-")"" else previous
        if(shell("getprop $property",port(),false).trim()==appContext.packageName){
            shell("setprop $property ${ShellArgument.quote(original)}",port(),false)
            if(shell("getprop $property",port(),false).trim()!=original)return false
        }
        return clearDesktopBackup(key)
    }

    @Synchronized
    fun restoreVendorHomePkg():Boolean {
        if(!vendorHomePending())return true
        if(!ready)return false
        val startup=appContext.getSharedPreferences("startup",Context.MODE_PRIVATE)
        return try{
            val sourceRestored=runCatching{
                val source=readDesktopBackup("onetv_vt_boot_source_previous")
                source==null||source=="-"&&restoreVidaaProperty("persist.sys.boot.source_pkg","onetv_vt_boot_source_previous",source)
            }.getOrDefault(false)
            val previous=readDesktopBackup("onetv_vt_home_previous")
                ?:startup.getString("desktop_vt_previous",null)?:return sourceRestored
            val packagePattern=Regex("^[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+$")
            val own=appContext.packageName
            if((previous!="-"&&!packagePattern.matches(previous))||previous==own)return false
            if(!restoreVidaaProperty("persist.vt.use_home_pkg","onetv_vt_home_previous",previous))return false
            startup.edit().remove("desktop_vt_previous").commit()&&sourceRestored
        }catch(_:Exception){false}
    }
    fun cleanSystem(killBackground:Boolean,trimCaches:Boolean):Boolean {
        if(!enabled())return false
        if(!ready&&!restore())return false
        return try{
            if(killBackground)shell("am kill-all",port(),false,4000)
            if(trimCaches)shell("pm trim-caches 9999999999",port(),false,8000)
            ready=true;true
        }catch(_:Exception){false}
    }
    fun command(cmd:String):Boolean {
        if(!enabled())return false
        fun exec(shellCmd:String):String? = shell(shellCmd,port(),false)
        val inputCmd=when(cmd){
            "liveOpen"->"am start -n com.tvbridge.app/.MainActivity --ez open_live true"
            else->{
                val key=when(cmd){
                    "power"->26
                    "volumeUp"->24
                    "volumeDown"->25
                    "volumeMute"->164
                    else->RemoteNavigation.keyCode(cmd).takeIf{it!=0}?:return false
                }
                "input keyevent "+(if(cmd=="power"&&android.os.Build.VERSION.SDK_INT>=21)"--longpress " else "")+key
            }
        }
        return try{
            val output=exec(inputCmd)?:return false
            if(cmd!="liveOpen")check(!Regex("permission denied|exception|usage:|error:|unknown|not found",RegexOption.IGNORE_CASE).containsMatchIn(output)){"设备拒绝此输入命令"}
            ready=true
            true
        }catch(e:Exception){ready=false;lastAutoProbeAt=0L;message="ADB 已断开，请重试：${e.message.orEmpty()}";false}
    }
    fun pointerTap(x:Int,y:Int)=pointerInput("input tap ${x.coerceIn(0,16384)} ${y.coerceIn(0,16384)}")
    fun sendText(text:String):Boolean {
        if(!RemoteText.valid(text))return false
        if(!enabled()||!ready){message="文字未发送，请先连接系统遥控";return false}
        return try{
            val component=ComponentName(appContext,RemoteInputService::class.java).flattenToShortString()
            val result=TextInputSession.send(text,component,{shell(it,port(),false)},{RemoteInputService.commit(it)})
            message=when{
                result.committed&&!result.restored->"文字已输入；恢复键盘失败，请在电视切换键盘"
                result.committed->"文字已输入到电视"
                else->"文字未发送，请先选中电视输入框"
            }
            result.committed
        }catch(_:Exception){message="文字输入失败，请检查系统遥控连接";false}
    }
    fun pointerScroll(points:IntArray):Boolean {
        if(points.size!=4)return false
        return pointerInput("input swipe "+points.joinToString(" "){it.coerceIn(0,16384).toString()}+" 160")
    }
    private fun pointerInput(command:String):Boolean {
        if(!enabled()||!ready)return false
        return try{val output=shell(command,port(),false);check(!output.contains("Exception",true)&&!output.contains("Permission denied",true)&&!output.contains("Error:",true));true}catch(e:Exception){ready=false;message="系统输入失败，请重新连接";false}
    }
    fun installApk(file:File):Boolean {
        if(!enabled()||!ready)return false
        if(android.os.Build.VERSION.SDK_INT<21){
            message="Android 4.4 不支持 ADB 流式静默安装，请使用系统安装器"
            return false
        }
        return try{
            check(file.isFile&&file.extension.equals("apk",true)&&file.canonicalFile.parentFile==File(appContext.filesDir,"received").canonicalFile)
            shell("pm install -r -S ${file.length()}",port(),false,120000,file).trim().endsWith("Success")
        }catch(_:Exception){false}
    }
    private fun closeAdb(){
        runCatching{adbSocket?.close()}
        adbSocket=null;adbInput=null;adbOutput=null;adbPort=-1;lastAdbUse=0L
    }
    private fun ensureAdb(port:Int,authorize:Boolean,deadline:Long,timeout:Int){
        if(adbSocket!=null&&adbPort==port&&adbInput!=null&&adbOutput!=null)return
        closeAdb()
        val socket=Socket()
        connectingSocket=socket
        var activeSocket:Socket=socket
        try{
            try {
                socket.connect(InetSocketAddress("127.0.0.1",port),2500)
            } catch (error: ConnectException) {
                val local = com.tvbridge.app.cast.Net.lanIpv4() ?: throw error
                if (local == "127.0.0.1") throw error
                socket.close()
                activeSocket = Socket()
                connectingSocket = activeSocket
                activeSocket.connect(InetSocketAddress(local, port),2500)
            }
            activeSocket.tcpNoDelay=true
            activeSocket.soTimeout=if(authorize)30000 else timeout
            var input=DataInputStream(BufferedInputStream(activeSocket.getInputStream()));var output=activeSocket.getOutputStream()
            fun readPacket():AdbWire.Packet{
                val remaining=deadline-SystemClock.elapsedRealtime()
                if(remaining<=0)throw SocketTimeoutException("ADB 命令总超时")
                activeSocket.soTimeout=minOf(remaining,if(authorize)30000L else timeout.toLong()).coerceAtLeast(1000).toInt()
                return AdbWire.read(input)
            }
            AdbWire.write(output,"CNXN",0x01000000,4096,"host::\u0000".toByteArray())
            var sentSignature=false;var connected=false;var tlsUpgraded=false
            repeat(6){if(!connected){val packet=readPacket();when(packet.command){
                "CNXN"->connected=true
                "STLS"->{
                    check(WirelessAdbBackend.supported()&&!tlsUpgraded){"这是配对码无线调试端口，需要 Android 11+ 并先完成无线配对。"}
                    AdbWire.write(output,"STLS",0x01000000,0)
                    activeSocket=WirelessAdbBackend.upgradeToTls(activeSocket,keyPair,keyDir,minOf(30000,timeout))
                    input=DataInputStream(BufferedInputStream(activeSocket.getInputStream()))
                    output=activeSocket.getOutputStream()
                    tlsUpgraded=true
                }
                "AUTH"->{check(packet.arg0==1&&packet.data.size==20){"不支持的 ADB 授权格式"};if(!sentSignature){AdbWire.write(output,"AUTH",2,0,AdbWire.sign(keyPair.private,packet.data));sentSignature=true}else{check(authorize){"请在投影仪上重新确认 ADB 授权"};AdbWire.write(output,"AUTH",3,0,(AdbWire.publicKey(keyPair.public as RSAPublicKey)+" tvbridge@android\u0000").toByteArray())}}
                else->error("设备未返回 ADB 协议")
            }}}
            check(connected){"未获授权，请在投影仪确认后重试"}
            adbSocket=activeSocket;adbInput=input;adbOutput=output;adbPort=port
        }catch(e:Exception){runCatching{activeSocket.close()};throw e}finally{connectingSocket=null}
    }
    private fun shell(command:String,port:Int,authorize:Boolean,timeout:Int=5000,payload:File?=null):String = synchronized(adbLock){
        if(!authorize)check(enabled()){"ADB 已关闭"}
        if(adbSocket!=null&&SystemClock.elapsedRealtime()-lastAdbUse>=60_000){
            runCatching{check(shellExchange("echo one-connection-check",port,false,2500,null).contains("one-connection-check"))}
                .onFailure{closeAdb()}
        }
        val reused=adbSocket!=null
        val output=try{
            shellExchange(command,port,authorize,timeout,payload)
        }catch(e:IOException){
            if(reused&&payload==null&&(!authorize||enabled())){
                closeAdb()
                shellExchange(command,port,authorize,timeout,null)
            }else throw e
        }
        if(!authorize)check(enabled()){"ADB 已关闭"}
        lastAdbUse=SystemClock.elapsedRealtime()
        output
    }
    private fun shellExchange(command:String,port:Int,authorize:Boolean,timeout:Int,payload:File?):String {
        val budget=if(payload!=null||authorize||command=="echo tvbridge-adb-ready")timeout else 30000
        val deadline=SystemClock.elapsedRealtime()+budget
        try{
            ensureAdb(port,authorize,deadline,timeout)
            val socket=adbSocket!!;val input=adbInput!!;val output=adbOutput!!
            val localId=adbLocalId++
            if(adbLocalId>0x3fffffff)adbLocalId=1
            fun readPacket():AdbWire.Packet{
                val remaining=deadline-SystemClock.elapsedRealtime()
                if(remaining<=0)throw SocketTimeoutException("ADB 命令总超时")
                socket.soTimeout=minOf(remaining,if(authorize)30000L else timeout.toLong()).coerceAtLeast(1000).toInt()
                return AdbWire.read(input)
            }
            AdbWire.write(output,"OPEN",localId,0,("shell:$command\u0000").toByteArray());val text=ByteArrayOutputStream();var remote=0
            val upload=payload?.inputStream()
            try{
                val buffer=ByteArray(4096)
                while(true){
                    val packet=readPacket()
                    if(packet.arg1!=localId)continue
                    if(remote!=0&&packet.arg0!=remote&&!(packet.command=="CLSE"&&packet.arg0==0))throw java.io.IOException("ADB 响应流不匹配")
                    when(packet.command){
                        "OKAY"->{remote=packet.arg0;if(upload!=null){val count=upload.read(buffer);if(count>0)AdbWire.write(output,"WRTE",localId,remote,buffer.copyOf(count))}}
                        "WRTE"->{remote=packet.arg0;check(text.size()+packet.data.size<=1024*1024){"ADB 响应过大"};text.write(packet.data);AdbWire.write(output,"OKAY",localId,remote)}
                        "CLSE"->{if(packet.arg0!=0)AdbWire.write(output,"CLSE",localId,packet.arg0);return text.toString("UTF-8")}
                        else->error("ADB 命令连接中断")
                    }
                }
            }finally{upload?.close()}
            error("ADB 响应连接中断")
        }catch(e:Exception){closeAdb();throw e}
    }
}

object AdbWire {
    data class Packet(val command:String,val arg0:Int,val arg1:Int,val data:ByteArray)
    private fun code(command:String)=ByteBuffer.wrap(command.toByteArray(Charsets.US_ASCII)).order(ByteOrder.LITTLE_ENDIAN).int
    fun write(out:OutputStream,command:String,a:Int,b:Int,data:ByteArray=byteArrayOf()){
        val code=code(command);val checksum=data.sumOf{it.toInt() and 255};val header=ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN).putInt(code).putInt(a).putInt(b).putInt(data.size).putInt(checksum).putInt(code.inv()).array();out.write(header);out.write(data);out.flush()
    }
    fun read(input:DataInputStream):Packet {
        val header=ByteArray(24);input.readFully(header);val h=ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);val command=h.int;val a=h.int;val b=h.int;val length=h.int;val checksum=h.int;check(h.int==command.inv()&&length in 0..1048576){"无效 ADB 数据头"};val data=ByteArray(length);input.readFully(data);check(checksum==data.sumOf{it.toInt() and 255}){"ADB 数据校验失败"};val name=String(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(command).array(),Charsets.US_ASCII);return Packet(name,a,b,data)
    }
    fun sign(key:PrivateKey,token:ByteArray):ByteArray {val prefix=byteArrayOf(0x30,0x21,0x30,0x09,0x06,0x05,0x2b,0x0e,0x03,0x02,0x1a,0x05,0x00,0x04,0x14);return Cipher.getInstance("RSA/ECB/PKCS1Padding").run{init(Cipher.ENCRYPT_MODE,key);doFinal(prefix+token)}}
    fun publicKey(key:RSAPublicKey):String {
        require(key.modulus.bitLength()==2048)
        val n=key.modulus;val base=BigInteger.ONE.shiftLeft(32);val inv=base.subtract(n.modInverse(base)).toLong().toInt()
        fun little(value:BigInteger):ByteArray{val result=ByteArray(256);val bytes=value.toByteArray().reversedArray();System.arraycopy(bytes,0,result,0,minOf(bytes.size,256));return result}
        val binary=ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN).putInt(64).putInt(inv).put(little(n)).put(little(BigInteger.ONE.shiftLeft(4096).mod(n))).putInt(key.publicExponent.toInt()).array()
        return Base64.encodeToString(binary,Base64.NO_WRAP)
    }
}
