package com.tvbridge.app

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

class ApkInstaller private constructor(private var activity:Activity){
    private var pendingName:String?=null
    private var awaitingPermission=false
    private var permissionLaunchedAt=0L
    private var pendingInstallName:String?=null
    private var pendingInstallAt=0L
    private var stagedInstall:File?=null
    private var installReceiver:BroadcastReceiver?=null
    private var sessionFallbackTried=false
    private var homeInFront=false
    private var installerLeftHome=false
    private var openingInstaller=false
    private var confirmationCheck:Runnable?=null
    private var sessionId=-1
    @Volatile private var writingSession=false
    @Volatile private var destroyed=false
    private val abandonedSessions=mutableSetOf<Int>()
    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    private var awaitId=-1
    private var awaitConfirmation=false
    private var awaitShowConfirmation:Intent?=null
    private var awaitHomeLeft=false
    private var awaitTimedOut=false
    private var awaitCheck:Runnable?=null
    private var beforePkg:String?=null
    private var beforeVersionCode=-1L
    private var beforeUpdateTime=0L
    private var beforeExisted=false
    private var returnedAt=0L
    private var packageReceiver:BroadcastReceiver?=null
    private var verdictCheck:Runnable?=null

    private fun answerTimeout()=if(android.os.Build.VERSION.SDK_INT>=31)SILENT_INSTALL_TIMEOUT_MS else ANSWER_TIMEOUT_MS
    companion object{
        const val REQUEST_PERMISSION=11
        const val INSTALL_STATUS_ACTION="com.tvbridge.app.INSTALL_STATUS"
        const val ANSWER_TIMEOUT_MS=8_000L
        const val SILENT_INSTALL_TIMEOUT_MS=120_000L
        const val CONFIRM_TIMEOUT_MS=4_000L
        const val ANSWER_AFTER_RETURN_MS=1_500L
        const val VERDICT_GRACE_MS=15_000L
        @Volatile private var shared:ApkInstaller?=null
        fun attached(caller: Activity) = shared?.takeIf { it.activity === caller }
        fun of(activity:Activity):ApkInstaller{
            val current=shared
            if(current!=null){
                current.activity=activity
                current.destroyed=false
                return current
            }
            return ApkInstaller(activity).also{shared=it}
        }
        internal fun installChanged(beforeExisted:Boolean,beforeVersion:Long,beforeUpdate:Long,nowVersion:Long?,nowUpdate:Long):Boolean=
            nowVersion!=null&&(!beforeExisted||nowVersion!=beforeVersion||nowUpdate>beforeUpdate)
    }
    val allowed get()=if(android.os.Build.VERSION.SDK_INT>=26)activity.packageManager.canRequestPackageInstalls()else android.provider.Settings.Secure.getInt(activity.contentResolver,android.provider.Settings.Secure.INSTALL_NON_MARKET_APPS,0)==1
    private val useInstallSession get()=android.os.Build.VERSION.SDK_INT>=28
    fun request(file:File){
        if(sessionId>=0||openingInstaller)reconcileInstallState()
        if(sessionId>=0||openingInstaller){message("安装正在进行，请先完成或取消安装");return}
        if(!valid(file)){message("文件已不存在或不是 APK");return}
        if(allowed){if(!installViaSession(file))launch(file);return}
        openPermissionSettings(file)
    }
    private fun reconcileInstallState(){
        if(writingSession)return
        if(!homeInFront)return
        if(awaitId>=0&&awaitId==sessionId&&awaitHomeLeft)return
        val age=android.os.SystemClock.uptimeMillis()-pendingInstallAt
        if(sessionId>=0&&android.os.Build.VERSION.SDK_INT>=21){
            val live=try{activity.packageManager.packageInstaller.allSessions.any{it.sessionId==sessionId}}catch(_:Exception){true}
            if(!live||age>=60000)resetStaleInstall()
            return
        }
        if(openingInstaller&&age>=10000)resetStaleInstall()
    }
    private fun resetStaleInstall(){
        val id=sessionId
        sessionId=-1;openingInstaller=false
        stopAwait()
        confirmationCheck?.let{main.removeCallbacks(it)};confirmationCheck=null
        if(id>=0){
            abandonedSessions.add(id)
            if(android.os.Build.VERSION.SDK_INT>=21)try{activity.packageManager.packageInstaller.abandonSession(id)}catch(_:Exception){}
        }
        clearPendingInstall()
        InstallHandoff.finish(activity)
    }
    @Suppress("DEPRECATION")
    private fun versionCodeOf(info:android.content.pm.PackageInfo):Long=
        if(android.os.Build.VERSION.SDK_INT>=28)info.longVersionCode else info.versionCode.toLong()
    private fun recordBefore(file:File){
        val archive=try{activity.packageManager.getPackageArchiveInfo(file.absolutePath,0)}catch(_:Exception){null}
        beforePkg=archive?.packageName
        val installed=beforePkg?.let{try{activity.packageManager.getPackageInfo(it,0)}catch(_:Exception){null}}
        beforeExisted=installed!=null
        beforeVersionCode=installed?.let{versionCodeOf(it)}?:-1L
        beforeUpdateTime=installed?.lastUpdateTime?:0L
        returnedAt=0L
    }
    private fun clearPendingInstall(){
        pendingInstallName=null
        beforePkg=null
        returnedAt=0L
        verdictCheck?.let{main.removeCallbacks(it)}
        verdictCheck=null
        packageReceiver?.let{try{activity.applicationContext.unregisterReceiver(it)}catch(_:Exception){}}
        packageReceiver=null
    }
    private fun ensurePackageReceiver(){
        if(packageReceiver!=null)return
        val receiver=object:BroadcastReceiver(){
            override fun onReceive(context:Context,intent:Intent){
                if(intent.data?.schemeSpecificPart!=beforePkg)return
                main.post{checkInstallStatus()}
            }
        }
        val filter=IntentFilter().apply{
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        Receivers.register(activity.applicationContext,receiver,filter,androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        packageReceiver=receiver
    }
    private fun clearStaged(){stagedInstall?.let{runCatching{it.delete()}};stagedInstall=null}
    fun openPermissionSettings(file:File?=null){
        pendingName=file?.takeIf{valid(it)}?.name;awaitingPermission=true;permissionLaunchedAt=android.os.SystemClock.uptimeMillis()
        InstallHandoff.begin(activity)
        val own=Uri.parse("package:${activity.packageName}")
        for(intent in (if(android.os.Build.VERSION.SDK_INT>=26)listOf(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,own),Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES))else emptyList())+listOf(Intent(Settings.ACTION_SECURITY_SETTINGS),Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,own))){
            try{activity.startActivityForResult(intent,REQUEST_PERMISSION);return}catch(_:ActivityNotFoundException){}catch(_:SecurityException){}
        }
        awaitingPermission=false;pendingName=null;InstallHandoff.finish(activity);message("系统没有可用的安装授权页面")
    }
    fun onResult(request:Int):Boolean{
        if(request!=REQUEST_PERMISSION)return false
        if(awaitingPermission)main.post{resumePermission()}
        return true
    }
    fun onResume(){
        homeInFront=true
        if(installerLeftHome||(!openingInstaller&&sessionId<0&&pendingInstallName==null&&!awaitingPermission)){
            InstallHandoff.finish(activity);openingInstaller=false;installerLeftHome=false
            if(pendingInstallName!=null&&returnedAt==0L)returnedAt=android.os.SystemClock.uptimeMillis()
        }
        if(awaitId>=0&&awaitId==sessionId){
            val parked=awaitShowConfirmation
            when{
                parked!=null->{awaitShowConfirmation=null;openConfirmation(parked)}
                awaitConfirmation&&awaitHomeLeft->{
                    if(returnedAt==0L)returnedAt=android.os.SystemClock.uptimeMillis()
                    openingInstaller=false
                    scheduleReturnCheck()
                }
                awaitTimedOut->runAwaitCheck()
            }
        }
        if(!awaitingPermission)return
        if(android.os.SystemClock.uptimeMillis()-permissionLaunchedAt<1000)return
        main.postDelayed({resumePermission()},500)
    }
    fun onPause(){
        homeInFront=false
        if(openingInstaller){installerLeftHome=true;InstallHandoff.opened(activity)}
        if(awaitConfirmation&&awaitId==sessionId)awaitHomeLeft=true
    }
    private fun openConfirmation(confirmation:Intent){
        val started=try{
            openingInstaller=true;installerLeftHome=false;pendingInstallAt=android.os.SystemClock.uptimeMillis();InstallHandoff.begin(activity)
            activity.startActivity(confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));true
        }catch(_:RuntimeException){false}
        if(started)awaitSession(sessionId,CONFIRM_TIMEOUT_MS,confirmation=true)else giveUpSession()
    }
    private fun resumePermission(){
        if(!awaitingPermission)return
        awaitingPermission=false;val name=pendingName;pendingName=null;InstallHandoff.finish(activity)
        if(name==null)return
        if(!allowed){
            message("尚未允许安装应用");return
        }
        val file=File(activity.filesDir,"received/$name")
        if(!valid(file)){message("APK 文件已不存在");return}
        if(!installViaSession(file))launch(file)
    }
    fun save(state:Bundle){
        state.putString("install.pending",pendingName);state.putBoolean("install.awaiting",awaitingPermission)
        state.putString("install.sessionName",pendingInstallName);state.putInt("install.sessionId",sessionId);state.putLong("install.sessionAt",pendingInstallAt)
        state.putBoolean("install.confirming",awaitConfirmation)
        state.putParcelable("install.confirmIntent",awaitShowConfirmation)
        state.putBoolean("install.left",awaitHomeLeft)
        state.putLong("install.returnedAt",returnedAt)
        state.putString("install.beforePkg",beforePkg);state.putLong("install.beforeVersion",beforeVersionCode)
        state.putLong("install.beforeUpdate",beforeUpdateTime);state.putBoolean("install.beforeExisted",beforeExisted)
    }
    fun restore(state:Bundle?){
        if(state==null)return
        if(pendingInstallName!=null||sessionId>=0||awaitingPermission)return
        pendingName=state.getString("install.pending")?.takeIf{it==File(it).name};awaitingPermission=state.getBoolean("install.awaiting",false)
        pendingInstallName=state.getString("install.sessionName")?.takeIf{it==File(it).name}
        pendingInstallAt=state.getLong("install.sessionAt",0)
        beforePkg=state.getString("install.beforePkg")
        beforeVersionCode=state.getLong("install.beforeVersion",-1L)
        beforeUpdateTime=state.getLong("install.beforeUpdate",0L)
        beforeExisted=state.getBoolean("install.beforeExisted",false)
        if(pendingInstallName!=null)ensurePackageReceiver()
        val restoredId=state.getInt("install.sessionId",-1)
        if(restoredId>=0&&pendingInstallName!=null&&android.os.Build.VERSION.SDK_INT>=21){
            sessionId=restoredId
            ensureInstallReceiver()
            val confirming=state.getBoolean("install.confirming")
            val parked=state.getParcelable<Intent>("install.confirmIntent")
            awaitSession(restoredId,if(confirming)CONFIRM_TIMEOUT_MS else answerTimeout(),confirming,parked)
            awaitHomeLeft=state.getBoolean("install.left")
            returnedAt=state.getLong("install.returnedAt").coerceIn(0L,android.os.SystemClock.uptimeMillis())
        }
    }
    private fun valid(file:File)=try{file.isFile&&file.extension.equals("apk",true)&&file.canonicalFile.parentFile==File(activity.filesDir,"received").canonicalFile}catch(_:Exception){false}
    private fun launch(file:File){
        if(android.os.Build.VERSION.SDK_INT<24){
            openingInstaller=true;writingSession=true;pendingInstallAt=android.os.SystemClock.uptimeMillis()
            val app=activity.applicationContext
            AppThreads.onIo(onRejected={writingSession=false;openingInstaller=false;message("任务繁忙，请稍后重试安装")}){
                val staged=runCatching{
                    val directory=app.getExternalFilesDir(null)?.takeIf{it.isDirectory||it.mkdirs()}
                        ?:error("External storage unavailable")
                    val created=File.createTempFile("one-install-",".apk",directory)
                    try{
                        file.inputStream().use{input->created.outputStream().use{output->input.copyTo(output);output.flush()}}
                        check(created.length()==file.length()){"Staged copy incomplete"}
                        created
                    }catch(e:Exception){created.delete();throw e}
                }.getOrNull()
                main.post{
                    writingSession=false
                    if(destroyed){staged?.delete();return@post}
                    openingInstaller=false
                    if(staged!=null){
                        stagedInstall?.takeIf{it!=staged}?.delete()
                        stagedInstall=staged
                        launchUri(file,Uri.fromFile(staged))
                    }else message("无法暂存安装包到外部存储，安装未开始，请检查存储后重试")
                }
            }
            return
        }
        try{launchUri(file,FileProvider.getUriForFile(activity,"${activity.packageName}.files",file))}
        catch(_:Exception){message("无法读取安装文件")}
    }
    private fun launchUri(file:File,uri:Uri){
        try{
            val intent=Intent(Intent.ACTION_VIEW).setDataAndType(uri,"application/vnd.android.package-archive")
                .apply{clipData=ClipData.newRawUri("APK",uri)}.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            val handler=activity.packageManager.resolveActivity(intent,android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            if(android.os.Build.VERSION.SDK_INT>=21&&handler?.activityInfo?.name?.endsWith(".DBInstallStart")==true){
                confirmCompatibleInstall(file)
            }else {
                recordBefore(file)
                pendingInstallName=file.name;pendingInstallAt=android.os.SystemClock.uptimeMillis()
                ensurePackageReceiver()
                openingInstaller=true;installerLeftHome=false;InstallHandoff.begin(activity);activity.startActivity(intent)
                checkConfirmationOpened()
            }
        }catch(_:Exception){openingInstaller=false;clearPendingInstall();InstallHandoff.finish(activity);message("无法打开系统安装器")}
    }
    private fun checkConfirmationOpened(){
        confirmationCheck?.let{main.removeCallbacks(it)};confirmationCheck=null
        val check=object:Runnable{
            override fun run(){
                if(!openingInstaller||installerLeftHome)return
                if(!homeInFront){
                    if(android.os.SystemClock.uptimeMillis()-pendingInstallAt>=900_000L){
                        openingInstaller=false;clearPendingInstall();InstallHandoff.finish(activity);return
                    }
                    InstallHandoff.opened(activity)
                    main.postDelayed(this,2000);return
                }
                openingInstaller=false;clearPendingInstall();InstallHandoff.finish(activity)
                message("系统安装确认页未打开，请重试")
            }
        }
        confirmationCheck=check
        main.postDelayed(check,10000)
    }
    private fun giveUpSession(){
        val id=sessionId;if(id<0)return
        stopAwait()
        sessionId=-1;openingInstaller=false;abandonedSessions.add(id)
        if(android.os.Build.VERSION.SDK_INT>=21)try{activity.packageManager.packageInstaller.abandonSession(id)}catch(_:Exception){}
        val file=pendingInstallName?.let{File(activity.filesDir,"received/$it")}
        if(file!=null&&valid(file)&&!sessionFallbackTried){sessionFallbackTried=true;launch(file)}else{clearPendingInstall();InstallHandoff.finish(activity);message("无法打开系统安装器")}
    }
    private fun awaitSession(id:Int,timeoutMs:Long,confirmation:Boolean=false,showConfirmation:Intent?=null){
        stopAwait()
        if(id<0)return
        awaitId=id;awaitConfirmation=confirmation;awaitShowConfirmation=showConfirmation
        if(showConfirmation==null){
            val check=Runnable{runAwaitCheck()}
            awaitCheck=check
            main.postDelayed(check,timeoutMs)
        }
    }
    private fun scheduleReturnCheck(){
        awaitCheck?.let{main.removeCallbacks(it)}
        val id=awaitId
        val task=Runnable{
            if(id<0 || id!=sessionId || id!=awaitId || !awaitHomeLeft || !awaitConfirmation)return@Runnable
            val now=android.os.SystemClock.uptimeMillis()
            val elapsed=now-returnedAt
            val installed=beforePkg?.let{packageChanged(it)}==true
            val live=android.os.Build.VERSION.SDK_INT>=21 && runCatching{
                activity.packageManager.packageInstaller.getSessionInfo(id)!=null
            }.getOrDefault(true)
            if(!installed && elapsed < (if(live)SILENT_INSTALL_TIMEOUT_MS else VERDICT_GRACE_MS)){
                scheduleReturnCheck()
                return@Runnable
            }
            // No second launch after an actual confirmation page. A late result may still arrive.
            stopAwait()
            sessionId=-1
            openingInstaller=false
            InstallHandoff.finish(activity)
            clearStaged()
            clearPendingInstall()
            message(when{
                installed->"安装完成"
                live->"未收到安装结果，请在系统应用列表中确认"
                else->"安装未完成，可能已取消"
            })
        }
        awaitCheck=task
        main.postDelayed(task,ANSWER_AFTER_RETURN_MS)
    }
    private fun packageChanged(pkg:String):Boolean {
        val installed=try{activity.packageManager.getPackageInfo(pkg,0)}catch(_:Exception){null}
        return installChanged(beforeExisted,beforeVersionCode,beforeUpdateTime,installed?.let{versionCodeOf(it)},installed?.lastUpdateTime?:0L)
    }
    private fun runAwaitCheck(){
        if(awaitId<0||awaitId!=sessionId)return
        if(awaitConfirmation&&awaitHomeLeft)return
        awaitTimedOut=true
        if(homeInFront)giveUpSession()
    }
    private fun stopAwait(){
        awaitCheck?.let{main.removeCallbacks(it)};awaitCheck=null
        awaitId=-1;awaitConfirmation=false;awaitShowConfirmation=null;awaitHomeLeft=false;awaitTimedOut=false
    }
    private fun ensureInstallReceiver(){
        if(installReceiver!=null)return
        val receiver=object:BroadcastReceiver(){
            override fun onReceive(context:Context,intent:Intent){
                if (android.os.Build.VERSION.SDK_INT < 21) return
                val returnedId=intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_SESSION_ID,-1)
                if(sessionId<0||returnedId!=sessionId||returnedId in abandonedSessions)return
                writingSession=false
                stopAwait()
                val status=intent.getIntExtra(android.content.pm.PackageInstaller.EXTRA_STATUS,android.content.pm.PackageInstaller.STATUS_FAILURE)
                val msg=intent.getStringExtra(android.content.pm.PackageInstaller.EXTRA_STATUS_MESSAGE)
                if(status==android.content.pm.PackageInstaller.STATUS_PENDING_USER_ACTION){
                    val confirmation=intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if(confirmation==null){giveUpSession();return}
                    if(homeInFront)openConfirmation(confirmation)
                    else awaitSession(sessionId,CONFIRM_TIMEOUT_MS,confirmation=true,showConfirmation=confirmation)
                    return
                }
                sessionId=-1;openingInstaller=false
                InstallHandoff.finish(activity)
                if(status==android.content.pm.PackageInstaller.STATUS_SUCCESS){clearPendingInstall();clearStaged();message("安装完成");return}
                if(status==android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED){clearPendingInstall();clearStaged();message("安装已取消");return}
                val name=pendingInstallName
                val file=name?.let{File(activity.filesDir,"received/$it")}
                if(file!=null&&valid(file)&&!sessionFallbackTried){sessionFallbackTried=true;message("会话安装失败，转系统安装器"+if(!msg.isNullOrBlank())"：$msg" else "");launch(file);return}
                clearPendingInstall();clearStaged()
                message("安装失败"+if(!msg.isNullOrBlank())"：$msg" else "")
            }
        }
        Receivers.register(activity.applicationContext,receiver,IntentFilter(INSTALL_STATUS_ACTION),
            "com.tvbridge.app.permission.GECKO_PLUGIN",null,androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        installReceiver=receiver
    }

    private fun installViaSession(file:File):Boolean{
        if(!useInstallSession)return false
        return try{
            ensureInstallReceiver()
            sessionFallbackTried=false
            val installer=activity.packageManager.packageInstaller
            val params=android.content.pm.PackageInstaller.SessionParams(android.content.pm.PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            if(android.os.Build.VERSION.SDK_INT>=31)params.setRequireUserAction(android.content.pm.PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
            val sessionId=installer.createSession(params)
            this.sessionId=sessionId
            recordBefore(file)
            pendingInstallName=file.name;pendingInstallAt=android.os.SystemClock.uptimeMillis()
            ensurePackageReceiver()
            InstallHandoff.begin(activity)
            writingSession=true
            message("正在准备安装")
            AppThreads.onIo(onRejected={writingSession=false;resetStaleInstall();message("任务繁忙，请稍后重试安装")}){
              try{
                installer.openSession(sessionId).use{session->
                session.openWrite("apk",0,file.length()).use{out->
                    file.inputStream().use{input->input.copyTo(out)}
                    session.fsync(out)
                }
                if(destroyed){installer.abandonSession(sessionId);return@onIo}
                val flags=android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                    (if(android.os.Build.VERSION.SDK_INT>=31)android.app.PendingIntent.FLAG_MUTABLE else 0) or
                    (if(android.os.Build.VERSION.SDK_INT>=34)android.app.PendingIntent.FLAG_ALLOW_UNSAFE_IMPLICIT_INTENT else 0)
                val sender=android.app.PendingIntent.getBroadcast(activity,sessionId,Intent(INSTALL_STATUS_ACTION).setPackage(activity.packageName),flags)
                session.commit(sender.intentSender)
                }
                main.post{
                    if(!destroyed && this.sessionId==sessionId && writingSession){
                        writingSession=false
                        awaitSession(sessionId,answerTimeout())
                    }
                }
              }catch(e:Exception){
                runCatching{installer.abandonSession(sessionId)}
                main.post{writingSession=false;if(!destroyed&&this.sessionId==sessionId){resetStaleInstall();message("准备安装失败，请重试")}}
              }finally{if(destroyed)writingSession=false}
            }
            true
        }catch(_:Exception){resetStaleInstall();false}
    }
    fun checkInstallStatus(){
        val name=pendingInstallName?:return
        if(openingInstaller||sessionId>=0)return
        if(android.os.SystemClock.uptimeMillis()-pendingInstallAt<1000)return
        val file=File(activity.filesDir,"received/$name")
        val pkg=beforePkg?:try{activity.packageManager.getPackageArchiveInfo(file.absolutePath,0)?.packageName}catch(_:Exception){null}
        if(pkg==null){
            clearPendingInstall()
            message("无法读取安装包信息，安装未完成")
            return
        }
        if(packageChanged(pkg)){
            clearStaged();clearPendingInstall();message("安装完成");return
        }
        if(returnedAt==0L)returnedAt=android.os.SystemClock.uptimeMillis()
        if(android.os.SystemClock.uptimeMillis()-returnedAt<VERDICT_GRACE_MS){
            if(verdictCheck==null){
                val check=Runnable{verdictCheck=null;checkInstallStatus()}
                verdictCheck=check
                main.postDelayed(check,2000)
            }
            return
        }
        clearStaged();clearPendingInstall()
        message("安装未完成，可能已取消")
    }
    fun destroy(){
        if(shared!==this)return
        if(sessionId>=0||openingInstaller||writingSession)return
        shared=null
        destroyed=true
        main.removeCallbacksAndMessages(null)
        verdictCheck=null
        confirmationCheck=null
        awaitCheck=null
        installReceiver?.let{try{activity.applicationContext.unregisterReceiver(it)}catch(_:Exception){}}
        installReceiver=null
        packageReceiver?.let{try{activity.applicationContext.unregisterReceiver(it)}catch(_:Exception){}}
        packageReceiver=null
    }
    private fun confirmCompatibleInstall(file:File){
        if(!Hub.adb.enabled()){message("此电视安装器异常，请先在遥控设置中连接系统遥控，再重试安装");return}
        NativeUi.show(AlertDialog.Builder(activity).setTitle("兼容安装").setMessage("通过已授权的系统调试安装 ${file.name}？")
            .setPositiveButton("安装"){_,_->
                message("正在安装")
                val selfUpdate = runCatching {
                    activity.packageManager.getPackageArchiveInfo(file.absolutePath,0)?.packageName == activity.packageName
                }.getOrDefault(false)
                if(selfUpdate)InstallHandoff.begin(activity)
                AppThreads.onIo(onRejected={
                    if(selfUpdate)InstallHandoff.finish(activity)
                    message("任务繁忙，请稍后重试")
                }){
                    val result=(Hub.adb.ready||Hub.adb.connect(Hub.adb.port()))&&Hub.adb.installApk(file)
                    activity.runOnUiThread{
                        if(selfUpdate&&!result)InstallHandoff.finish(activity)
                        if(!destroyed)message(if(result)"安装完成"else "安装失败，请检查 APK 签名、版本和系统遥控连接")
                    }
                }
            }.setNegativeButton("取消",null))
    }
    private fun message(text:String){if(!activity.isDestroyed)NativeUi.notice(activity,text)}
}
