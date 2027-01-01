package com.tvbridge.app

import android.accessibilityservice.AccessibilityService
import android.app.*
import android.content.*
import android.database.ContentObserver
import android.os.*
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

object DesktopTakeover {
    internal const val RESTORE_HOME="restore_home"
    internal const val RESTORE_TARGET="restore_target"
    private val recovery = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private var recoveryPending = false
    private var lastRebind = -60000L
    private var lastRescan = -60000L
    @Volatile private var rebinding = false
    private val handoverRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private var enabledObserver: ContentObserver? = null
    private var lastWatchWrite = -60000L
    @Volatile private var homesCache:Set<ComponentName>?=null
    @Volatile private var homesCacheAt=0L
    @Volatile private var homesGeneration=0L
    private val refreshingHomes=java.util.concurrent.atomic.AtomicBoolean()
    @Volatile private var defaultHomeCache:ComponentName?=null
    @Volatile private var defaultHomeCacheAt=0L
    @Volatile private var defaultHomeCached=false

    fun watchEnabledList(context: Context) {
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.WRITE_SECURE_SETTINGS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        val app = context.applicationContext
        val recheck = Runnable {
            AppThreads.onState {
                if (!wanted(app)) {
                    val toUnregister = synchronized(stateLock) {
                        val current = enabledObserver
                        enabledObserver = null
                        current
                    }
                    toUnregister?.let { runCatching { app.contentResolver.unregisterContentObserver(it) } }
                } else {
                    DeviceProfile.invalidate(app)
                    val shouldWrite = synchronized(stateLock) {
                        !rebinding && !standbyOut && !enabled(app) &&
                            SystemClock.elapsedRealtime() - lastWatchWrite >= 60000
                    }
                    if (shouldWrite && ensureGuard(app)) {
                        synchronized(stateLock) { lastWatchWrite = SystemClock.elapsedRealtime() }
                    }
                }
            }
        }
        val obs = object : ContentObserver(recovery) {
            override fun onChange(selfChange: Boolean) {
                recovery.removeCallbacks(recheck)
                recovery.postDelayed(recheck, 1500)
            }
        }
        synchronized(stateLock) {
            if (enabledObserver != null) return
            val registered = runCatching {
                app.contentResolver.registerContentObserver(Settings.Secure.getUriFor("enabled_notification_listeners"), false, obs)
                app.contentResolver.registerContentObserver(Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, obs)
            }.isSuccess
            if (!registered) {
                runCatching { app.contentResolver.unregisterContentObserver(obs) }
                return
            }
            enabledObserver = obs
        }
    }
    private fun rescanIfMissing(context:Context){
        if(Build.VERSION.SDK_INT>22||!enabled(context)||SystemClock.elapsedRealtime()-lastRescan<60000)return
        val me=ComponentName(context,DesktopGuardService::class.java)
        val installed=runCatching{(context.getSystemService(Context.ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager).installedAccessibilityServiceList.any{info->info.resolveInfo?.serviceInfo?.let{ComponentName(it.packageName,it.name)==me}==true}}.getOrNull()?:return
        if(installed)return
        val pm=context.packageManager;val marker=ComponentName(context,BootReceiver::class.java)
        val before=pm.getComponentEnabledSetting(marker)
        runCatching{
            pm.setComponentEnabledSetting(marker,android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,android.content.pm.PackageManager.DONT_KILL_APP)
            lastRescan=SystemClock.elapsedRealtime()
            recovery.postDelayed({runCatching{pm.setComponentEnabledSetting(marker,before,android.content.pm.PackageManager.DONT_KILL_APP)}},1500)
        }
    }
    private var revivalNoted=false
    @Volatile private var standbyWatch:BroadcastReceiver?=null
    @Volatile private var standbyOut=false
    private var shutdownRecheck=false
    private val bootId:String? by lazy{runCatching{java.io.File("/proc/sys/kernel/random/boot_id").readText().trim().takeIf{it.isNotEmpty()}}.getOrNull()}
    private fun noteShutdown(context:Context){
        if(!unlocked(context))return
        runCatching{prefs(context).edit().putLong("shutdown_announced_at",SystemClock.elapsedRealtime()).putString("shutdown_announced_boot_id",bootId).commit()}
    }
    private fun clearShutdown(context:Context){
        if(!unlocked(context))return
        if(prefs(context).contains("shutdown_announced_at"))prefs(context).edit().remove("shutdown_announced_at").remove("shutdown_announced_boot_id").apply()
    }
    private fun shuttingDown(context:Context):Boolean{
        if(!unlocked(context))return false
        val p=prefs(context)
        val at=p.getLong("shutdown_announced_at",0L)
        if(at==0L)return false
        if(p.getString("shutdown_announced_boot_id",null)!=bootId)return false
        return SystemClock.elapsedRealtime()-at in 0 until 120000L
    }
    fun noteRevival(context:Context){
        if(!wanted(context)||revivalNoted||SystemClock.elapsedRealtime()<120000)return
        val power=context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if(!(if(Build.VERSION.SDK_INT>=21)power.isInteractive else power.isScreenOn))return
        val updated=runCatching{context.packageManager.getPackageInfo(context.packageName,0).lastUpdateTime}.getOrDefault(0)
        if(System.currentTimeMillis()-updated in 0..120000)return
        revivalNoted=true;val now=System.currentTimeMillis()
        prefs(context).edit().putString("guard_revivals",(revivals(context)+now).joinToString(",")).apply()
    }
    private fun revivals(context:Context):List<Long>{
        val now=System.currentTimeMillis();val boot=now-SystemClock.elapsedRealtime()
        return prefs(context).getString("guard_revivals","").orEmpty().split(',').mapNotNull{it.toLongOrNull()}.filter{it>=boot&&now-it in 0..600000}
    }
    fun revivedOften(context:Context)=unlocked(context)&&revivals(context).size>=3
    private fun removeGuard(context:Context){
        val resolver=context.contentResolver;val me=ComponentName(context,DesktopGuardService::class.java)
        if(androidx.core.content.ContextCompat.checkSelfPermission(context,android.Manifest.permission.WRITE_SECURE_SETTINGS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return
        runCatching{val others=Settings.Secure.getString(resolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().split(':').filter{it.isNotBlank()&&ComponentName.unflattenFromString(it)!=me};Settings.Secure.putString(resolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,others.joinToString(":"))}
    }
    fun stepOutForShutdown(service:AccessibilityService){
        if(!wanted(service)||!DesktopPolicy.dangbeiStandbyDisable())return
        noteShutdown(service)
        if(androidx.core.content.ContextCompat.checkSelfPermission(service,android.Manifest.permission.WRITE_SECURE_SETTINGS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return
        waitForStandbyWake(service)
        if(Build.VERSION.SDK_INT>=24&&runCatching{service.disableSelf()}.isSuccess)return
        removeGuard(service)
    }
    fun suspendForStandby(context:Context){
        if(!wanted(context)||!DesktopPolicy.standbyNeedsUnbind())return
        waitForStandbyWake(context)
        removeGuard(context)
    }
    private fun waitForStandbyWake(context:Context){
        val app=context.applicationContext
        synchronized(stateLock) {
            standbyOut=true
            if (standbyWatch != null) return
            val watch=object:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){
                if(i.action!=Intent.ACTION_SCREEN_ON)return
                resumeAfterStandby(app)
                recover(app)
            }}
            Receivers.register(app,watch,IntentFilter(Intent.ACTION_SCREEN_ON),androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            standbyWatch=watch
        }
    }
    fun resumeAfterStandby(context:Context){
        clearShutdown(context)
        val watch=synchronized(stateLock) {
            standbyOut=false
            standbyWatch.also { standbyWatch=null }
        }
        if(watch!=null)runCatching{context.applicationContext.unregisterReceiver(watch)}
    }
    private var unlockWatch:BroadcastReceiver?=null
    private var unlockPoll:Runnable?=null
    fun unlocked(context:Context):Boolean {
        if(Build.VERSION.SDK_INT<24)return true
        return runCatching{
            if((context.getSystemService(Context.USER_SERVICE) as? UserManager)?.isUserUnlocked!=true)return false
            context.getSharedPreferences("startup",Context.MODE_PRIVATE)
            true
        }.getOrDefault(false)
    }
    fun afterUnlock(context:Context){
        if (Looper.myLooper() != Looper.getMainLooper()) {
            val app = context.applicationContext
            recovery.post { afterUnlock(app) }
            return
        }
        if(unlocked(context)){recover(context);return}
        if(unlockWatch!=null)return
        val app=context.applicationContext
        fun done(){
            unlockWatch?.let{runCatching{app.unregisterReceiver(it)}};unlockWatch=null
            unlockPoll?.let{recovery.removeCallbacks(it)};unlockPoll=null
            recover(app)
        }
        val receiver=object:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){
            if(i.action!=Intent.ACTION_USER_UNLOCKED||!unlocked(app))return
            done()
        }}
        Receivers.register(app,receiver,IntentFilter(Intent.ACTION_USER_UNLOCKED),androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
        unlockWatch=receiver
        val poll=object:Runnable{override fun run(){
            if(unlocked(app))done() else if(unlockWatch!=null)recovery.postDelayed(this,2000)
        }}
        unlockPoll=poll
        recovery.postDelayed(poll,2000)
    }
    private fun reopenAdb(context:Context){
        if(androidx.core.content.ContextCompat.checkSelfPermission(context,android.Manifest.permission.WRITE_SECURE_SETTINGS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return
        runCatching{
            val resolver=context.contentResolver
            if(Settings.Global.getInt(resolver,Settings.Global.ADB_ENABLED,0)!=1)Settings.Global.putInt(resolver,Settings.Global.ADB_ENABLED,1)
        }
    }
    fun recover(context: Context) {
        val app = context.applicationContext
        DeviceProfile.warm(app)
        if (!unlocked(app)) { afterUnlock(app); return }
        advance(app)
        if (!wanted(app)) return
        if (standbyOut) return
        restoreHomeEntry(app)
        restoreDisabledComponent(app, ComponentName(app, BootReceiver::class.java))
        if (SystemClock.elapsedRealtime() < 180000) {
            for (delay in longArrayOf(5000L, 15000L)) {
                recovery.postDelayed({
                    if (wanted(app)) {
                        restoreHomeEntry(app)
                        restoreDisabledComponent(app, ComponentName(app, BootReceiver::class.java))
                    }
                }, delay)
            }
        }
        rescanIfMissing(app)
        watchEnabledList(app)
        ensureGuard(app)
        DesktopRecovery.ensure(app)
        val shouldSchedule = synchronized(stateLock) {
            if (DesktopGuardService.connected || recoveryPending) false
            else {
                recoveryPending = true
                true
            }
        }
        if (!shouldSchedule) return
        recovery.postDelayed({
            synchronized(stateLock) { recoveryPending = false }
            rebindIfStalled(app)
        }, 5000)
    }
    private fun reportUnboundGuard(context: Context) {
        recovery.postDelayed({
            if (wanted(context) && !standbyOut && screenReady(context) && !DesktopGuardService.connected) {
                val secure = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_SECURE_SETTINGS) == android.content.pm.PackageManager.PERMISSION_GRANTED
                CrashReporter.signal(context, CrashReporter.Signal.DESKTOP_GUARD_UNBOUND,
                    detail="accessibility=${accessibilityEnabled(context)} listed=${enabled(context)} bound=false secureWrite=$secure")
            }
        }, 8_000L)
    }

    internal fun rebindIfStalled(context: Context, unresponsive: Boolean = false) {
        if (!wanted(context) || standbyOut || (!unresponsive && DesktopGuardService.connected)) return
        val canWrite = androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_SECURE_SETTINGS) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val hippo = enabled(context) && hasJmgoHippo(context)
        if (!canWrite && !hippo) return
        val wasMissing=!enabled(context)
        val now = SystemClock.elapsedRealtime()
        synchronized(stateLock) {
            if (now - lastRebind < 60000) return
            lastRebind = now
            rebinding = true
        }
        if (hippo && askJmgoHippo(context, false)) {
            recovery.postDelayed({
                rebinding = false
                if (wanted(context) && !standbyOut) askJmgoHippo(context, true)
            }, 1500)
            return
        }
        if (!canWrite) { rebinding = false; return }
        val resolver = context.contentResolver
        val me = ComponentName(context, DesktopGuardService::class.java)
        fun others() = Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().split(':').filter { it.isNotBlank() && ComponentName.unflattenFromString(it) != me }
        runCatching {
            val reset = unresponsive && Build.VERSION.SDK_INT <= 23 && others().isEmpty()
            Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others().joinToString(":"))
            if (reset) Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            recovery.postDelayed({
                rebinding = false
                if (wanted(context) && !standbyOut) runCatching {
                    Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (others() + me.flattenToString()).joinToString(":"))
                }
                if ((reset||wasMissing||!accessibilityEnabled(context)) && Settings.Secure.getString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().isNotBlank()) {
                    runCatching { Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1) }
                }
            }, 1500)
        }.onFailure { rebinding = false }
    }

    private fun hasJmgoHippo(context: Context): Boolean = runCatching {
        val info = context.packageManager.getApplicationInfo("com.jmgo.hippo", 0)
        info.enabled && info.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
    }.getOrDefault(false)

    private fun askJmgoHippo(context: Context, enable: Boolean): Boolean = runCatching {
        val guard = ComponentName(context, DesktopGuardService::class.java)
        context.sendBroadcast(Intent("action.jmgo.request.accessibility.service").setPackage("com.jmgo.hippo")
            .putExtra("compontentNameStr", guard.flattenToString()).putExtra("enabled", enable))
    }.isSuccess
    const val ATTEMPT="com.tvbridge.app.BOOT_ATTEMPT"
    private const val REQUEST=7130
    private val delays=longArrayOf(4000,12000,25000)
    private fun prefs(context:Context)=context.getSharedPreferences("startup",0)
    fun wanted(context:Context)=unlocked(context)&&prefs(context).let{it.getBoolean("boot",true)&&it.getBoolean("desktop_guard",false)}
    @android.annotation.TargetApi(Build.VERSION_CODES.N)
    private fun lockedBootPrefs(context:Context)=context.createDeviceProtectedStorageContext().getSharedPreferences("desktop_direct_boot",0)
    fun syncLockedBootFallback(context:Context){
        if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.N&&DesktopPolicy.xgimiLockedBootFallback()&&unlocked(context)){
            lockedBootPrefs(context).edit().putBoolean("enabled",wanted(context)).apply()
        }
    }
    fun lockedBootFallbackEnabled(context:Context)=Build.VERSION.SDK_INT>=Build.VERSION_CODES.N&&DesktopPolicy.xgimiLockedBootFallback()&&lockedBootPrefs(context).getBoolean("enabled",false)
    fun claimLockedBootFallback(context:Context):Boolean {
        if(Build.VERSION.SDK_INT<Build.VERSION_CODES.N)return false
        val boot=Settings.Global.getInt(context.contentResolver,Settings.Global.BOOT_COUNT,-1)
        val state=lockedBootPrefs(context)
        if(boot>=0&&state.getInt("attempted_boot",-1)==boot)return false
        return boot<0||state.edit().putInt("attempted_boot",boot).commit()
    }
    private fun accessibilityEnabled(context:Context)=
        Settings.Secure.getInt(context.contentResolver,Settings.Secure.ACCESSIBILITY_ENABLED,0)==1

