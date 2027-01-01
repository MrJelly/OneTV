package com.tvbridge.app

import android.accessibilityservice.*
import android.app.*
import android.content.*
import android.hardware.input.InputManager
import android.os.*
import android.view.*
import android.view.accessibility.AccessibilityEvent

class DesktopGuardService:AccessibilityService(){
    companion object{
        @Volatile var connected=false;private set
        @Volatile private var instance:DesktopGuardService?=null
        @Volatile private var allowStockUntil=0L
        @Volatile private var stockVisitStartedAt=0L
        @Volatile private var allowStockFrom:String?=null
        private var deafRestarted=false
        private var deafAtBootRetried=false
        private var oneResumed=false
        @Volatile private var allowedAway=false
        private var onePausedAt=0L
        fun allowStockLauncher(value:Boolean=true,pkg:String?=null,context:Context?=instance){
            allowStockUntil=if(value)SystemClock.uptimeMillis()+3600000 else 0
            stockVisitStartedAt=if(value)SystemClock.uptimeMillis() else 0
            allowedAway=value&&!oneResumed
            allowStockFrom=if(value)pkg else null
            context?.let{DesktopRecovery.noteStockVisit(it,if(value)SystemClock.elapsedRealtime()+3600000L else null,pkg)}
        }
        fun policyChanged(){
            instance?.let { s -> s.ui.post { if(instance===s && connected)s.configureKeys() } }
        }
        fun checkKeyDelivery(){
            val s=instance?:return
            s.ui.post {
                if(instance!==s || !connected || s.mode()!=Mode.GUARDING || s.homeDown)return@post
                val flags=runCatching{s.serviceInfo?.flags}.getOrNull()?:return@post
                if(flags and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS != 0 &&
                    SystemClock.uptimeMillis()-s.lastKeyAt>=2000)
                    DesktopTakeover.rebindIfStalled(s,unresponsive=true)
            }
        }
        fun onOneResumed(){
            val opening=allowedAway&&stockVisitStartedAt!=0L&&SystemClock.uptimeMillis()-stockVisitStartedAt<=2000
            if(!opening&&(stockVisitStartedAt==0L||SystemClock.uptimeMillis()-stockVisitStartedAt>1500)){
                allowStockUntil=0;allowStockFrom=null
            }
            allowedAway=false
            oneResumed=true
            instance?.recheckAttempts=0
            instance?.let{s->
                s.launchPolicy.resumed(SystemClock.uptimeMillis())
                s.cancelWakeInputCheck()
                if(!s.allowedStock())DesktopRecovery.noteStockVisit(s,null)
                s.front=ComponentName(s,MainActivity::class.java)
                s.frontRevision++
                s.configureKeys()
            }
        }
        fun onOnePaused(){
            oneResumed=false;onePausedAt=SystemClock.uptimeMillis()
            instance?.recheckAttempts=0
            instance?.let{s->
                if(s.front?.packageName==s.packageName)s.front=null
                s.frontRevision++
                s.configureKeys()
                s.ui.removeCallbacks(s.watch);s.ui.post(s.watch)
                if(DesktopPolicy.backOnPause(s)&&SystemClock.uptimeMillis()-s.homeInOneAt<400&&SystemClock.uptimeMillis()-s.recentsRequestedAt>=2000)s.ui.post{if(s.active())s.launch(explicit=true)}
            }
        }
        fun onBootCompleted(wake:Boolean=false){
            instance?.let{guard->guard.ui.post{
                if(wake)guard.onWake()
                else{
                    guard.activities.clear()
                    guard.refresh(force=true)
                    guard.configureKeys()
                    guard.settle(boot=true)
                }
            }}
        }
        fun showPowerMenu():Boolean =
            Build.VERSION.SDK_INT>=21 && instance?.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)==true
        fun sourceSwitchStarted(){instance?.let{it.sourceGraceUntil=SystemClock.uptimeMillis()+3000;it.cancelWakeInputCheck()}}
        fun openStock(context:Context,component:ComponentName,direct:()->Boolean):Boolean {
            allowStockLauncher(true,component.packageName,context)
            val s=instance
            fun home():Boolean {
                if(s!=null){s.ownHomeAt=SystemClock.uptimeMillis();if(s.performGlobalAction(GLOBAL_ACTION_HOME))return true}
                return runCatching{context.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));true}.getOrDefault(false)
            }
            if(DesktopTakeover.defaultHome(context)?.packageName==component.packageName&&home())return true
            val opened=direct()||home()
            if(!opened)allowStockLauncher(false,context=context)
            return opened
        }
    }
    private val ui=Handler(Looper.getMainLooper())
    @Volatile private var hasScanned=false
    private var refreshed=-30000L
    private var lastLaunch=-3000L
    private val launchPolicy = HomeLaunchPolicy()
    private var lastStock:ComponentName?=null
    private var front:ComponentName?=null
    private var frontRevision=0L
    private var lastUsageQuery=0L
    @Volatile private var homeDown=false
    private var homeHeld=false
    private var lastHomeUp=-3000L
    private var gamepad=false
    private var mouse=false
    private var registered=false
    private var sawWindow=false
    private var deaf=false
    private var ownHomeAt=-3000L
    private var homeInOneAt=-3000L
    private var recentsRequestedAt=-3000L
    private var homeAt=-3000L
    private var keySeen=false
    private var lastKeyAt=-10000L
    private var bootStockHolding=false
    private var bootStockShown=false
    private var bootStockMs=0
    private var bootStockUntil=0L
    private val endBootStockHold=Runnable{
        if(!bootStockHolding)return@Runnable
        bootStockHolding=false
        if(allowStockUntil==bootStockUntil)allowStockUntil=0L
        bootStockUntil=0L
        inspectFront()
    }
    private var windowCount=0L
    private var homeWindows=0L
    private var sourceGraceUntil=0L
    private var chooserBackFor=Long.MIN_VALUE
    private var chooserHomeAt=Long.MIN_VALUE/2
    private val chooserFallback=Runnable{
        if(active()&&DesktopPolicy.isHomeChooser(front))launch(explicit=true)
    }
    private fun chooserThenHome(){
        chooserHomeAt=SystemClock.uptimeMillis()
        ownHomeAt=chooserHomeAt
        performGlobalAction(GLOBAL_ACTION_HOME)
    }
    private var unlockPending=false
    private var lockedActivitySeen=false
    private var lockedBootChecks=0
    private var lockedBootAttempted=false
    private var lockedBootCheckRunning=false
    private val unlockPoll=object:Runnable{
        override fun run(){
            if(!connected||!unlockPending)return
            if(DesktopTakeover.unlocked(this@DesktopGuardService))onUserUnlocked()
            else {
                checkLockedBoot()
                ui.postDelayed(this,2000)
            }
        }
    }
    private fun lockedBootConditions()=unlockPending&&!lockedActivitySeen&&!lockedBootAttempted&&
        SystemClock.elapsedRealtime()<600_000&&DesktopTakeover.screenReady(this)&&DesktopTakeover.lockedBootFallbackEnabled(this)

    private fun checkLockedBoot(){
        if(!lockedBootConditions()){lockedBootChecks=0;return}
        if(lockedBootCheckRunning)return
        lockedBootCheckRunning=true
        AppThreads.onState{
            val stopped=runCatching{
                val reflected=runCatching{
                    Class.forName("android.os.SystemProperties").getMethod("get",String::class.java)
                        .invoke(null,"init.svc.bootanim") as? String
                }.getOrNull()?.trim()
                if(!reflected.isNullOrEmpty()) reflected=="stopped"
                else {
                    val proc=ProcessBuilder("/system/bin/getprop","init.svc.bootanim").start()
                    try{proc.inputStream.bufferedReader().use{it.readLine()?.trim()}=="stopped"}finally{proc.destroy()}
                }
            }.getOrDefault(false)
            ui.post{
                lockedBootCheckRunning=false
                if(instance!==this||DesktopTakeover.unlocked(this)||!lockedBootConditions()||!stopped){
                    lockedBootChecks=0
                    return@post
                }
                if(++lockedBootChecks<2)return@post
                lockedBootAttempted=true
                if(DesktopTakeover.claimLockedBootFallback(this))runCatching{
                    startActivity(Intent(this,LockedBootActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }
    }
    private val activities=java.util.concurrent.ConcurrentHashMap<ComponentName,Boolean>()
    private fun isActivity(component:ComponentName):Boolean{
        if(!DesktopTakeover.unlocked(this)){
            val ok=runCatching{packageManager.getActivityInfo(component,0)}.isSuccess
            if(ok)activities[component]=true
            return ok
        }
        return activities.getOrPut(component){runCatching{packageManager.getActivityInfo(component,0)}.isSuccess}
    }
    private val hold=Runnable{homeHeld=true;requestRecents()}
    private fun requestRecents(){
        recentsRequestedAt=SystemClock.uptimeMillis();openRecents()
    }
    private var recheckAttempts=0
    private val recheck=Runnable{inspectFront()}
    private val switchHold=Runnable{inspectFront()}
    private val bootChecks=listOf(1500L,4000L,12000L,25000L,45000L).associateWith{Runnable{inspectFront(woke=true)}}
    private var screenOff=false
    private var dreaming=false
    private var dreamRevision=0L
    private var activeCacheAt=0L
    private val miui by lazy { DesktopPolicy.isMiui(this) }
    private var backgroundDenied=false
    private var activeCache=false
    private fun active():Boolean{
        if(screenOff||dreaming)return false
        val now=SystemClock.uptimeMillis()
        if(now-activeCacheAt<1000)return activeCache
        activeCacheAt=now
        backgroundDenied=miui && when(DesktopPolicy.backgroundStartMode(this)){
            android.app.AppOpsManager.MODE_IGNORED,android.app.AppOpsManager.MODE_ERRORED->true
            else->false
        }
        activeCache=DesktopTakeover.wanted(this)&&(!InstallHandoff.active(this)||InstallHandoff.pendingAfterSelfUpdate(this))&&DesktopTakeover.screenReady(this)
        return activeCache
    }
    enum class Mode { OFF, PAUSED, GUARDING }
    private fun mode():Mode = when {
        !active() -> Mode.OFF
        launchPolicy.paused(SystemClock.uptimeMillis()) -> Mode.PAUSED
        else -> Mode.GUARDING
    }
    private fun stock(component:ComponentName?)=component!=null&&(component in homeComponents()||DesktopPolicy.bootCover(component))
    private fun firmwarePushedAtBoot(pkg:String)=pkg in DesktopPolicy.FIRMWARE_BOOT_APPS&&SystemClock.elapsedRealtime()<180000&&!keySeen
    private fun allowedStock()=SystemClock.uptimeMillis()<allowStockUntil
    private fun automaticHold()=maxOf(sourceGraceUntil,recentsRequestedAt+3000)-SystemClock.uptimeMillis()
    private fun restoreStockVisit(){
        val leftMs=DesktopRecovery.stockVisitLeftMs(this)
        if(leftMs>0L){
            allowStockUntil=SystemClock.uptimeMillis()+leftMs
            allowStockFrom=DesktopRecovery.stockVisitPackage(this)
            allowedAway=!oneResumed && DesktopRecovery.stockVisitAgeMs(this)<=2000
            stockVisitStartedAt=SystemClock.uptimeMillis()-DesktopRecovery.stockVisitAgeMs(this).coerceAtMost(SystemClock.uptimeMillis())
        }
    }
    private fun onUserUnlocked(){
        unlockPending=false
        DesktopTakeover.syncLockedBootFallback(this)
        ui.removeCallbacks(unlockPoll)
        activities.clear()
        hasScanned=false
        DesktopTakeover.afterUnlock(this)
        restoreStockVisit()
        resumePendingWake()
        if(InstallHandoff.pendingAfterSelfUpdate(this)){
            ui.postDelayed({if(active()&&Hub.activity?.visible!=true&&stock(front))launch(explicit=true)},1500)
        }
        refresh(force=true)
        configureKeys()
        settle(boot=true)
    }
    private fun refresh(force:Boolean=false){
        if(!DesktopTakeover.unlocked(this))return
        if(force||SystemClock.elapsedRealtime()-refreshed>30000){
            val firstScan=!hasScanned
            hasScanned=true
            refreshed=SystemClock.elapsedRealtime()
            AppThreads.onState{
                if(force)activities.clear()
                if((firstScan||force)&&SystemClock.elapsedRealtime()<180000){
                    ui.post{if(instance===this)inspectFront(woke=true)}
                }
            }
        }
    }
    private fun usageAllowed()=DesktopPolicy.usageAllowed(this)
    private fun homeComponents():Set<ComponentName> = DesktopTakeover.homes(this)
    private var foregroundQuery=false
    private var pendingSettle=false
    private fun readFront(lookback:Long=14400000,settling:Boolean=false):ComponentName? {
        if(settling)pendingSettle=true
        val elapsedNow=SystemClock.elapsedRealtime()
        if(usageAllowed()&&!foregroundQuery&&(settling||elapsedNow-lastUsageQuery>=1000)){
            val window=if(lastUsageQuery>0&&elapsedNow>=lastUsageQuery)minOf(lookback,elapsedNow-lastUsageQuery+5000)else minOf(lookback,elapsedNow)
            lastUsageQuery=elapsedNow;foregroundQuery=true
            val requestedRevision=frontRevision
            AppThreads.onState{
                val latest=DesktopForeground.latest(this,window)
                ui.post{
                    foregroundQuery=false
                    if(!connected)return@post
                    latest?.let{(component,_)->
                        if(frontRevision==requestedRevision&&!oneResumed){
                            front=component
                            frontRevision++
                        }
                    }
                    val doSettle=settling||pendingSettle
                    pendingSettle=false
                    if(doSettle)takeOverSettled(front)
                    else if(active()&&!allowedStock()&&stock(front))launch()
                }
            }
        }
        return front
    }
    private fun inspectFront(woke:Boolean=false){
        if(!active()||allowedStock())return
        refresh();val current=readFront(settling=woke)
        if(woke){if(!foregroundQuery){pendingSettle=false;takeOverSettled(current)}}
        else if(stock(current))launch()
    }
    private fun takeOverSettled(current:ComponentName?){
        if(!active()||allowedStock()||suppressWakeTakeover())return
        if(DesktopRecovery.leftForAnApp&&SystemClock.elapsedRealtime()<180000)return
        if(current==null){
            if(oneResumed||Hub.activity?.visible==true)return
            if(!usageAllowed()&&onePausedAt>0)return
            if(SystemClock.uptimeMillis()-lastLaunch<1500)return
            if(SystemClock.elapsedRealtime()>=180000&&DesktopRecovery.diedAwayFromHome(this))return
            if(!DesktopTakeover.revivedOften(this)&&!DesktopPolicy.startsOnSignalSource(this))launch()
            return
        }
        if(DesktopPolicy.isJmgoInput(current)||
            (Build.MANUFACTURER.equals("Sony",true)&&current.packageName=="com.sony.dtv.tvx"))return
        if(DesktopPolicy.isXiaomiExternalInput(current)&&!stock(current)){
            inspectWakeInput(current)
            return
        }
        val recentHome=SystemClock.uptimeMillis()-maxOf(homeAt,homeInOneAt) in 0..6000
        if(stock(current)||(recentHome&&DesktopPolicy.isHomeChooser(current)))launch()
    }
    private var lastScreenOn=Long.MIN_VALUE
    private var wakeInputEpoch=-1L
    private var wakeInputChecking=false
    private var wakeInputFirstClearAt=0L
    private fun cancelWakeInputCheck(){
        wakeInputEpoch=-1L
        wakeInputFirstClearAt=0L
        wakeInputChecking=false
    }
    private fun canInspectWakeInput(component:ComponentName,epoch:Long):Boolean =
        Build.VERSION.SDK_INT>=21&&epoch>=0L&&wakeInputEpoch==epoch&&
            SystemClock.elapsedRealtime()-epoch in 0..15000L&&connected&&active()&&
            DesktopTakeover.unlocked(this)&&DesktopTakeover.returnsAfterStandby(this)&&
            !oneResumed&&BrowserActivity.active==null&&!allowedStock()&&automaticHold()<=0&&front==component&&
            LauncherApps(this).bootApp()?.substringBefore('/')!=component.packageName

    private fun inspectWakeInput(component:ComponentName){
        val epoch=wakeInputEpoch
        if(wakeInputChecking||!canInspectWakeInput(component,epoch))return
        val confirmed=wakeInputFirstClearAt!=0L
        if(confirmed&&SystemClock.elapsedRealtime()-wakeInputFirstClearAt<5000L)return
        wakeInputChecking=true
        AppThreads.onState{
            val disconnected=SystemControls.allPassthroughDisconnected(this)
            ui.post{
                if(epoch!=wakeInputEpoch)return@post
                wakeInputChecking=false
                if(!canInspectWakeInput(component,epoch)||!disconnected){cancelWakeInputCheck();return@post}
                if(confirmed){cancelWakeInputCheck();launch()}
                else wakeInputFirstClearAt=SystemClock.elapsedRealtime()
            }
        }
    }
    private fun resumePendingWake(){
        if(!DesktopTakeover.wanted(this) || !DesktopTakeover.screenReady(this) || !DesktopPolicy.isMiTv(this))return
        if(DesktopRecovery.consumeWake(this))onWake(true)
    }
    private fun onWake(wake:Boolean=DesktopRecovery.consumeWake(this)){
        val wasOff=screenOff || wake
        screenOff=false
        activeCacheAt=0
        lastScreenOn=SystemClock.elapsedRealtime()
        if(wasOff){
            cancelWakeInputCheck()
            wakeInputEpoch=lastScreenOn
            if(DesktopTakeover.unlocked(this)){
                BootOpen.armWake(this)
                AppThreads.main.post{Hub.activity?.onBootSignal()}
            }
        }
        refresh(force=true)
        configureKeys()
        if(DesktopTakeover.returnsAfterStandby(this))settle()
        ui.removeCallbacks(watch);ui.post(watch)
    }
    private fun suppressWakeTakeover()=!DesktopTakeover.returnsAfterStandby(this)&&
        lastScreenOn!=Long.MIN_VALUE&&SystemClock.elapsedRealtime()-lastScreenOn<6000

    private val wakeCheck=Runnable{
        if(DesktopTakeover.returnsAfterStandby(this))inspectFront(woke=true)
    }
    private fun settle(boot:Boolean=false){
        ui.removeCallbacks(recheck)
        if(boot)bootChecks.forEach{(delay,task)->ui.removeCallbacks(task);ui.postDelayed(task,delay)}
        else if(DesktopTakeover.returnsAfterStandby(this)){
            ui.removeCallbacks(wakeCheck)
            for(delay in longArrayOf(1500,3000,6000))ui.postDelayed(wakeCheck,delay)
        }
    }
    private val watch=object:Runnable{override fun run(){
        ui.removeCallbacks(this)
        if(!connected)return
        if(screenOff||dreaming)return
        recoverAfterInstaller()
        configureKeys()
        val elapsed = SystemClock.elapsedRealtime()
        val wakeWindow = lastScreenOn != Long.MIN_VALUE && elapsed - lastScreenOn < 15_000L
        val settling = if (wakeWindow) DesktopTakeover.returnsAfterStandby(this@DesktopGuardService)
            else elapsed < 60_000L
        val oneUiVisible = oneResumed || BrowserActivity.active!=null
        val guardNeeded = active() && !allowedStock() && !oneUiVisible
        if(guardNeeded)DeviceProfile.ensure(this@DesktopGuardService)
        val watchForeground = guardNeeded && (DeviceProfile.watchForeground || deaf)
        val usageFallback = guardNeeded && usageAllowed()
        if(guardNeeded){
            if(settling)inspectFront(woke=true)
            else if(watchForeground||usageFallback){
                readFront(30000)
                if(stock(front))launch()
            }
        }
        ui.postDelayed(this,DesktopPolicy.watchDelay(guardNeeded,settling,watchForeground,usageFallback))
    }}
    private fun recoverAfterInstaller(){
        if(!DesktopTakeover.wanted(this))return
        if(InstallHandoff.pendingAfterSelfUpdate(this)){
            if(active()&&Hub.activity?.visible!=true&&stock(readFront()))launch(explicit=true)
            return
        }
        if(!InstallHandoff.active(this))return
        val component=readFront(30000)?:return
        if(InstallHandoff.returnedToStock(this,stock(component)))launch(explicit=true)
    }
    private val afterHome=object:Runnable{override fun run(){
        if(!active()||SystemClock.uptimeMillis()-homeAt>6000)return
        val component=readFront()
        if(DesktopPolicy.isHomeChooser(component)){launch(explicit=true);return}
        if(stock(component)){
            allowStockUntil=0;allowStockFrom=null;launch(explicit=true)
            if(windowCount==homeWindows&&usageAllowed()){
                deaf=true
                if(!deafRestarted){deafRestarted=true;DesktopTakeover.rebindIfStalled(this@DesktopGuardService,unresponsive=true)}
            }
        }else if(!usageAllowed()&&windowCount==homeWindows&&SystemClock.uptimeMillis()-homeAt>=1500)launch(explicit=true)
        else if(deaf&&windowCount==homeWindows&&SystemClock.uptimeMillis()-homeAt<1500)ui.postDelayed(this,150)
    }}
    private val packageRefresh=Runnable{refresh(force=true)}
    private val packageReceiver=object:BroadcastReceiver(){override fun onReceive(context:Context,intent:Intent){
        if(!connected)return
        if(intent.action==Intent.ACTION_PACKAGE_REMOVED&&!intent.getBooleanExtra(Intent.EXTRA_REPLACING,false)){
            intent.data?.schemeSpecificPart?.let{LauncherApps(context).clearBootAppOfPackage(it)}
        }
        DesktopTakeover.invalidateHomeCaches()
        AppThreads.onState{DesktopTakeover.homes(this@DesktopGuardService)}
        DeviceProfile.invalidate(this@DesktopGuardService)
        ui.removeCallbacks(packageRefresh);ui.postDelayed(packageRefresh,1500)
    }}
    private val shutdownReceiver=object:BroadcastReceiver(){override fun onReceive(context:Context,intent:Intent){
        if(intent.action=="com.dangbei.action.STR_SHUTDOWN")DesktopTakeover.stepOutForShutdown(this@DesktopGuardService)
    }}
    private val receiver=object:BroadcastReceiver(){override fun onReceive(context:Context,intent:Intent){
        when(intent.action){
            Intent.ACTION_DREAMING_STARTED->{
                cancelWakeInputCheck()
                dreamRevision++
                dreaming=true
                bootChecks.values.forEach{ui.removeCallbacks(it)}
                ui.removeCallbacks(recheck);ui.removeCallbacks(wakeCheck);ui.removeCallbacks(hold);ui.removeCallbacks(afterHome);ui.removeCallbacks(watch)
                homeDown=false;configureKeys()
            }
            Intent.ACTION_DREAMING_STOPPED->{dreamRevision++;dreaming=false;configureKeys();ui.removeCallbacks(watch);ui.post(watch)}
            Intent.ACTION_CLOSE_SYSTEM_DIALOGS->if(intent.getStringExtra("reason")=="homekey"&&active()&&SystemClock.uptimeMillis()-ownHomeAt>1500){
                BootRemotePromptState.input()
                allowStockUntil=0;allowStockFrom=null;sourceGraceUntil=0;homeAt=SystemClock.uptimeMillis();homeWindows=windowCount;DesktopRecovery.noteHomeKey(this@DesktopGuardService);launchPolicy.reset()
                val lastLaunchBefore=lastLaunch
                if(BrowserActivity.active!=null||Hub.activity?.visible==true||front==null||stock(front))launch(explicit=true)
                if(DesktopPolicy.backOnPause(this@DesktopGuardService)&&(Hub.activity?.visible==true||homeAt-lastLaunchBefore in 0..1000)){
                    homeInOneAt=homeAt
                }
                ui.removeCallbacks(afterHome);ui.postDelayed(afterHome,if(deaf)150 else 300);ui.postDelayed(afterHome,1500)
                ui.removeCallbacks(switchHold);ui.postDelayed(switchHold,5500)
            }
            Intent.ACTION_SCREEN_ON->onWake()
            Intent.ACTION_USER_UNLOCKED->if(DesktopTakeover.unlocked(this@DesktopGuardService))onUserUnlocked()
            Intent.ACTION_SCREEN_OFF->{
                cancelWakeInputCheck()
                screenOff=true
                DesktopRecovery.noteScreenOff(this@DesktopGuardService)
                bootChecks.values.forEach{ui.removeCallbacks(it)};ui.removeCallbacks(recheck);ui.removeCallbacks(wakeCheck);ui.removeCallbacks(hold);ui.removeCallbacks(watch);homeDown=false;configureKeys();DesktopTakeover.suspendForStandby(this@DesktopGuardService)
            }
        }
    }}
    private val inputListener=object:InputManager.InputDeviceListener{
        override fun onInputDeviceAdded(deviceId:Int)=scanPads()
        override fun onInputDeviceRemoved(deviceId:Int)=scanPads()
        override fun onInputDeviceChanged(deviceId:Int)=scanPads()
    }
    private fun scanPads(){
        var pad=false
        var pointer=false
        runCatching{
            for(id in InputDevice.getDeviceIds()){
                val dev=InputDevice.getDevice(id)?:continue
                if(dev.isVirtual||(dev.vendorId==1&&dev.productId==1))continue
                if(dev.sources and InputDevice.SOURCE_GAMEPAD==InputDevice.SOURCE_GAMEPAD)pad=true
                if(dev.sources and InputDevice.SOURCE_MOUSE==InputDevice.SOURCE_MOUSE&&(dev.vendorId!=0||dev.productId!=0))pointer=true
            }
        }
        gamepad=pad
        mouse=pointer
        configureKeys()
    }
    private fun configureKeys(){
        val info=runCatching{serviceInfo}.getOrNull()?:return
        val policy=TakeoverPolicy.resolve(this)
        val padGame=gamepad&&Hub.activity?.visible!=true&&front?.packageName?.let{it!=packageName&&!stock(front)}==true
        val inputBoard = listOf(Build.MODEL, Build.DEVICE, Build.PRODUCT).any {
            it.startsWith("T966D5", true) || it.startsWith("TC8000", true)
        }
        val peripheralUnsafe = (mouse || gamepad) && (inputBoard || policy.xiaomiInput)
        val homeFilter=policy.filterHomeWhenDefault||DesktopTakeover.defaultHome(this)?.packageName!=packageName
        val filter=mode()==Mode.GUARDING&&!DesktopTakeover.selectingHome(this)&&homeFilter&&!padGame&&!peripheralUnsafe&&!policy.passKeys&&!policy.volumeFilterUnsafe&&(Build.VERSION.SDK_INT<=30||!policy.backOnPause||Hub.activity?.visible==true)
        val flag=AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        var next=if(filter||homeDown)info.flags or flag else info.flags and flag.inv()
        if(peripheralUnsafe||(DesktopTakeover.unlocked(this)&&policy.neverFilterKeys))next=next and flag.inv()
        if(filter&&Build.VERSION.SDK_INT<=23&&policy.otherFilter)next=next and AccessibilityServiceInfo.DEFAULT.inv()
        if(next!=info.flags){info.flags=next;runCatching{serviceInfo=info}}
    }
    override fun onCreate(){
        super.onCreate()
        DesktopTakeover.watchEnabledList(this)
    }
    override fun onServiceConnected(){
        instance=this;connected=true
        val dreamTicket=dreamRevision
        dreaming=true
        AppThreads.onState{
            val current=DreamState.current()
            ui.post{if(connected&&dreamTicket==dreamRevision){dreaming=current?:false;activeCacheAt=0;configureKeys();if(!dreaming){settle(boot=SystemClock.elapsedRealtime()<180000);ui.removeCallbacks(watch);ui.post(watch)}}}
        }
        DeviceProfile.ensure(this)
        val isUnlocked=DesktopTakeover.unlocked(this)
        if(isUnlocked){
            DesktopTakeover.syncLockedBootFallback(this)
            restoreStockVisit()
            resumePendingWake()
            val selfUpdated=InstallHandoff.pendingAfterSelfUpdate(this)
            if(selfUpdated){
                ui.postDelayed({if(active()&&Hub.activity?.visible!=true&&stock(front))launch(explicit=true)},1500)
            }
            refresh(force=true)
            if(!selfUpdated&&Build.VERSION.SDK_INT>=24&&SystemClock.elapsedRealtime()>=180000&&SystemClock.elapsedRealtime()-android.os.Process.getStartElapsedRealtime()<60000&&usageAllowed()){
                readFront(settling=true)
            }
        }else{
            unlockPending=true
            lockedActivitySeen=false
            lockedBootChecks=0
            ui.removeCallbacks(unlockPoll)
            ui.postDelayed(unlockPoll,2000)
        }
        scanPads()
        Hub.activity?.desktopConnectionChanged()
        DesktopTakeover.advance(this)
        if(!registered){
            Receivers.register(this,receiver,IntentFilter(Intent.ACTION_SCREEN_ON).apply{addAction(Intent.ACTION_SCREEN_OFF);addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);addAction(Intent.ACTION_USER_UNLOCKED);addAction(Intent.ACTION_DREAMING_STARTED);addAction(Intent.ACTION_DREAMING_STOPPED)},androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
            Receivers.register(this,packageReceiver,IntentFilter().apply{addAction(Intent.ACTION_PACKAGE_ADDED);addAction(Intent.ACTION_PACKAGE_REMOVED);addAction(Intent.ACTION_PACKAGE_CHANGED);addAction(Intent.ACTION_PACKAGE_REPLACED);addDataScheme("package")},androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            if(DesktopPolicy.dangbeiStandbyDisable()){
                Receivers.register(this,shutdownReceiver,IntentFilter("com.dangbei.action.STR_SHUTDOWN"),"android.permission.DEVICE_POWER",ui,androidx.core.content.ContextCompat.RECEIVER_EXPORTED)
            }
            (getSystemService(Context.INPUT_SERVICE) as? InputManager)?.registerInputDeviceListener(inputListener,ui);registered=true
        }
        if(!isUnlocked)DesktopTakeover.afterUnlock(this)
        else if(DesktopTakeover.wanted(this)&&(SystemClock.elapsedRealtime()<180000||DesktopTakeover.returnsAfterStandby(this)))settle(boot=SystemClock.elapsedRealtime()<180000)
        if(isUnlocked&&SystemClock.elapsedRealtime()<180000){
            val bootMs=TakeoverPolicy.resolve(this).bootStockMs
            if(bootMs>0){
                bootStockHolding=true;bootStockShown=false;bootStockMs=bootMs
                val hold=maxOf(20000L,bootMs.toLong())
                bootStockUntil=SystemClock.uptimeMillis()+hold+bootMs
                allowStockUntil=maxOf(allowStockUntil,bootStockUntil)
                ui.postDelayed(endBootStockHold,hold)
            }
        }
        if(Build.VERSION.SDK_INT<=23&&!deafAtBootRetried)ui.postDelayed({
            if(connected&&!sawWindow&&active()&&!deafAtBootRetried){deafAtBootRetried=true;DesktopTakeover.rebindIfStalled(this,unresponsive=true)}
        },8000)
        ui.post(watch)
    }
    override fun onKeyEvent(event:KeyEvent):Boolean{
        keySeen=true
        lastKeyAt=SystemClock.uptimeMillis()
        if(event.action==KeyEvent.ACTION_DOWN)cancelWakeInputCheck()
        if(event.action==KeyEvent.ACTION_DOWN&&SystemClock.uptimeMillis()-ownHomeAt>1500)BootRemotePromptState.input()
        if(event.keyCode!=KeyEvent.KEYCODE_HOME||(!homeDown&&mode()!=Mode.GUARDING))return false
        if(!homeDown && backgroundDenied && !oneResumed)return false
        if(SystemClock.uptimeMillis()-ownHomeAt<=1500)return false
        if(!homeDown&&!TakeoverPolicy.resolve(this).filterHomeWhenDefault&&DesktopTakeover.defaultHome(this)?.packageName==packageName)return false
        if(event.action==KeyEvent.ACTION_DOWN){if(event.repeatCount==0){
            homeDown=true;homeHeld=false;ui.removeCallbacks(hold)
            if(event.eventTime-lastHomeUp in 0..400){homeHeld=true;lastHomeUp=-3000;if(Hub.activity?.visible==true){ui.post{Hub.activity?.showHome()}}else launch(explicit=true)}
            else ui.postDelayed(hold,ViewConfiguration.getLongPressTimeout().toLong())
        };return true}
        if(event.action==KeyEvent.ACTION_UP&&homeDown){homeDown=false;ui.removeCallbacks(hold);if(!event.isCanceled&&!homeHeld){lastHomeUp=event.eventTime;allowStockUntil=0;allowStockFrom=null;sourceGraceUntil=0;launch(explicit=true)};configureKeys();return true}
        return false
    }
    private fun openRecents(){
        if(!active())return
        val tcl=ComponentName("com.tcl.cyberui","com.tcl.global.history.receiver.GlobalHistoryReceiver")
        val receiver=runCatching{packageManager.getReceiverInfo(tcl,0)}.getOrNull()
        if(receiver?.enabled==true&&receiver.applicationInfo.enabled&&receiver.exported&&receiver.permission.isNullOrEmpty()){
            if(runCatching{sendBroadcast(Intent("com.tcl.action.OPEN_GLOBAL_HISTORY").setComponent(tcl).addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES))}.isSuccess)return
        }
        try{startActivity(Intent("com.dangbei.recentstask.action.SHOW_RECENTS_FOR_USER").addCategory(Intent.CATEGORY_DEFAULT).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));return}catch(_:RuntimeException){}
        val skyRecents=ComponentName("com.skyworthdigital.recentsmanager","com.skyworthdigital.recentsmanager.RecentTaskActivity")
        val skyInfo=runCatching{packageManager.getActivityInfo(skyRecents,0)}.getOrNull()
        if(skyInfo!=null&&skyInfo.enabled&&skyInfo.applicationInfo.enabled&&skyInfo.exported&&(skyInfo.permission.isNullOrEmpty()||androidx.core.content.ContextCompat.checkSelfPermission(this,skyInfo.permission)==android.content.pm.PackageManager.PERMISSION_GRANTED)){
            try{startActivity(Intent().setComponent(skyRecents).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));return}catch(_:RuntimeException){}
        }
        performGlobalAction(GLOBAL_ACTION_RECENTS)
    }
    override fun onAccessibilityEvent(event:AccessibilityEvent?){
        if(event?.eventType!=AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)return
        val pkg=event.packageName?.toString()?:return;val cls=event.className?.toString()?:return
        sawWindow=true;deaf=false;windowCount++
        val component=ComponentName(pkg,if(cls.startsWith('.'))pkg+cls else cls)
        if((wakeInputChecking||wakeInputFirstClearAt!=0L)&&!DesktopPolicy.isXiaomiExternalInput(component)&&isActivity(component))cancelWakeInputCheck()
        if(unlockPending){
            if(!DesktopPolicy.bootPlaceholder(pkg,cls)&&!DesktopPolicy.isHomeChooser(component)&&isActivity(component)){
                lockedActivitySeen=true
            }
            return
        }
        if(pkg==packageName){if(isActivity(component))front=component;return}
        if(DesktopTakeover.wanted(this)&&InstallHandoff.active(this)){
            if(isActivity(component))front=component
            refresh()
            if(InstallHandoff.returnedToStock(this,stock(component)))launch(explicit=true)
            return
        }
        if(!active())return
        if(Build.VERSION.SDK_INT<=22&&!allowedStock()&&pkg=="com.jamdeo.launcher"&&cls=="android.widget.RelativeLayout"&&homeComponents().any{it.packageName==pkg}){performGlobalAction(GLOBAL_ACTION_BACK);launch();return}
        if(firmwarePushedAtBoot(pkg)&&isActivity(component)){launch();return}
        refresh()
        if(DesktopTakeover.unlocked(this)&&!DesktopTakeover.selectingHome(this)&&DesktopPolicy.isHomeChooser(component)&&DesktopTakeover.defaultHome(this)?.packageName!=packageName){
            val pressedAt=maxOf(homeAt,homeInOneAt)
            val before=front
            if(before?.packageName==packageName&&SystemClock.uptimeMillis()-pressedAt<=1500&&chooserBackFor!=pressedAt){
                chooserBackFor=pressedAt
                ui.removeCallbacks(afterHome)
                ui.removeCallbacks(chooserFallback)
                performGlobalAction(GLOBAL_ACTION_BACK)
                ui.postDelayed(chooserFallback,(1500-(SystemClock.uptimeMillis()-pressedAt)).coerceAtLeast(0L))
                return
            }
            if(before!=null&&before.packageName!=packageName&&SystemClock.uptimeMillis()-pressedAt<=1500&&chooserBackFor!=pressedAt&&SystemClock.uptimeMillis()-chooserHomeAt>400){
                chooserBackFor=pressedAt
                ui.removeCallbacks(afterHome)
                performGlobalAction(GLOBAL_ACTION_BACK)
                chooserThenHome()
                return
            }
        }
        if(pkg in DesktopPolicy.sourceSwitchers)sourceGraceUntil=SystemClock.uptimeMillis()+3000
        if(allowedStock()&&SystemClock.uptimeMillis()-stockVisitStartedAt>=2000&&allowStockFrom!=null&&pkg!=allowStockFrom&&!stock(component)&&isActivity(component)){
            allowStockUntil=0;allowStockFrom=null
            DesktopRecovery.noteStockVisit(this,null)
        }
        if(!stock(component)&&!isActivity(component))return
        if(stock(component)){
            lastStock=component
            DesktopRecovery.noteStockHomeInFront(this)
        }
        if(bootStockHolding&&!bootStockShown&&stock(component)){
            bootStockShown=true
            ui.removeCallbacks(endBootStockHold)
            ui.postDelayed(endBootStockHold,bootStockMs.toLong())
        }
        if(stock(component)||isActivity(component)){front=component;frontRevision++}
        if(!allowedStock()&&stock(component))launch()
        configureKeys()
    }
    private fun launch(explicit:Boolean=false){
        if(!explicit&&DesktopTakeover.selectingHome(this))return
        if(!active()||(!explicit&&(allowedStock()||suppressWakeTakeover())))return
        val now = SystemClock.uptimeMillis()
        if (explicit) {
            launchPolicy.reset()
        } else if (launchPolicy.paused(now)) {
            return
        }
        if(!explicit){
            val remaining=automaticHold()
            if(remaining>0){
                ui.removeCallbacks(recheck);ui.postDelayed(recheck,remaining)
                return
            }
        }
        if(explicit&&BrowserActivity.active?.returnToOneHome()==true)return
        if(explicit&&Hub.activity?.returnToOneHome()==true)return
        if(!explicit&&(BrowserActivity.active!=null))return
        if(!explicit&&!DesktopRecovery.homeKeyWithin(this,5000)&&DesktopRecovery.bootTargetOpenedWithin(this,15000))return
        if(oneResumed){
            if(stock(front)&&recheckAttempts<20){
                recheckAttempts++
                ui.removeCallbacks(recheck);ui.postDelayed(recheck,150)
            }
            return
        }
        if(backgroundDenied)return
        recheckAttempts=0
        if(SystemClock.uptimeMillis()-lastLaunch<700){ui.removeCallbacks(recheck);ui.postDelayed(recheck,750);return}
        if (!explicit && !launchPolicy.canRequest(now)) {
            if (launchPolicy.paused(now)) {
                android.util.Log.w("OneDesktop","Repeated HOME arrivals, pausing automatic launches for 60s")
                configureKeys()
            }
            return
        }
        lastLaunch=now
        if(!explicit&&stock(front))SystemControls.coveredByStockHome()
        val boot=!explicit&&SystemClock.elapsedRealtime()<180000&&!BootReceiver.arrivedThisBoot(this)
        val hasBootApp=LauncherApps(this).bootApp()!=null
        val openBootApp=boot&&hasBootApp
        val bringBack=if(Build.VERSION.SDK_INT>=31&&DesktopTakeover.defaultHome(this)?.packageName==packageName&&
            runCatching{packageManager.getPackageInfo("com.tianci.system",0)}.isSuccess)
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        else Intent(this,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try {
            startActivity(bringBack.putExtra("show_home",!openBootApp).putExtra("from_boot",boot))
            if (!explicit) launchPolicy.requested(now)
            android.util.Log.d("OneDesktop","HOME requested explicit=$explicit")
        } catch(e:RuntimeException) {
            if (!explicit) launchPolicy.rejected(now,"启动被拒绝 · ${e.javaClass.simpleName}")
            android.util.Log.w("OneDesktop","HOME rejected explicit=$explicit reason=${e.javaClass.simpleName}")
        }
    }
    override fun onInterrupt(){}
    private fun disconnect(){
        cancelWakeInputCheck()
        bootChecks.values.forEach{ui.removeCallbacks(it)}
        unlockPending=false
        ui.removeCallbacks(unlockPoll)
        if(instance===this){instance=null;connected=false}
        Hub.activity?.desktopConnectionChanged()
        ui.removeCallbacksAndMessages(null)
        if(registered){
            runCatching{unregisterReceiver(receiver)}
            runCatching{unregisterReceiver(packageReceiver)}
            runCatching{unregisterReceiver(shutdownReceiver)}
            (getSystemService(Context.INPUT_SERVICE) as? InputManager)?.unregisterInputDeviceListener(inputListener)
            registered=false
        }
    }
    override fun onUnbind(intent:Intent?):Boolean{disconnect();return super.onUnbind(intent)}
    override fun onDestroy(){disconnect();super.onDestroy()}
}
