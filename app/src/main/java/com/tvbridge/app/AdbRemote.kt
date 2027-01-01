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
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import android.util.Base64
import javax.crypto.Cipher

class AdbRemote(context:Context,private val submitPair:(()->Unit,()->Unit)->Boolean=AppThreads::onNet){
    internal companion object {
        val desktopStartupOps=listOf("APP_AUTO_START","APP_ASSOC_START","AUTO_START","ASSOC_START")
    }
    private val appContext=context.applicationContext
    private val prefs=context.getSharedPreferences("remote-adb",Context.MODE_PRIVATE)
    private val keyDir=File(context.filesDir,"adb-key").apply{mkdirs()}
    @Volatile var ready=false;private set
    @Volatile var message="未连接。先开启设备 ADB 调试，再确认屏幕上的授权请求。";private set
    private var keyProvider:(()->KeyPair)?=null
    private var loopbackOnly=false
    @Volatile private var cleanupCancelled=false
    private val keyPair:KeyPair by lazy {
        keyProvider?.let{return@lazy it()}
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
    private val adbLock=ReentrantLock()
    @Volatile private var adbSocket:Socket?=null
    private var lastAdbUse=0L
    private enum class Mode { PAIR, CONNECT, RESTORE, AUTO, RECONNECT }

    private inner class Attempt(val mode:Mode,val target:Int,val code:String,val id:String) {
        val interactive get()=mode==Mode.PAIR||id.isNotEmpty()
        var socket:Socket?=null
        val task=FutureTask{runAttempt(this)}
        fun track(value:Socket)=synchronized(connectionStateLock){
            check(active===this){"连接已取消"}
            socket=value
        }
    }

    private val connectionStateLock=Any()
    @Volatile private var active:Attempt?=null
    private var adbInput:DataInputStream?=null
    private var adbOutput:OutputStream?=null
    private var adbPort=-1
    private var adbLocalId=1
    @Volatile private var lastAutoProbeAt=0L
    @Volatile var needsPairing=false
        private set
    val supportsPairing get()=!BuildConfig.KITKAT_APK&&WirelessAdbBackend.pairingSupported()
    val pairing get()=active?.mode==Mode.PAIR
    val probing get()=active?.let{it.mode!=Mode.PAIR}==true
    private var pairRequest=""
    private var pairResult=""
    private var requestSucceeded=false

    fun enabled()=prefs.getBoolean("enabled",false)
    fun port()=prefs.getInt("port",5555)
    fun restore()=enabled() && start(Mode.RESTORE)
    fun connect(port:Int,request:String="")=start(Mode.CONNECT,port,id=request)
    fun tryAutoConnect()=start(Mode.AUTO)
    fun reconnectInBackground(){if(enabled())start(Mode.RECONNECT)}
    fun pairWireless(code:String,request:String="")=start(Mode.PAIR,code=code,id=request)

    fun status(json:org.json.JSONObject)=synchronized(connectionStateLock){
        json.put("adbPort",port()).put("systemRemote",ready).put("adbEnabled",enabled()).put("adbReady",ready)
            .put("adbPairSupported",supportsPairing).put("adbPairing",pairing)
            .put("adbRequestPending",active?.interactive==true)
            .put("adbRequestSucceeded",requestSucceeded)
            .put("adbPairRequest",pairRequest).put("adbPairResult",pairResult).put("adbMessage",message)
    }

    fun cancelRequest(request:String)=cancel(request)
    fun disconnect()=cancel(null)

    private fun cancel(request:String?){
        val sockets=synchronized(connectionStateLock){
            val job=active
            if(request!=null&&(request.isEmpty()||job?.id!=request))return
            active=null
            job?.task?.cancel(true)
            pairResult=if(job?.mode==Mode.PAIR&&request!=null)"已取消配对" else "已取消连接"
            if(request==null){
                ready=false
                needsPairing=false
                prefs.edit().putBoolean("enabled",false).putBoolean("manual_disconnect",true).apply()
                message="已关闭 ADB 系统遥控"
            }
            listOfNotNull(job?.socket,if(request==null)adbSocket else null)
        }
        sockets.forEach{runCatching{it.close()}}
    }

    private fun start(mode:Mode,target:Int=port(),code:String="",id:String=""):Boolean {
        var join=false
        val job=synchronized(connectionStateLock){
            if(id.isNotEmpty()&&(id.length!=32||id.any{it !in '0'..'9'&&it !in 'a'..'f'}))return false
            if(mode==Mode.PAIR){
                if(!supportsPairing||code.length!=6||code.any{it !in '0'..'9'}){
                    message="请检查设备是否支持无线配对及六位配对码"
                    return false
                }
            }else if(mode!=Mode.CONNECT){
                if(ready&&adbSocket?.isClosed==false)return true
                if(prefs.getBoolean("manual_disconnect",false))return false
                // Join a background probe without holding the lock it needs to finish.
                // Explicit pairing and port requests keep their own cancellation scope.
                val current=active
                if(current!=null && !current.interactive && (mode==Mode.AUTO || mode==Mode.RESTORE)){
                    join=true
                    return@synchronized current
                }
                if(mode!=Mode.RESTORE&&lastAutoProbeAt!=0L&&SystemClock.elapsedRealtime()-lastAutoProbeAt<10_000)return false
            }
            if(active!=null){
                if(mode==Mode.PAIR||mode==Mode.CONNECT)message="正在配对或连接，请稍后再试"
                return false
            }
            if(mode==Mode.PAIR||id.isNotEmpty()){
                pairRequest=id
                requestSucceeded=false
                pairResult=if(mode==Mode.PAIR)"正在配对…" else "正在连接…"
            }
            Attempt(mode,target,code,id).also{active=it}
        }
        if(join){
            return try {
                job.task.get(if(mode==Mode.AUTO) 8L else 12L,TimeUnit.SECONDS) && ready && enabled()
            } catch(_:InterruptedException){
                Thread.currentThread().interrupt()
                false
            } catch(_:java.util.concurrent.ExecutionException){false}
              catch(_:java.util.concurrent.CancellationException){false}
              catch(_:java.util.concurrent.TimeoutException){false}
        }
        if(job.interactive||mode==Mode.RECONNECT){
            val reject={
                synchronized(connectionStateLock){
                    if(active===job){
                        message="任务繁忙，请稍后重试"
                        if(job.interactive)pairResult=message
                        job.task.cancel(false)
                        active=null
                    }
                }
            }
            return if(job.interactive)submitPair(reject){job.task.run()}
                else AppThreads.onIo(reject){job.task.run()}
        }
        job.task.run()
        return runCatching{job.task.get()}.getOrDefault(false)
    }

    private fun runAttempt(job:Attempt):Boolean {
        val paired=job.mode==Mode.PAIR
        try{
            if(active!==job)return false
            if(paired){
                WirelessAdbBackend.pair(appContext,keyPair,keyDir,job.code,job::track)
                synchronized(connectionStateLock){
                    if(active!==job)return false
                    job.socket=null
                    pairResult="已配对，正在连接…"
                    lastAutoProbeAt=0L
                }
            }
            val connected=when(job.mode){
                Mode.CONNECT->connect(job,job.target,60_000,true)
                else->ready&&adbSocket?.isClosed==false||connectAvailable(job)
            }
            synchronized(connectionStateLock){
                if(active!==job)return false
                if(job.interactive)requestSucceeded=connected
                if(paired){
                    if(!connected)prefs.edit().putBoolean("enabled",true).putBoolean("manual_disconnect",false).apply()
                    pairResult=if(connected)"已配对并连接" else "已配对，暂未连接，请保持无线调试开启"
                }else if(job.interactive)pairResult=message
                else if(job.mode!=Mode.CONNECT)lastAutoProbeAt=if(connected)0L else SystemClock.elapsedRealtime()
                active=null
            }
            return connected
        }catch(error:Exception){
            synchronized(connectionStateLock){
                if(active===job){
                    if(paired)pairResult=if(error is IllegalStateException)error.message?:"无线配对未完成"
                        else "配对失败，请核对六位配对码并保持配对页面打开"
                    active=null
                }
            }
            return false
        }
    }

    private fun connectAvailable(job:Attempt):Boolean {
        val deadline=SystemClock.elapsedRealtime()+12_000L
        fun remaining()=(deadline-SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        fun probe(port:Int)=active===job&&remaining()>0&&connect(job,port,remaining().toInt(),job.mode==Mode.AUTO)
        if(probe(job.target))return true
        if(needsPairing||active!==job)return false
        if(job.target!=5555&&probe(5555))return true
        if(!WirelessAdbBackend.supported()||remaining()==0L||needsPairing||active!==job)return false
        val discovered=WirelessAdbBackend.discoverConnectPort(appContext,minOf(3500L,remaining()))
        return discovered in 1024..65535&&discovered!=job.target&&discovered!=5555&&probe(discovered)
    }
    private fun connect(job:Attempt,port:Int,timeoutMs:Int,authorize:Boolean):Boolean = adbLock.withLock {
        if(port !in 1024..65535){message="端口应为 1024–65535";return false}
        if(active!==job||timeoutMs<=0)return false
        needsPairing = false
        try {
            val result = shellExchange("echo tvbridge-adb-ready",port,authorize,timeoutMs,null,job=job)
            check(result.contains("tvbridge-adb-ready")) { "ADB 测试未通过" }
            synchronized(connectionStateLock) {
                check(active===job){"连接已取消"}
                prefs.edit().putInt("port", port).putBoolean("enabled", true)
                    .putBoolean("manual_disconnect", false).apply()
                ready = true
                lastAdbUse=SystemClock.elapsedRealtime()
                job.socket=null
                message = "ADB 已授权，可跨应用遥控"
            }
            true
        } catch (error: Exception) {
            closeAdb()
            synchronized(connectionStateLock){
                if(active!==job)return@withLock false
                needsPairing = supportsPairing && error is javax.net.ssl.SSLException
                message = when (error) {
                is javax.net.ssl.SSLException -> "One 未获得本机无线调试授权，请先完成配对"
                is EOFException -> "ADB 连接已断开，请检查调试服务或其他设备占用情况"
                is ConnectException -> "本机 ADB 端口 $port 拒绝连接，请检查调试服务和端口"
                is SocketTimeoutException -> "连接本机 ADB 端口 $port 超时，请检查无线调试状态"
                else -> "ADB 不可用：${error.message ?: "请检查调试端口和屏幕授权"}"
                }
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
    private val bootSettings by lazy {
        BootAppSettings(appContext.packageName, appContext.getSharedPreferences("startup", 0)) { shell(it) }
    }
    private val vidaaSettings by lazy {
        VidaaHomeSettings(appContext.packageName, appContext.getSharedPreferences("startup", 0)) { shell(it) }
    }
    fun authorizeDesktop():Boolean {
        if(!enabled()||!ready)return false
        return try{
            val pkg=appContext.packageName;check(pkg=="com.tvbridge.app")
            val report=linkedMapOf<String,Boolean>()
            shell("pm grant $pkg android.permission.WRITE_SECURE_SETTINGS")
            report["系统设置写入"]=androidx.core.content.ContextCompat.checkSelfPermission(appContext,android.Manifest.permission.WRITE_SECURE_SETTINGS)==android.content.pm.PackageManager.PERMISSION_GRANTED
            if(android.os.Build.VERSION.SDK_INT>=21){
                shell("appops set $pkg GET_USAGE_STATS allow")
                report["使用情况访问"]=DesktopPolicy.usageAllowed(appContext)
            }
            if(android.os.Build.VERSION.SDK_INT>=23){
                runCatching{shell("appops set $pkg SYSTEM_ALERT_WINDOW allow")}
                report["悬浮窗"]=appOpsAllowed(android.app.AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW)
            }
            runCatching{
                // Install permission is unrelated to HOME; changing it can kill this process.
                for(op in desktopStartupOps)shell("appops set $pkg $op allow")
                if(android.os.Build.VERSION.SDK_INT>=33)shell("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
            }
            if(DesktopPolicy.volumeFilterUnsafe(appContext)&&runCatching{shell("service list").contains("skyresource")}.getOrDefault(false)){
                runCatching{
                    shell("service call skyresource 5 s16 $pkg i32 0 i32 1")
                    shell("service call skyresource 5 s16 $pkg i32 1 i32 2")
                }
                report["厂商自启/后台放行"]=runCatching{
                    val mine=shell("dumpsys skyresource app_strategy").lineSequence().filter{it.contains(pkg)}.joinToString(" ")
                    mine.contains("autoallow:1")&&mine.contains("backstrate:2")
                }.getOrDefault(false)
            }
            if(DesktopPolicy.isMiui(appContext)){
                runCatching{shell("appops set $pkg ${DesktopPolicy.MIUI_BACKGROUND_START_OP} allow")}
                report["后台弹出界面"]=DesktopPolicy.stockHomeBackgroundAllowed(appContext)
            }
            runCatching{
                val guard=ComponentName(appContext,DesktopGuardService::class.java)
                val current=cleanSetting(shell("settings get secure enabled_accessibility_services"))
                val listed=current.split(':').mapNotNull{ComponentName.unflattenFromString(it)}
                if(guard !in listed){
                    val joined=(listed.map{it.flattenToString()}+guard.flattenToString()).joinToString(":")
                    shell("settings put secure enabled_accessibility_services ${ShellArgument.quote(joined)}")
                }
                shell("settings put secure accessibility_enabled 1")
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
                        shell("cmd notification allow_listener $pkg/.DesktopRevivalService")
                    }else{
                        val listenerComp=ComponentName(appContext,DesktopRevivalService::class.java)
                        val cur=cleanSetting(shell("settings get secure enabled_notification_listeners"))
                        val listed=cur.split(':').mapNotNull{ComponentName.unflattenFromString(it)}
                        if(listenerComp !in listed){
                            val joined=(listed.map{it.flattenToString()}+listenerComp.flattenToString()).joinToString(":")
                            shell("settings put secure enabled_notification_listeners ${ShellArgument.quote(joined)}")
                        }
                    }
                }
                val listener=ComponentName(appContext,DesktopRevivalService::class.java)
                report["通知监听"]=android.provider.Settings.Secure.getString(appContext.contentResolver,"enabled_notification_listeners").orEmpty()
                    .split(':').any{ComponentName.unflattenFromString(it)==listener}
            }
            bootSettings.applyIfSupported()?.let { report["开机启动项"] = it }
            authReport=report.toList()
            val failed=report.filterValues{!it}.keys
            message=if(failed.isEmpty())"桌面授权已配置" else "授权未全部完成：${failed.joinToString("、")}未生效"
            failed.isEmpty()
        }catch(_:Exception){message="授权未完成，请检查系统遥控连接";false}
    }
    private fun cleanSetting(value:String)=value.trim().let{if(it.isEmpty()||it=="null")"none" else it}


    private fun localDesktopBackup(key:String):String? =
        runCatching{android.provider.Settings.Global.getString(appContext.contentResolver,key)?.trim()?.takeUnless{it.isEmpty()||it=="null"}}.getOrNull()

    fun bootAppPending():Boolean=appContext.getSharedPreferences("startup",Context.MODE_PRIVATE).contains("boot_app_previous")||
        localDesktopBackup(BootAppSettings.BACKUP)!=null
    fun vendorHomePending():Boolean=appContext.getSharedPreferences("startup",Context.MODE_PRIVATE).contains(VidaaHomeSettings.LOCAL_HOME)||
        localDesktopBackup(VidaaHomeSettings.HOME_BACKUP)!=null || localDesktopBackup(VidaaHomeSettings.SOURCE_BACKUP)!=null
    @Synchronized
    fun restoreBootApp():Boolean = !bootAppPending() ||
        (ready && runCatching { bootSettings.restore() }.getOrDefault(false))
    @Synchronized
    fun setDefaultHome(component:ComponentName):Boolean {
        if(!ready||android.os.Build.VERSION.SDK_INT<21)return false
        val id=component.flattenToString()
        if(!Regex("^[A-Za-z0-9_.]+/[A-Za-z0-9_.$]+$").matches(id))return false
        return try{
            val pkg=component.packageName
            val vendorHome = if (pkg == appContext.packageName && DesktopPolicy.passKeys(appContext)) {
                runCatching {
                    vidaaSettings.applyHome(
                        hasLauncher = DesktopPolicy.installed(appContext,"com.jamdeo.tv.vod"),
                        configureSource = android.os.Build.VERSION.SDK_INT >= 30
                    )
                }.getOrDefault(false)
            } else {
                if (pkg != appContext.packageName && !restoreVendorHomePkg()) return false
                false
            }
            val command=if(android.os.Build.VERSION.SDK_INT>=24)"cmd package"else "pm"
            if(android.os.Build.VERSION.SDK_INT>=29)runCatching{shell("cmd role add-role-holder --user 0 android.app.role.HOME '$pkg'",timeout=2500)}
            shell("$command set-home-activity --user 0 '$id'")
            val result=shell("$command resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME")
            vendorHome||result.lineSequence().mapNotNull{ComponentName.unflattenFromString(it.trim())}.lastOrNull()?.packageName==component.packageName
        }catch(_:Exception){false}
    }
    @Synchronized
    fun restoreVendorHomePkg():Boolean = !vendorHomePending() || (ready && vidaaSettings.restore())

    /** Own socket and cancellation scope; never borrows or disconnects the remote-control channel. */
    internal inner class CleanupSession:Closeable {
        private val transport=AdbRemote(appContext).also { it.keyProvider={keyPair};it.loopbackOnly=true }
        @Volatile private var cancelled=false
        fun run():DeepCleanup.Result {
            if(!enabled())return DeepCleanup.Result(issue="后台未清理")
            if(probing||pairing)return DeepCleanup.Result(issue="后台未清理")
            return try {
                check(!cancelled)
                val uid=transport.shellExchange("id -u",port(),false,3500,null,totalTimeoutMs=3500).trim()
                check(uid=="2000"||uid=="0"){"非系统调试连接"}
                DeepCleanup.run(cancelled={cancelled}){command,timeout->
                    check(!cancelled)
                    transport.shellExchange(command,port(),false,timeout,null,totalTimeoutMs=timeout)
                }
            }catch(_:Exception){
                DeepCleanup.Result(issue=if(cancelled)"已取消" else "后台未清理")
            }finally{transport.closeAdb()}
        }
        override fun close(){cancelled=true;transport.cleanupCancelled=true;transport.closeAdb()}
    }
    internal fun cleanupSession()=CleanupSession()

    enum class KeyResult { SENT, NOT_SENT, UNCERTAIN }

    fun command(cmd:String,code:Int=RemoteNavigation.keyCode(cmd)):KeyResult {
        if(!ready||!enabled())return KeyResult.NOT_SENT
        val inputCmd=when(cmd){
            "liveOpen"->"am start -n com.tvbridge.app/.MainActivity --ez open_live true"
            else->{
                val key=when(cmd){
                    "power"->26
                    "volumeUp"->24
                    "volumeDown"->25
                    "volumeMute"->164
                    else->if(code!=0)code else return KeyResult.NOT_SENT
                }
                "input keyevent "+(if(cmd=="power"&&android.os.Build.VERSION.SDK_INT>=21)"--longpress " else "")+key
            }
        }
        val acquired=try { adbLock.tryLock(350,TimeUnit.MILLISECONDS) }
            catch(_:InterruptedException){Thread.currentThread().interrupt();false}
        if(!acquired){
            message="ADB 通道繁忙，按键未发送"
            return KeyResult.NOT_SENT
        }
        val started=System.nanoTime()
        var sending=false
        return try{
            if(!ready||!enabled())return KeyResult.NOT_SENT
            val output=shell(inputCmd,timeout=3000,beforeSend={sending=true})
            if(cmd!="liveOpen"&&inputError.containsMatchIn(output)){
                message="设备拒绝此输入命令"
                KeyResult.NOT_SENT
            }else KeyResult.SENT
        }catch(e:Exception){
            ready=false
            lastAutoProbeAt=0L
            message=if(sending)"按键结果未确认，请检查电视画面" else "ADB 已断开，正在重新连接"
            if(sending)KeyResult.UNCERTAIN else KeyResult.NOT_SENT
        }finally{
            adbLock.unlock()
            RemoteTiming.recordAdb(started)
        }
    }
    private val inputError=Regex("permission denied|exception|usage:|error:|unknown|not found",RegexOption.IGNORE_CASE)
    fun pointerTap(x:Int,y:Int)=pointerInput("input tap ${x.coerceIn(0,16384)} ${y.coerceIn(0,16384)}")
    fun sendText(text:String):Boolean {
        if(!RemoteText.valid(text))return false
        if(!enabled()||!ready){message="文字未发送，请先连接系统遥控";return false}
        return try{
            val component=ComponentName(appContext,RemoteInputService::class.java).flattenToShortString()
            val result=TextInputSession.send(text,component,{shell(it)},{RemoteInputService.commit(it)})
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
        return try{val output=shell(command);check(!output.contains("Exception",true)&&!output.contains("Permission denied",true)&&!output.contains("Error:",true));true}catch(e:Exception){ready=false;message="系统输入失败，请重新连接";false}
    }
    fun installApk(file:File):Boolean {
        if(!enabled()||!ready)return false
        if(android.os.Build.VERSION.SDK_INT<21){
            message="Android 4.4 不支持 ADB 流式静默安装，请使用系统安装器"
            return false
        }
        return try{
            check(file.isFile&&file.extension.equals("apk",true)&&file.canonicalFile.parentFile==File(appContext.filesDir,"received").canonicalFile)
            shell("pm install -r -S ${file.length()}",120000,file).trim().endsWith("Success")
        }catch(_:Exception){false}
    }
    private fun closeAdb(){
        ready=false
        runCatching{adbSocket?.close()}
        adbSocket=null;adbInput=null;adbOutput=null;adbPort=-1;lastAdbUse=0L
    }
    private fun ensureAdb(port:Int,authorize:Boolean,deadline:Long,timeout:Int,job:Attempt?){
        if(adbSocket?.isClosed==false&&adbPort==port&&adbInput!=null&&adbOutput!=null)return
        closeAdb()
        var activeSocket=AdbWire.connectLocal(port,2500,localOnly=loopbackOnly){
            check(!cleanupCancelled){"清理已取消"}
            if(job!=null)job.track(it) else synchronized(connectionStateLock){
                check(enabled()){"ADB 已关闭"}
                adbSocket=it
            }
        }
        try{
            check(!cleanupCancelled){"清理已取消"}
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
        }catch(e:Exception){runCatching{activeSocket.close()};throw e}
    }
    private fun shell(command:String,timeout:Int=5000,payload:File?=null,beforeSend:(()->Unit)?=null):String = adbLock.withLock{
        val port=port()
        check(enabled()){"ADB 已关闭"}
        if(adbSocket!=null&&SystemClock.elapsedRealtime()-lastAdbUse>=60_000){
            runCatching{check(shellExchange("echo one-connection-check",port,false,2500,null).contains("one-connection-check"))}
                .onFailure{closeAdb()}
        }
        val reused=adbSocket!=null
        val output=try{
            shellExchange(command,port,false,timeout,payload,beforeSend)
        }catch(e:IOException){
            if(reused&&payload==null&&beforeSend==null&&enabled()){
                closeAdb()
                shellExchange(command,port,false,timeout,null)
            }else throw e
        }
        synchronized(connectionStateLock){
            check(enabled()&&adbSocket?.isClosed==false){"ADB 已关闭"}
            ready=true
        }
        lastAdbUse=SystemClock.elapsedRealtime()
        output
    }
    private fun shellExchange(command:String,port:Int,authorize:Boolean,timeout:Int,payload:File?,beforeSend:(()->Unit)?=null,job:Attempt?=null,totalTimeoutMs:Int?=null):String {
        val budget=totalTimeoutMs?:if(payload!=null||job!=null||beforeSend!=null)timeout else 30000
        val deadline=SystemClock.elapsedRealtime()+budget
        try{
            ensureAdb(port,authorize,deadline,timeout,job)
            val socket=adbSocket!!;val input=adbInput!!;val output=adbOutput!!
            val localId=adbLocalId++
            if(adbLocalId>0x3fffffff)adbLocalId=1
            fun readPacket():AdbWire.Packet{
                val remaining=deadline-SystemClock.elapsedRealtime()
                if(remaining<=0)throw SocketTimeoutException("ADB 命令总超时")
                socket.soTimeout=minOf(remaining,if(authorize)30000L else timeout.toLong()).coerceAtLeast(1000).toInt()
                return AdbWire.read(input)
            }
            beforeSend?.invoke()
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
    internal fun connectLocal(port:Int,timeout:Int,localOnly:Boolean=false,track:((Socket)->Unit)?=null):Socket {
        fun open(address:String):Socket {
            val socket=Socket()
            try {
                track?.invoke(socket)
                socket.connect(InetSocketAddress(address,port),timeout)
                return socket
            } catch (error:Exception) {
                runCatching{socket.close()}
                throw error
            }
        }
        return try { open("127.0.0.1") } catch (error:ConnectException) {
            if(localOnly)throw error
            val local=com.tvbridge.app.cast.Net.lanIpv4() ?: throw error
            if(local=="127.0.0.1")throw error
            open(local)
        }
    }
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