    fun enabled(context:Context):Boolean {
        val component=ComponentName(context,DesktopGuardService::class.java)
        return Settings.Secure.getString(context.contentResolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().split(':').any{ComponentName.unflattenFromString(it)==component}
    }
    internal fun guardListed(context:Context)=accessibilityEnabled(context)&&enabled(context)
    fun defaultHome(context:Context):ComponentName? {
        val now=SystemClock.elapsedRealtime()
        if(defaultHomeCached&&now-defaultHomeCacheAt<2000)return defaultHomeCache
        val found=runCatching{context.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.let{ComponentName(it.packageName,it.name)}}.getOrNull()
        defaultHomeCache=found;defaultHomeCacheAt=now;defaultHomeCached=true
        return found
    }
    private fun restoreHomeEntry(context:Context){
        val pm=context.packageManager;val entry=ComponentName(context,"com.tvbridge.app.DesktopActivity")
        runCatching{
            if(pm.getComponentEnabledSetting(entry)!=android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED){
                pm.setComponentEnabledSetting(entry,android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED,android.content.pm.PackageManager.DONT_KILL_APP)
            }
        }
    }
    private fun restoreDisabledComponent(context:Context,component:ComponentName){
        val pm=context.packageManager
        runCatching{
            val state=pm.getComponentEnabledSetting(component)
            if(state!=android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT&&state!=android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED){
                pm.setComponentEnabledSetting(component,android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,android.content.pm.PackageManager.DONT_KILL_APP)
            }
        }
    }
    fun screenReady(context:Context):Boolean=runCatching{
        val power=context.getSystemService(Context.POWER_SERVICE) as PowerManager
        if(Build.VERSION.SDK_INT>=21)power.isInteractive else power.isScreenOn
    }.getOrDefault(false)
    fun originalHome(context:Context):ComponentName? {
        val saved=prefs(context).getString("previous_home",null)?.let{ComponentName.unflattenFromString(it)}?.takeUnless{it.packageName=="android"||it.className.endsWith("FallbackHome")||it.className.endsWith("ResolverActivity")}
        if(saved!=null&&saved.packageName!=context.packageName&&runCatching{context.packageManager.getActivityInfo(saved,0).enabled}.getOrDefault(false))return saved
        val found=(context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),0)?:emptyList())
            .filter{it.activityInfo.packageName!=context.packageName&&it.activityInfo.enabled&&it.activityInfo.exported}
            .sortedByDescending{runCatching{context.packageManager.getApplicationInfo(it.activityInfo.packageName,0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM!=0}.getOrDefault(false)}
            .firstOrNull()?.activityInfo?.let{ComponentName(it.packageName,it.name)}
        return found?:DesktopPolicy.coocaaHome(context)
    }
    private fun homeEntry(context:Context,enable:Boolean){
        context.packageManager.setComponentEnabledSetting(ComponentName(context,"com.tvbridge.app.DesktopActivity"),if(enable)android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,android.content.pm.PackageManager.DONT_KILL_APP)
        invalidateHomeCaches()
    }
    fun returnsAfterStandby(context:Context)=true

    internal fun bootLaunchIntent(context:Context):Intent {
        val selected=defaultHome(context)?.takeIf{it.packageName==context.packageName}
        val intent=if(selected!=null)Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setComponent(selected)
            else Intent(context,MainActivity::class.java)
        return intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP).putExtra("from_boot",true)
    }

    private fun enableHomeEntry(activity:Activity){
        val previous=defaultHome(activity)?.takeIf{it.packageName!=activity.packageName&&it.packageName!="android"&&!it.className.endsWith("FallbackHome")}?:originalHome(activity)
        if(previous!=null){
            prefs(activity).edit().putString("previous_home",previous.flattenToString()).apply()
            LauncherApps.invalidateCatalog()
        }
        homeEntry(activity,true)
    }

    private const val FLOW="desktop_flow"
    private const val FLOW_TRIED="desktop_flow_tried"
    private const val FLOW_START="desktop_flow_start"
    private const val FLOW_TARGET="desktop_flow_target"
    private const val FLOW_WAITING="desktop_flow_waiting"
    private var flowDialog:java.lang.ref.WeakReference<AlertDialog>?=null
    private var bindWaits=0
    private var bindWaiting=false

    private fun flowKind(context:Context)=when(prefs(context).getString(FLOW,null)){
        "setup"->TakeoverFlow.Kind.SETUP
        "restore"->TakeoverFlow.Kind.RESTORE
        else->null
    }
    private fun flowTried(context:Context)=prefs(context).getInt(FLOW_TRIED,0)
    internal fun selectingHome(context:Context)=unlocked(context)&&
        flowKind(context)==TakeoverFlow.Kind.SETUP&&flowTried(context) and TakeoverFlow.HOME!=0
    private fun markTried(context:Context,bit:Int){
        if(flowKind(context)!=null)
            prefs(context).edit().putInt(FLOW_TRIED,flowTried(context) or bit).commit()
    }
    private fun clearFlow(context:Context){
        prefs(context).edit().remove(FLOW).remove(FLOW_TRIED).remove(FLOW_START).remove(FLOW_TARGET).remove(FLOW_WAITING).commit()
        DesktopGuardService.policyChanged()
    }
    private fun startFlow(context:Context,kind:TakeoverFlow.Kind,target:ComponentName?=null){
        val edit=prefs(context).edit()
            .putString(FLOW,if(kind==TakeoverFlow.Kind.SETUP)"setup" else "restore")
            .putInt(FLOW_TRIED,0).putInt(FLOW_WAITING,0).putLong(FLOW_START,System.currentTimeMillis())
        if(target!=null)edit.putString(FLOW_TARGET,target.flattenToString()) else edit.remove(FLOW_TARGET)
        edit.commit()
    }
    private fun foreground():Activity?=Hub.activity?.takeIf{it.visible&&!it.isFinishing&&!it.isDestroyed}
    private fun notifyUi(){
        refreshStatus(flowDialog?.get()?.takeIf{it.isShowing})
        Hub.activity?.desktopConnectionChanged()
    }
    private fun noticeOrToast(context:Context,message:String){
        val activity=foreground()
        if(activity!=null)NativeUi.notice(activity,message)
        else android.widget.Toast.makeText(context,message,android.widget.Toast.LENGTH_LONG).show()
    }

    internal fun beginSetup(activity:Activity){
        val active=flowKind(activity)
        if(active!=null&&(active!=TakeoverFlow.Kind.SETUP||handoverRunning.get())){
            refreshStatus(flowDialog?.get());return
        }
        defaultHomeCached=false
        val status=TakeoverPolicy.status(activity)
        if(status.enabled){clearFlow(activity);NativeUi.notice(activity,"桌面守护已开启");return}
        enableHomeEntry(activity)
        Hub.prepare(activity)
        Hub.adb.clearAuthReport()
        prefs(activity).edit().putBoolean("boot",true).putBoolean("desktop_guard",true).commit()
        bindWaits=0
        startFlow(activity,TakeoverFlow.Kind.SETUP)
        DesktopGuardService.policyChanged()
        advance(activity)
    }

    internal fun beginRestore(activity:Activity){
        if(flowKind(activity)!=null){refreshStatus(flowDialog?.get());return}
        Hub.prepare(activity)
        defaultHomeCached=false
        val current=defaultHome(activity)
        val target=if(current==null||current.packageName==activity.packageName||current.packageName=="android")
            originalHome(activity) else current
        startFlow(activity,TakeoverFlow.Kind.RESTORE,target)
        advance(activity)
    }

    internal fun advance(context:Context,selectorEnded:Boolean=false){
        if(Looper.myLooper()!=Looper.getMainLooper()){
            val app=context.applicationContext
            recovery.post{advance(app,selectorEnded)}
            return
        }
        val app=context.applicationContext
        if(!unlocked(app))return
        val kind=flowKind(app)?:return
        if(handoverRunning.get())return
        if(prefs(app).getInt(FLOW_WAITING,0)!=0){
            val waited=System.currentTimeMillis()-prefs(app).getLong(FLOW_START,0L)
            if(selectorEnded)prefs(app).edit().putInt(FLOW_WAITING,0).commit()
            else if(waited>600000L){clearFlow(app);notifyUi();return}
            else return
        }
        Hub.prepare(app)
        defaultHomeCached=false
        val state=TakeoverPolicy.status(app)
        val target=prefs(app).getString(FLOW_TARGET,null)?.let{ComponentName.unflattenFromString(it)}
        val vendor=Hub.adb.vendorHomePending()
        val boot=Hub.adb.bootAppPending()
        val step=TakeoverFlow.next(kind,flowTried(app),TakeoverFlow.Snapshot(
            state.home,state.bound,state.background,DesktopPolicy.isMiui(app),vendor,boot,state.home&&target!=null,
            GlobalPointer.permitted(app),Build.VERSION.SDK_INT<24||DesktopRecovery.listenerEnabled(app),
            Build.VERSION.SDK_INT<21||DesktopPolicy.usageAllowed(app)))
        val age=System.currentTimeMillis()-prefs(app).getLong(FLOW_START,0L)
        if(step!=TakeoverFlow.Step.FAIL_VENDOR&&age>600000L&&
            (step!=TakeoverFlow.Step.DONE||foreground()==null&&!selectorEnded)){
            clearFlow(app)
            notifyUi()
            return
        }
        if(step==TakeoverFlow.Step.DONE&&foreground()==null&&!selectorEnded&&
            (kind==TakeoverFlow.Kind.SETUP||flowTried(app) and TakeoverFlow.HOME!=0))return
        when(step){
            TakeoverFlow.Step.ADB->authorize(app)
            TakeoverFlow.Step.ACCESS->{
                if(enabled(app)){
                    if(bindWaits>=30){markTried(app,TakeoverFlow.ACCESS);advance(app)}
                    else if(!bindWaiting){
                        bindWaiting=true
                        bindWaits++
                        if(bindWaits==10)rebindIfStalled(app)
                        recovery.postDelayed({bindWaiting=false;advance(app)},1000L)
                    }
                }else launchManual(app,TakeoverFlow.ACCESS,Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            TakeoverFlow.Step.BACKGROUND->launchManual(app,TakeoverFlow.BACKGROUND,backgroundIntent(app))
            TakeoverFlow.Step.OVERLAY->launchManual(app,TakeoverFlow.OVERLAY,
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,android.net.Uri.parse("package:${app.packageName}")))
            TakeoverFlow.Step.LISTENER->launchManual(app,TakeoverFlow.LISTENER,Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
            TakeoverFlow.Step.USAGE->launchManual(app,TakeoverFlow.USAGE,Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            TakeoverFlow.Step.HOME->launchHome(app,kind,target)
            TakeoverFlow.Step.REVOKE->revoke(app,target,state.home&&target!=null)
            TakeoverFlow.Step.FAIL_VENDOR->failRestore(app,boot)
            TakeoverFlow.Step.DONE->if(kind==TakeoverFlow.Kind.SETUP)finishSetup(app,state)
                else finishRestore(app,boot)
        }
        notifyUi()
    }

    private fun authorize(context:Context){
        if(!handoverRunning.compareAndSet(false,true))return
        val app=context.applicationContext
        AppThreads.onIo(onRejected={
            markTried(app,TakeoverFlow.ADB)
            recovery.post{handoverRunning.set(false);advance(app)}
        }){
            try{
                val needsGrant=!DesktopGuardService.connected||androidx.core.content.ContextCompat.checkSelfPermission(app,android.Manifest.permission.WRITE_SECURE_SETTINGS)!=android.content.pm.PackageManager.PERMISSION_GRANTED||
                    (Build.VERSION.SDK_INT>=21&&!DesktopPolicy.usageAllowed(app))||
                    (Build.VERSION.SDK_INT>=29&&!GlobalPointer.permitted(app))||
                    !DesktopRecovery.listenerEnabled(app)||!DesktopPolicy.stockHomeBackgroundAllowed(app)
                val adbReady=runCatching{Hub.adb.ready||(Hub.adb.enabled()&&Hub.adb.restore())||(needsGrant&&Hub.adb.connect(Hub.adb.port()))}.getOrDefault(false)
                if(adbReady&&prefs(app).getBoolean("desktop_guard",false)){
                    Hub.adb.authorizeDesktop()
                    DeviceProfile.invalidate(app)
                }
            }catch(error:Exception){
                CrashReporter.signal(app,CrashReporter.Signal.DESKTOP_HANDOVER_ERROR,detail="stage=handover exception=${error.javaClass.simpleName}")
            }finally{
                markTried(app,TakeoverFlow.ADB)
                recovery.post{
                    handoverRunning.set(false)
                    recover(app)
                    advance(app)
                }
            }
        }
    }

    private fun backgroundIntent(context:Context):Intent{
        val miui=Intent("miui.intent.action.APP_PERM_EDITOR").setPackage("com.miui.securitycenter")
            .putExtra("extra_pkgname",context.packageName)
        return if(miui.resolveActivity(context.packageManager)!=null)miui
            else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,android.net.Uri.parse("package:"+context.packageName))
    }

    private fun launchManual(context:Context,bit:Int,intent:Intent){
        val activity=foreground()?:return
        markTried(context,bit)
        if(intent.resolveActivity(activity.packageManager)==null){advance(context);return}
        try{
            activity.startActivity(intent)
            bindWaits=0
            prefs(context).edit().putInt(FLOW_WAITING,bit).commit()
        }catch(_:RuntimeException){advance(context)}
    }

    private fun launchHome(context:Context,kind:TakeoverFlow.Kind,target:ComponentName?){
        val activity=foreground()?:return
        if(kind==TakeoverFlow.Kind.RESTORE)teardown(context)
        markTried(context,TakeoverFlow.HOME)
        DesktopGuardService.policyChanged()
        val intent=Intent(activity,HomeSelectionActivity::class.java)
        if(kind==TakeoverFlow.Kind.RESTORE)
            intent.putExtra(RESTORE_HOME,true).putExtra(RESTORE_TARGET,target?.flattenToString())
        try{
            activity.startActivity(intent)
            prefs(context).edit().putInt(FLOW_WAITING,TakeoverFlow.HOME).commit()
            android.widget.Toast.makeText(activity,
                if(kind==TakeoverFlow.Kind.SETUP)"选 One 为默认桌面" else "请选择原来的桌面",
                android.widget.Toast.LENGTH_SHORT).show()
        }catch(_:RuntimeException){
            if(kind==TakeoverFlow.Kind.SETUP)advance(context)
            else{
                clearFlow(context)
                noticeOrToast(context,"桌面守护已关闭")
            }
        }
    }

    private fun revoke(context:Context,target:ComponentName?,needsHome:Boolean){
        if(!handoverRunning.compareAndSet(false,true))return
        val app=context.applicationContext
        val adb=Hub.adb
        AppThreads.onIo(onRejected={
            clearFlow(app)
            recovery.post{
                handoverRunning.set(false)
                noticeOrToast(app,"任务繁忙，请稍后重试")
                notifyUi()
            }
        }){
            val ready=runCatching{adb.enabled()&&(adb.ready||adb.restore())}.getOrDefault(false)
            if(ready){
                runCatching{adb.restoreBootApp()}
                if(runCatching{adb.restoreVendorHomePkg()}.getOrDefault(false)&&needsHome&&target!=null){
                    defaultHomeCached=false
                    if(defaultHome(app)?.packageName==app.packageName){
                        runCatching{adb.setDefaultHome(target)}
                        defaultHomeCached=false
                    }
                }
            }
            markTried(app,TakeoverFlow.REVOKE)
            recovery.post{handoverRunning.set(false);advance(app)}
        }
    }

    private fun teardown(context:Context){
        prefs(context).edit().putBoolean("boot",false).putBoolean("desktop_guard",false).commit()
        syncLockedBootFallback(context)
        cancel(context)
        DesktopGuardService.allowStockLauncher()
        runCatching{context.packageManager.clearPackagePreferredActivities(context.packageName)}
        runCatching{homeEntry(context,false)}
    }

    internal fun setupNotice(state:TakeoverPolicy.Status,overlay:Boolean,listener:Boolean):String? =
        if(!overlay||!state.background||!listener)"ADB未授权，需要手动开启悬浮窗、后台弹出界面、常驻通知"
        else if(state.bound&&(state.background||state.home))"桌面守护已开启" else null

    private fun finishSetup(context:Context,state:TakeoverPolicy.Status){
        clearFlow(context)
        flowDialog?.get()?.dismiss()
        reportState(context,"setup")
        if(state.guard&&!state.bound)reportUnboundGuard(context)
        setupNotice(state,GlobalPointer.permitted(context),
            Build.VERSION.SDK_INT<24||DesktopRecovery.listenerEnabled(context))
            ?.let{noticeOrToast(context,it)}
    }

    private fun finishRestore(context:Context,bootPending:Boolean){
        teardown(context)
        clearFlow(context)
        flowDialog?.get()?.dismiss()
        defaultHomeCached=false
        val current=defaultHome(context)?.takeIf{it.packageName!=context.packageName&&it.packageName!="android"}
        if(bootPending||current==null)CrashReporter.signal(context,CrashReporter.Signal.DESKTOP_RESTORE_INCOMPLETE,
            detail="bootRestored=${!bootPending} vendorRestored=true homeRestored=${current!=null}")
        reportState(context,"restore")
        if(current==null){noticeOrToast(context,"桌面守护已关闭");return}
        if(bootPending)noticeOrToast(context,"未完全还原，请重试")
        if(foreground()==null)return
        try{
            context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).setComponent(current))
        }catch(_:RuntimeException){noticeOrToast(context,"One 桌面守护已停止")}
    }

    private fun failRestore(context:Context,bootPending:Boolean){
        clearFlow(context)
        flowDialog?.get()?.dismiss()
        CrashReporter.signal(context,CrashReporter.Signal.DESKTOP_RESTORE_INCOMPLETE,
            detail="bootRestored=${!bootPending} vendorRestored=false homeRestored=false")
        reportState(context,"restore")
        noticeOrToast(context,"未还原，请重试")
    }

    internal fun reportState(context:Context,action:String){
        Hub.prepare(context)
        val state=TakeoverPolicy.status(context)
        val home=defaultHome(context)?.packageName?.replace(Regex("[^A-Za-z0-9_-]"),"_")?.take(48) ?: "none"
        val codes=mapOf("系统设置写入" to "secure","使用情况访问" to "usage","悬浮窗" to "overlay","厂商自启/后台放行" to "vendor","后台弹出界面" to "background","无障碍 · One 桌面守护" to "access","通知监听" to "listener","开机启动项" to "boot")
        val failed=Hub.adb.authReport.filterNot{it.second}.map{codes[it.first] ?: "other"}.distinct()
        fun flag(value:Boolean)=if(value)1 else 0
        val detail="action=$action home=$home listed=${flag(enabled(context))} bound=${flag(state.bound)} guard=${flag(state.guard)} wanted=${flag(state.requested)} background=${flag(state.background)} adb=${flag(Hub.adb.ready)} port=${Hub.adb.port()} failed=${if(failed.isEmpty())"none" else failed.joinToString("-")}"
        CrashReporter.signal(context,CrashReporter.Signal.DESKTOP_TAKEOVER_STATE,detail=detail.take(240))
    }

    private const val STATUS_TAG="desktop-guard-status"
    internal fun refreshStatus(dialog:AlertDialog?){
        val button=dialog?.window?.decorView?.findViewWithTag<android.widget.Button>(STATUS_TAG) ?: return
        val label=when(flowKind(button.context)){
            TakeoverFlow.Kind.SETUP->"正在授权…"
            TakeoverFlow.Kind.RESTORE->"正在还原…"
            null->TakeoverPolicy.status(button.context).label
        }
        button.setCompoundDrawablesRelative(null,null,NativeUi.trailing(button,label,ink=true),null)
        button.contentDescription="${button.text}，$label"
    }

    internal fun settings(activity:Activity):AlertDialog{
        val body=android.widget.LinearLayout(activity).apply{orientation=android.widget.LinearLayout.VERTICAL}
        val start=NativeUi.optionButton(activity,"设置桌面守护").apply{tag=STATUS_TAG}
        val restoreButton=NativeUi.optionButton(activity,"还原原桌面")
        for(view in listOf(start,restoreButton))body.addView(view,android.widget.LinearLayout.LayoutParams(-1,NativeUi.settingsRowHeight(activity)).apply{bottomMargin=NativeUi.settingsRowGap(activity)})
        val dialog=NativeUi.show(AlertDialog.Builder(activity).setTitle("桌面守护").setView(body)
            .setNegativeButton("关闭",null),widthDp=300,initialFocus=start)
        flowDialog=java.lang.ref.WeakReference(dialog)
        start.setOnClickListener{beginSetup(activity)}
        restoreButton.setOnClickListener{beginRestore(activity)}
        dialog.setOnDismissListener{
            if(flowDialog?.get()===dialog)flowDialog=null
            NativeUi.handleExternalDismiss(dialog)
        }
        refreshStatus(dialog)
        return dialog
    }
    private val bootAttempts=Handler(Looper.getMainLooper())
    private fun bootIntent(context:Context,token:String,step:Int)=
        Intent(context,BootAttemptReceiver::class.java).setAction(ATTEMPT)
            .putExtra("token",token).putExtra("step",step)
    private fun pending(context:Context,token:String="",step:Int=0)=PendingIntent.getBroadcast(
        context,REQUEST,bootIntent(context,token,step),PendingIntent.FLAG_UPDATE_CURRENT or
            if(Build.VERSION.SDK_INT>=23)PendingIntent.FLAG_IMMUTABLE else 0)

    private fun cancelAttempts(context:Context){
        bootAttempts.removeCallbacksAndMessages(null)
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pending(context))
        prefs(context).edit().remove("boot_token").remove("boot_step").apply()
    }
    fun cancel(context:Context){
        cancelAttempts(context)
        if (!wanted(context)) {
            val prevStandby: BroadcastReceiver?
            val prevEnabled: ContentObserver?
            synchronized(stateLock) {
                standbyOut = false
                prevStandby = standbyWatch; standbyWatch = null
                prevEnabled = enabledObserver; enabledObserver = null
            }
            prevStandby?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
            prevEnabled?.let { runCatching { context.applicationContext.contentResolver.unregisterContentObserver(it) } }
            removeGuard(context)
            DesktopRecovery.stop(context)
        }
    }
    fun schedule(context:Context){
        cancel(context)
        val token=java.util.UUID.randomUUID().toString()
        prefs(context).edit().putString("boot_token",token).putLong("boot_started_elapsed",SystemClock.elapsedRealtime()).apply()
        scheduleStep(context,token,0)
    }
    private fun scheduleStep(context:Context,token:String,step:Int){
        val app=context.applicationContext
        val p=prefs(app)
        if(token!=p.getString("boot_token",null))return
        p.edit().putInt("boot_step",step).apply()
        val at=p.getLong("boot_started_elapsed",SystemClock.elapsedRealtime())+delays[step]
        bootAttempts.removeCallbacksAndMessages(null)
        bootAttempts.postDelayed({attempt(app,bootIntent(app,token,step))},(at-SystemClock.elapsedRealtime()).coerceAtLeast(0))
        runCatching{(app.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .setWindow(AlarmManager.ELAPSED_REALTIME,at,1000,pending(app,token,step))}
    }
    fun attempt(context:Context,intent:Intent){
        val p=prefs(context)
        val token=intent.getStringExtra("token")
        val requested=intent.getIntExtra("step",-1)
        if(token.isNullOrEmpty()||token!=p.getString("boot_token",null)||
            requested !in delays.indices||requested!=p.getInt("boot_step",0))return
        val elapsed=SystemClock.elapsedRealtime()-p.getLong("boot_started_elapsed",0)
        if(elapsed !in 0L..90000L||InstallHandoff.active(context)||!BootOpen.mayLaunch(context)){
            cancelAttempts(context)
            return
        }
        val step=maxOf(requested,delays.indexOfLast{it<=elapsed})
        if(!screenReady(context)){
            if(step+1<delays.size)scheduleStep(context,token,step+1)else cancel(context)
            return
        }
        if(Hub.activity?.visible==true||BrowserActivity.active!=null){AppThreads.main.post{Hub.activity?.onBootSignal()};BootReceiver.markArrived(context);return}
        if(DesktopGuardService.connected&&wanted(context)){DesktopGuardService.onBootCompleted();cancel(context);return}
        if(Build.VERSION.SDK_INT>=21){
            val front=if(DesktopPolicy.usageAllowed(context))DesktopForeground.latest(context,30000)?.first else null
            if(front!=null&&front.packageName!=context.packageName&&!front.className.endsWith("FallbackHome")&&!isStockHome(context,front)&&!DesktopPolicy.bootCover(front)&&!DesktopPolicy.isHomeChooser(front)){
                p.edit().putString("boot_status","foreground_preserved").apply();cancel(context);return
            }
        }
        try{
            p.edit().putString("boot_status","launch_requested").putInt("boot_attempt",step+1).apply()
            context.startActivity(bootLaunchIntent(context))
        }catch(e:RuntimeException){p.edit().putString("boot_status","launch_rejected").putString("boot_error",e.javaClass.simpleName).apply()}
        if(step+1<delays.size)scheduleStep(context,token,step+1)
        else{cancelAttempts(context);p.edit().putString("boot_status","launch_blocked").apply()}
    }
    fun isStockHome(context:Context,component:ComponentName)=homes(context).contains(component)
    fun invalidateHomeCaches(){
        homesGeneration++
        homesCache=null;homesCacheAt=0L
        defaultHomeCache=null;defaultHomeCacheAt=0L;defaultHomeCached=false
    }
    fun homes(context:Context):Set<ComponentName> {
        val now=SystemClock.elapsedRealtime()
        val generation=homesGeneration
        homesCache?.let { cached ->
            if (now-homesCacheAt<30000) return cached
            if (Looper.myLooper() == Looper.getMainLooper()) {
                val app = context.applicationContext
                if (refreshingHomes.compareAndSet(false, true)) {
                    AppThreads.onIo(onRejected = { refreshingHomes.set(false) }) {
                        try {
                            val found=computeHomes(app)
                            if(generation==homesGeneration){
                                homesCache=found
                                homesCacheAt=SystemClock.elapsedRealtime()
                            }
                        } finally { refreshingHomes.set(false) }
                    }
                }
                return cached
            }
        }
        val found=computeHomes(context)
        if(generation==homesGeneration){
            homesCache=found;homesCacheAt=now
        }
        return found
    }
    private fun computeHomes(context:Context):Set<ComponentName> {
        val pm=context.packageManager
        val standard=pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),0)?:emptyList()
        val vendor=runCatching{pm.queryIntentActivities(Intent(Intent.ACTION_MAIN),android.content.pm.PackageManager.GET_RESOLVED_FILTER).filter{entry->
            entry.filter?.categoriesIterator()?.asSequence()?.any{DesktopPolicy.vendorCategory(it)}==true
        }}.getOrDefault(emptyList())
        val resolved=defaultHome(context)?.packageName
        val homes=(standard+vendor).flatMap{info->val a=info.activityInfo;val component=ComponentName(a.packageName,a.name)
            if(a.packageName==context.packageName||!a.enabled||a.packageName in DesktopPolicy.notLaunchers||
                (a.packageName in DesktopPolicy.inputPlayers&&a.packageName!=resolved)||!DesktopPolicy.acceptsPriority(component,info.priority))emptyList()
            else listOfNotNull(component,a.targetActivity?.let{ComponentName(a.packageName,it)})
        }.toSet()
        return homes+DesktopPolicy.extras(context,homes)+listOfNotNull(DesktopPolicy.coocaaHome(context))
    }
    fun ensureGuard(context:Context):Boolean {
        if(standbyOut)return false
        if(shuttingDown(context)){
            waitForStandbyWake(context)
            if(!shutdownRecheck){
                shutdownRecheck=true
                val app=context.applicationContext
                recovery.postDelayed({shutdownRecheck=false;ensureGuard(app)},121000)
            }
            return false
        }
        if(wanted(context)&&DesktopPolicy.standbyNeedsUnbind()){
            val power=context.getSystemService(Context.POWER_SERVICE) as PowerManager
            if(!(if(Build.VERSION.SDK_INT>=21)power.isInteractive else power.isScreenOn)){suspendForStandby(context);return false}
        }
        if(!wanted(context)||androidx.core.content.ContextCompat.checkSelfPermission(context,android.Manifest.permission.WRITE_SECURE_SETTINGS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return false
        val resolver=context.contentResolver;val me=ComponentName(context,DesktopGuardService::class.java)
        val entries=Settings.Secure.getString(resolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty().split(':').filter{it.isNotBlank()}
        if(entries.any{ComponentName.unflattenFromString(it)==me}&&accessibilityEnabled(context))return true
        val written=runCatching{
            if(entries.none{ComponentName.unflattenFromString(it)==me})Settings.Secure.putString(resolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,(entries+me.flattenToString()).joinToString(":"))
            Settings.Secure.putInt(resolver,Settings.Secure.ACCESSIBILITY_ENABLED,1)&&enabled(context)
        }.getOrDefault(false)
        if (!written && hasJmgoHippo(context)) askJmgoHippo(context, true)
        return written
    }

}

class BootAttemptReceiver:BroadcastReceiver(){override fun onReceive(context:Context,intent:Intent){if(intent.action==DesktopTakeover.ATTEMPT)DesktopTakeover.attempt(context,intent)}}
