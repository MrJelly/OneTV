package com.tvbridge.app

import android.app.*
import android.media.AudioManager
import android.os.*
import android.content.*
import android.graphics.Color
import android.graphics.drawable.*
import android.provider.Settings
import android.view.*
import android.widget.*
import java.net.*
import java.io.File
import com.tvbridge.app.cast.CastReceiver
import com.tvbridge.app.cast.CastAlerts
import com.tvbridge.app.cast.airplay.AirPlayReceiver
import com.tvbridge.app.cast.airplay.MirrorPanel
import com.tvbridge.app.cast.airplay.receiver.MirrorReceiver
import com.tvbridge.app.cast.TransportState

class MainActivity:Activity() {
    @Volatile @JvmField var visible=false
    private lateinit var root:FrameLayout
    private lateinit var home:TvHomeView
    internal fun trimUnusedHomeIcons(){if(::home.isInitialized)home.trimUnusedIcons()else LauncherApps.trimUnusedIcons(emptyList())}
    private val weather by lazy { HomeWeather(this) { reading -> if (::home.isInitialized) home.setWeather(reading) } }
    private var livePanel:LivePanel?=null
    private lateinit var fileExporter:FileExporter
    private val updates by lazy{UpdateController(this)}
    private var appsPanel:View?=null
    private var controlQr:ImageView?=null
    private var controlQrLabel:TextView?=null
    private var controlQrDot:View?=null
    private var catalogReceiverRegistered=false
    private val catalogReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.data?.schemeSpecificPart == GeckoPluginBridge.PLUGIN_PACKAGE &&
                (intent.action == Intent.ACTION_PACKAGE_REPLACED || intent.action == Intent.ACTION_PACKAGE_REMOVED)) {
                GeckoPluginBridge.clearRemoteConnection()
            }
            if(intent.action==Intent.ACTION_PACKAGE_REMOVED && intent.getBooleanExtra(Intent.EXTRA_REPLACING,false))return
            val pkg=intent.data?.schemeSpecificPart
            if(pkg==null)LauncherApps.invalidateCatalog()
            else LauncherApps(context).packageChanged(pkg,intent.action==Intent.ACTION_PACKAGE_REMOVED)
            if (::home.isInitialized) home.refreshApps()
        }
    }
    private val clockReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (::home.isInitialized) home.invalidate()
        }
    }
    private val appearanceUi by lazy{AppearanceController(this,{keep->appearanceUpdated(keep)})}
    private val overlayRequest=41
    private val gestureRequest=42
    private var pointerSettingsRequest=0
    private var waitingForGestures=false
    private var pointerSetupDialog:AlertDialog?=null
    private var pointerConnecting=false
    private val startupPrefs by lazy{getSharedPreferences("startup",MODE_PRIVATE)}
    private var screen="home"
    private lateinit var settingsFocus:DpadFocusRecovery
    private val screenSaver by lazy{HomeScreenSaver(this){visible&&hasWindowFocus()&&screen=="home"&&!isCasting&&!NativeUi.isDialogShowing()}}
    private val bootRemotePrompt by lazy{BootRemotePrompt(this,root,
        {visible&&screen=="home"&&!isCasting&&startupDialog?.isShowing!=true&&!NativeUi.isDialogShowing()&&!InstallHandoff.active(this)},
        {if(::home.isInitialized)home.qrBitmap()else null},
        {if(::home.isInitialized)home.appMenuBounds()else null})}
    private var liveOpenGeneration=0
    private var liveOpenPending=false
    private val handler=Handler(Looper.getMainLooper())
    private var networkAddress=""
    private val ticker = object : Runnable {
        override fun run() {
            if (!visible) return
            if (screen == "home" || controlQr != null) updateHome()
            handler.postDelayed(this, if (controlQr != null) 2000L else 5000L)
        }
    }
    private val awaitStorage=object:Runnable{
        override fun run(){
            if(DesktopTakeover.unlocked(this@MainActivity))recreate()
            else handler.postDelayed(this,1000)
        }
    }
    private var refreshCastStatus:(()->Unit)?=null

    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        if(!DesktopTakeover.unlocked(this)){
            showBootWait()
            return
        }
        BootRemotePromptState.start()
        Hub.prepare(this)
        if(intent.getBooleanExtra("from_boot",false))BootReceiver.markArrived(this)
        ApkInstaller.of(this).restore(state);fileExporter=FileExporter(this)
        if(Build.VERSION.SDK_INT>=28){
            window.attributes=window.attributes.apply{
                layoutInDisplayCutoutMode=WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.decorView.systemUiVisibility=5894 or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        root=FrameLayout(this);setContentView(root);settingsFocus=DpadFocusRecovery(root);UiSounds.attach(this)
        val packages=IntentFilter().apply{addAction(Intent.ACTION_PACKAGE_ADDED);addAction(Intent.ACTION_PACKAGE_REMOVED);addAction(Intent.ACTION_PACKAGE_CHANGED);addAction(Intent.ACTION_PACKAGE_REPLACED);addDataScheme("package")}
        if(Build.VERSION.SDK_INT>=33)registerReceiver(catalogReceiver,packages,Context.RECEIVER_NOT_EXPORTED)else registerReceiver(catalogReceiver,packages);catalogReceiverRegistered=true
        val storageApps=IntentFilter(Intent.ACTION_EXTERNAL_APPLICATIONS_AVAILABLE).apply{addAction(Intent.ACTION_EXTERNAL_APPLICATIONS_UNAVAILABLE)}
        Receivers.register(this,catalogReceiver,storageApps,androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        val clockChanges = IntentFilter(Intent.ACTION_TIME_CHANGED).apply {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        Receivers.register(this, clockReceiver, clockChanges, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
        home=TvHomeView(this,{openTelevision()},{showFiles()},{showAppSettings()},::refreshInvite,{BootOpen.done(this);startActivity(Intent(this,BrowserActivity::class.java))})
        root.addView(home,FrameLayout.LayoutParams(-1,-1));updateHome();home.focusFirst()
        root.post{
            if(isFinishing||isDestroyed)return@post
            Hub.activity=this;Hub.start(this){if(!isDestroyed)updateHome()}
            updateHome()
        }
        root.post{
            if(visible&&!isFinishing&&!isDestroyed)RemoteHostService.ensureStarted(this,"main")
        }
        AppThreads.onIo{runCatching{LauncherApps(this).installed()}}
        HomeAppearance.prewarm(this)
        pointerSettingsRequest=state?.getInt("pointerSettingsRequest")?:0
        waitingForGestures=state?.getBoolean("waitingForGestures")?:false
        if(pointerSettingsRequest!=0||waitingForGestures)GlobalPointer.requested=true
        if(intent.getBooleanExtra("pointer_setup",false)){
            intent.removeExtra("pointer_setup")
            root.post{requestGlobalPointer()}
        }
        if(state?.getBoolean("guardDialog")==true)root.post{
            if(isFinishing||isDestroyed)return@post
            showAppSettings()
            desktopButton?.let{button->
                button.viewTreeObserver.addOnGlobalLayoutListener(object:android.view.ViewTreeObserver.OnGlobalLayoutListener{
                    override fun onGlobalLayout(){
                        button.viewTreeObserver.removeOnGlobalLayoutListener(this)
                        if(button===desktopButton&&button.isShown&&!isFinishing&&!isDestroyed){
                            NativeUi.selectControl(button)
                            openGuardDialog()
                        }
                    }
                })
            }
        }else if(intent.getBooleanExtra("open_live",false))root.post{openSelectedLive()}
        else if(state==null&&!intent.getBooleanExtra("show_home",false))scheduleBootApp()
        if(BuildConfig.DEBUG&&intent.getBooleanExtra("preview_connection_hint",false))root.post{showHome();bootRemotePrompt.preview()}
    }
    private var startupDialog:AlertDialog?=null
    private var bootLookupPending=false
    private var bootStability:Runnable?=null
    private var homeReturnKey:String?=null
    private var pausedAtElapsed=-1L
    private var homeEnteredAt=0L
    internal fun onBootSignal(){scheduleBootApp()}

    private fun canOpenBootTarget(apps:LauncherApps,target:String,ticket:Long):Boolean =
        !isFinishing&&!isDestroyed&&visible&&screen=="home"&&!isCasting&&apps.bootApp()==target&&BootOpen.ticket(this)==ticket

    private fun scheduleBootApp(){
        if(!visible||screen!="home"||isCasting||startupDialog?.isShowing==true||bootLookupPending||bootStability!=null)return
        val apps=LauncherApps(this)
        val target=apps.bootApp()?:return
        val ticket=BootOpen.ticket(this)?:return
        queueBootWork(1200L){
            if(!canOpenBootTarget(apps,target,ticket))return@queueBootWork
            bootLookupPending=true
            AppThreads.onIo(onRejected={
                bootLookupPending=false
                if(BootOpen.attempt(this,ticket))scheduleBootApp()
            }){
                val title=runCatching{apps.bootTargetTitle(target)}.getOrNull()
                handler.post{
                    bootLookupPending=false
                    if(canOpenBootTarget(apps,target,ticket)){
                        if(title!=null)showBootCountdown(apps,target,title,ticket)
                        else if(BootOpen.attempt(this,ticket))scheduleBootApp()
                    }
                }
            }
        }
    }

    private fun queueBootWork(delay:Long,action:()->Unit){
        if(bootStability!=null)return
        val task=Runnable{bootStability=null;action()}
        bootStability=task
        handler.postDelayed(task,delay)
    }

    private fun launchBootTarget(apps:LauncherApps,target:String,ticket:Long){
        if(!canOpenBootTarget(apps,target,ticket)||!BootOpen.attempt(this,ticket))return
        val opened=runCatching{
            when(target){
                "module:live"->{showLive();true}
                "module:files"->{showFiles(manual=false);true}
                "module:browser"->{startActivity(Intent(this,BrowserActivity::class.java));true}
                else->apps.launchBootTarget(target)
            }
        }.getOrDefault(false)
        if(opened){
            BootOpen.done(this)
            DesktopRecovery.noteBootTargetOpened(this)
        }else {
            if (BootOpen.failedAttempt(this, ticket)) {
                val kind = if (target.startsWith("module:")) "module" else "app"
                CrashReporter.signal(this, CrashReporter.Signal.BOOT_LAUNCH_FAILED, detail="stage=launch targetKind=$kind")
            } else queueBootWork(2000L){launchBootTarget(apps,target,ticket)}
        }
    }

    private fun showBootCountdown(apps:LauncherApps,target:String,title:String,ticket:Long){
        if(startupDialog?.isShowing==true||!canOpenBootTarget(apps,target,ticket))return
        var seconds=3
        val row=LinearLayout(this).apply{gravity=Gravity.CENTER_VERTICAL}
        val notice=TextView(this).apply{gravity=Gravity.CENTER_VERTICAL;isSingleLine=true;NativeUi.textSize(this,30f);setTextColor(GlassUi.ink(this@MainActivity))}
        row.addView(notice,LinearLayout.LayoutParams(0,dp(32),1f))
        var countdown:AlertDialog?=null
        val cancel=Button(this).apply{text="取消";isAllCaps=false;minWidth=0;minimumWidth=0;minHeight=0;minimumHeight=0;setPadding(0,0,0,0);NativeUi.textSize(this,30f);setTextColor(GlassUi.colors(this@MainActivity));if(Build.VERSION.SDK_INT>=21){backgroundTintList=null;stateListAnimator=null;elevation=0f};background=GlassUi.surface(this);setOnClickListener{BootOpen.done(this@MainActivity);countdown?.dismiss()};NativeUi.touchClicks(this)}
        row.addView(cancel,LinearLayout.LayoutParams(dp(58),dp(32)).apply{leftMargin=dp(12)})
        fun update(){notice.text="${seconds} 秒后打开 $title"}
        update()
        val dialog=NativeUi.show(AlertDialog.Builder(this).setView(row),compact=true)
        countdown=dialog;cancel.requestFocus()
        startupDialog=dialog
        val tick=object:Runnable{override fun run(){
            if(!dialog.isShowing)return
            if(!canOpenBootTarget(apps,target,ticket)){dialog.dismiss();return}
            if(--seconds<=0){
                dialog.dismiss()
                launchBootTarget(apps,target,ticket)
            }else{update();handler.postDelayed(this,1000)}
        }}
        dialog.setOnDismissListener{NativeUi.handleExternalDismiss(dialog);handler.removeCallbacks(tick);if(startupDialog===dialog)startupDialog=null}
        dialog.setOnCancelListener{BootOpen.done(this@MainActivity)}
        handler.postDelayed(tick,1000)
    }
    private fun dp(value:Int)=(value*2*NativeUi.scale(this)).toInt()
    private fun button(parent:LinearLayout,label:String,plain:Boolean=false,action:()->Unit):Button {
        val b=Button(this);if(android.os.Build.VERSION.SDK_INT>=21)b.backgroundTintList=null;if(android.os.Build.VERSION.SDK_INT>=21)b.stateListAnimator=null;if(android.os.Build.VERSION.SDK_INT>=26)b.defaultFocusHighlightEnabled=false;b.text=label;b.isAllCaps=false;NativeUi.textSize(b,30f);AppIcons.bind(b,size=30f);b.minWidth=0;b.minimumWidth=0;b.setPadding(dp(16),0,dp(16),0)
        b.id=View.generateViewId();b.setTextColor(GlassUi.colors(this));b.background=if(plain)GlassUi.settingsRow(b)else GlassUi.surface(b);b.setOnClickListener{action()};NativeUi.touchClicks(b)
        parent.addView(b,LinearLayout.LayoutParams(-2,dp(40)).apply{marginEnd=dp(8)});return b
    }
    private fun isDefaultHome():Boolean=packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),0)?.activityInfo?.packageName==packageName
    private var desktopButton:Button?=null
    private var guardDialog:java.lang.ref.WeakReference<AlertDialog>?=null
    private fun openGuardDialog(){
        guardDialog=java.lang.ref.WeakReference(DesktopTakeover.settings(this))
    }
    private var lastHomeBackMs=0L
    private val homeBackExitDelay=Runnable{showExitDialog()}
    private fun desktopLabel()=TakeoverPolicy.status(this).label
    internal fun desktopConnectionChanged(){
        runOnUiThread {
            if(isDestroyed)return@runOnUiThread
            desktopButton?.let {
                val label=desktopLabel()
                it.setCompoundDrawablesRelative(null,null,NativeUi.trailing(it,label,ink=true),null)
                it.contentDescription="桌面守护，"+label
            }
            DesktopTakeover.refreshStatus(guardDialog?.get()?.takeIf { it.isShowing })
        }
    }
    internal fun openSelectedLive(){showHome();openTelevision()}
    private fun openTelevision(){
        BootOpen.done(this)
        startupDialog?.dismiss()
        showLive()
    }
    private var settingsFocusLabel: String? = null
    private fun showAppSettings(keepDialog:Boolean=false){
        BootOpen.done(this);startupDialog?.dismiss()
        val restoreFocus = settingsFocusLabel.takeIf { screen == "settings" }
        showHome(keepDialog);homeReturnKey=home.focusedKey();screen="settings";home.visibility=View.GONE
        val page=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(48),dp(28),dp(48),dp(28))}
        page.background=GlassUi.backdrop(page)
        appsPanel=page;root.addView(page,FrameLayout.LayoutParams(-1,-1))
        val header=LinearLayout(this).apply{gravity=Gravity.CENTER_VERTICAL}
        page.addView(header,LinearLayout.LayoutParams(-1,dp(48)))
        button(header,"返回"){showHome()}
        header.addView(View(this),LinearLayout.LayoutParams(0,-2,1f))
        val shortcuts=SystemControls.quickActions(this)
        val shortcutWidth=(0 until shortcuts.childCount).sumOf{(shortcuts.getChildAt(it).layoutParams as LinearLayout.LayoutParams).let{p->p.width+p.leftMargin+p.rightMargin}}
        header.addView(shortcuts,LinearLayout.LayoutParams(shortcutWidth,dp(40)))
        val columns=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL}
        page.addView(columns,LinearLayout.LayoutParams(-1,0,1f).apply{topMargin=dp(24)})
        val body=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(22),dp(20),dp(22),dp(20));background=GlassUi.dockGlass(this,GlassUi.PANEL_RADIUS)}
        columns.addView(body,LinearLayout.LayoutParams(0,-1,1f))
        val scroll=ScrollView(this).apply{isVerticalScrollBarEnabled=false;isFillViewport=true;isFocusable=false;isFocusableInTouchMode=false}
        body.addView(scroll,LinearLayout.LayoutParams(-1,-1))
        val rows=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
        scroll.addView(rows,FrameLayout.LayoutParams(-1,-2))
        val detail=FrameLayout(this).apply{tag=NativeUi.CONTROL_DETAIL}
        columns.addView(detail,LinearLayout.LayoutParams(0,-1,1f).apply{leftMargin=dp(20)})
        val qrBox=connectionCard().apply{background=GlassUi.dockGlass(this,28f)}
        detail.addView(qrBox,FrameLayout.LayoutParams(-1,-2,Gravity.TOP))
        val refreshQr=qrBox.findViewWithTag<Button>("refresh-connection")
        NativeUi.registerQrBox(qrBox)
        fun action(parent:LinearLayout,label:String,detail:String="",run:()->Unit):Button=button(parent,label,true,run).apply{
            setOnClickListener{settingsFocusLabel=label;NativeUi.selectControl(this);run()}
            layoutParams=LinearLayout.LayoutParams(-1,NativeUi.settingsRowHeight(this@MainActivity)).apply{bottomMargin=NativeUi.settingsRowGap(this@MainActivity)}
            gravity=Gravity.START or Gravity.CENTER_VERTICAL;setPadding(dp(16),0,dp(16),0);NativeUi.textSize(this,30f)
            setCompoundDrawablesRelative(null,null,NativeUi.trailing(this,detail,ink=true),null)
        }
        fun toggle(parent:LinearLayout,label:String,checked:Boolean,change:(Boolean)->Unit){
            val v=SettingsSwitch(this).apply{text=label;isChecked=checked;NativeUi.textSize(this,30f);setTextColor(GlassUi.colors(this@MainActivity));setPadding(dp(16),0,dp(16),0);background=GlassUi.settingsRow(this);if(Build.VERSION.SDK_INT>=21){backgroundTintList=null;stateListAnimator=null};if(Build.VERSION.SDK_INT>=26)defaultFocusHighlightEnabled=false;setOnCheckedChangeListener{_,on->change(on)};NativeUi.touchClicks(this)}
            parent.addView(v,LinearLayout.LayoutParams(-1,NativeUi.settingsRowHeight(this@MainActivity)).apply{bottomMargin=NativeUi.settingsRowGap(this@MainActivity)})
        }
        val desktop=action(rows,"桌面守护",desktopLabel()){openGuardDialog()}
        action(rows,"桌面背景",HomeAppearance.label(this)){appearanceUi.wallpaper()}
        action(rows,"每行应用数","${HomeAppearance.homeColumns(this)} 个"){appearanceUi.homeColumns()}
        val apps=LauncherApps(this)
        val hiddenApps=apps.hiddenIds().mapNotNull{id->apps.appTitle(id)?.let{id to it}}
        if(hiddenApps.isNotEmpty())action(rows,"恢复隐藏应用"){
            val grid=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
            val scroll=ScrollView(this).apply{isVerticalScrollBarEnabled=false;addView(grid)}
            val remaining=hiddenApps.toMutableList()
            val cellWidth=((detail.width-dp(44))/3).coerceAtLeast(dp(54))
            fun render(focusIndex:Int):View?{
                grid.removeAllViews()
                var focus:View?=null
                remaining.chunked(3).forEachIndexed{rowIndex,items->
                    val row=LinearLayout(this)
                    grid.addView(row,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(6)})
                    items.forEachIndexed{column,app->
                        val index=rowIndex*3+column
                        val tile=NativeUi.optionButton(this,app.second,center=true)
                        if(index==focusIndex)focus=tile
                        tile.setOnClickListener{
                            apps.setHidden(app.first,false)
                            home.refreshApps()
                            remaining.remove(app)
                            if(remaining.isEmpty()){
                                grid.removeAllViews()
                                grid.addView(TextView(this).apply{text="没有隐藏的应用";setTextColor(GlassUi.ink(this@MainActivity));NativeUi.textSize(this,30f)})
                            }else render(index.coerceAtMost(remaining.lastIndex))?.requestFocusFromTouch()
                        }
                        row.addView(tile,LinearLayout.LayoutParams(cellWidth,dp(40)).apply{if(column>0)leftMargin=dp(6)})
                    }
                }
                return focus
            }
            val first=render(0)
            val dialog=NativeUi.show(AlertDialog.Builder(this).setTitle("恢复隐藏应用").setView(scroll)
                .setNegativeButton("关闭",null),widthDp=300,initialFocus=first)
            dialog.setOnDismissListener{
                NativeUi.handleExternalDismiss(dialog)
                if(screen=="settings"&&remaining.size!=hiddenApps.size)showAppSettings()
            }
        }
        var castNameButton:Button?=null
        fun castDetail()=CastReceiver.status(this)
        fun refreshCastSetting(){castNameButton?.let{it.setCompoundDrawablesRelative(null,null,NativeUi.trailing(it,castDetail(),ink=true),null)}}
        castNameButton=action(rows,"投屏",castDetail()){
            val options=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL}
            toggle(options,"接收投屏",CastReceiver.isEnabled(this)){enabled->
                CastReceiver.setEnabled(this,enabled,::refreshCastSetting)
                if(enabled && !CastAlerts.requestPermission(this))
                    NativeUi.notice(this,"后台投屏需要通知权限，仍可在 One 前台接收")
            }
            refreshCastStatus=::refreshCastSetting
            val field=TvEditText(android.view.ContextThemeWrapper(this,R.style.FolderInput)).apply{
                hint="接收器名称";isSingleLine=true
                setText(CastReceiver.friendlyName(this@MainActivity))
                setSelectAllOnFocus(true)
                filters=arrayOf(android.text.InputFilter.LengthFilter(20))
                NativeUi.textSize(this,32f);setTextColor(GlassUi.ink(this@MainActivity))
                setHintTextColor(GlassUi.ink(this@MainActivity) and 0x75ffffff)
                gravity=Gravity.CENTER_VERTICAL
                background=GlassUi.surface(this,18f,plain=true,nested=true)
                setPadding(dp(16),dp(8),dp(16),dp(8))
            }
            options.addView(field,LinearLayout.LayoutParams(-1,NativeUi.settingsRowHeight(this)).apply{bottomMargin=NativeUi.settingsRowGap(this@MainActivity)})
            val dialog=NativeUi.show(android.app.AlertDialog.Builder(this).setTitle("投屏").setView(options)
                .setPositiveButton("保存名称",null).setNegativeButton("关闭",null),widthDp=280,initialFocus=options.getChildAt(0))
            dialog.setOnDismissListener{refreshCastStatus=null;NativeUi.handleExternalDismiss(dialog)}
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener{
                val name=field.text.toString().trim()
                if(name.isBlank()){field.error="请输入接收器名称";return@setOnClickListener}
                dialog.dismiss()
                CastReceiver.setFriendlyName(this@MainActivity,name)
                refreshCastSetting()
            }
        }
        var cleanerButton:Button?=null
        cleanerButton=action(rows,"一键清理",SystemCleaner.summary(this)){
            SystemCleaner.settings(this){
                cleanerButton?.let{btn->btn.setCompoundDrawablesRelative(null,null,NativeUi.trailing(btn,SystemCleaner.summary(this),ink=true),null)}
            }
        }
        toggle(rows,"按键音",UiSounds.enabled(this)){UiSounds.setEnabled(this,it)}
        action(rows,"检查更新"){updates.check()}
        val settingsRows=(0 until rows.childCount).map{rows.getChildAt(it)}
        refreshQr.id=View.generateViewId()
        settingsRows.forEach{if(it.id==View.NO_ID)it.id=View.generateViewId()}
        for(index in 0 until shortcuts.childCount){
            val shortcut=shortcuts.getChildAt(index)
            if(shortcut.id==View.NO_ID)shortcut.id=View.generateViewId()
            shortcut.nextFocusDownId=refreshQr.id
        }
        shortcuts.getChildAt(0).nextFocusLeftId=header.getChildAt(0).id
        settingsRows.forEachIndexed{index,row->
            row.nextFocusRightId=refreshQr.id
            row.nextFocusUpId=settingsRows.getOrNull(index-1)?.id?:shortcuts.getChildAt(0).id
            row.nextFocusDownId=settingsRows.getOrNull(index+1)?.id?:row.id
            row.setOnFocusChangeListener{_,focused->if(focused){refreshQr.nextFocusLeftId=row.id;settingsFocusLabel=(row as? TextView)?.text?.toString()}}
        }
        refreshQr.nextFocusUpId=shortcuts.getChildAt(0).id
        refreshQr.nextFocusDownId=refreshQr.id;refreshQr.nextFocusRightId=refreshQr.id
        header.getChildAt(0).nextFocusDownId=desktop.id
        desktopButton=desktop;desktopConnectionChanged()
        val focusTarget=settingsRows.firstOrNull{(it as? TextView)?.text?.toString()==restoreFocus}?:desktop
        focusTarget.post{if(!NativeUi.isDialogShowing())focusTarget.requestFocus()}
    }
    override fun onNewIntent(intent:Intent){super.onNewIntent(intent);setIntent(intent);if(!::root.isInitialized)return
        if(android.os.Build.VERSION.SDK_INT>=22 && intent.hasCategory(Intent.CATEGORY_HOME) &&
            !intent.hasExtra("android.intent.extra.FROM_HOME_KEY") && !intent.hasExtra("show_home") &&
            !intent.hasExtra("from_boot") && pausedAtElapsed>=0 &&
            android.os.SystemClock.elapsedRealtime()-pausedAtElapsed>=500 &&
            referrer?.host=="com.android.systemui" && !DesktopRecovery.screenOffSince(this,pausedAtElapsed))return
        if(BuildConfig.DEBUG&&intent.getBooleanExtra("preview_connection_hint",false)){showHome();handler.post{bootRemotePrompt.preview()};return};if(intent.getBooleanExtra("from_boot",false))BootReceiver.markArrived(this);if(intent.getBooleanExtra("pointer_setup",false)){intent.removeExtra("pointer_setup");requestGlobalPointer();return};if(::home.isInitialized){if(intent.getBooleanExtra("open_live",false))openSelectedLive()else if(intent.getBooleanExtra("show_home",false)||intent.hasCategory(Intent.CATEGORY_HOME)||(intent.action==null&&intent.component?.packageName==packageName)){showHome(resetHome=screen=="home"&&android.os.SystemClock.elapsedRealtime()-homeEnteredAt>800);scheduleBootApp()}else scheduleBootApp()}}
    private fun addresses(): List<String> = ConnectionState.addresses(
        this,
        Hub.server?.port()?.takeIf { it > 0 } ?: 8888
    ) {
        handler.post { if (visible && !isDestroyed) updateHome() }
    }
    private var lastControlQr:android.graphics.Bitmap?=null
    private var lastControlSummary=""
    private var lastControlConnected:Boolean?=null
    private fun connectionCard(title:String="手机连接"):LinearLayout {
        val qrBox=LinearLayout(this).apply{tag=NativeUi.QR_BOX;orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_HORIZONTAL;setPadding(dp(16),dp(16),dp(16),dp(16));background=GlassUi.surface(this,28f)}
        val qrTitleRow=LinearLayout(this).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL}
        val qrDot=View(this).apply{background=GradientDrawable().apply{shape=GradientDrawable.OVAL;setColor(if(home.phoneConnected())0xff4caf50.toInt() else Color.WHITE)}}
        qrTitleRow.addView(qrDot,LinearLayout.LayoutParams(dp(6),dp(6)))
        qrTitleRow.addView(TextView(this).apply{text=title;NativeUi.textSize(this,30f);setTypeface(null,android.graphics.Typeface.BOLD);setTextColor(GlassUi.ink(this@MainActivity))},LinearLayout.LayoutParams(-2,-2).apply{leftMargin=dp(5)})
        qrBox.addView(qrTitleRow,LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(10)});controlQrDot=qrDot
        val qrSize=minOf(dp(160), (resources.displayMetrics.heightPixels*.36f).toInt()).coerceAtLeast(1)
        val qrImage=ImageView(this).apply{setImageBitmap(home.qrBitmap());scaleType=ImageView.ScaleType.FIT_CENTER;background=GradientDrawable().apply{setColor(Color.WHITE);cornerRadius=qrSize*0.08f}}
        qrBox.addView(qrImage,LinearLayout.LayoutParams(qrSize,qrSize));controlQr=qrImage
        val qrLabel=TextView(this).apply{text=home.connectionLineText();gravity=Gravity.CENTER;NativeUi.textSize(this,27f);setTextColor(GlassUi.ink(this@MainActivity));setPadding(0,dp(8),0,dp(8));maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END}
        qrBox.addView(qrLabel);controlQrLabel=qrLabel
        val refreshQr=Button(this).apply{tag="refresh-connection";text="刷新二维码";isAllCaps=false;minWidth=0;minimumWidth=0;minHeight=0;minimumHeight=0;if(android.os.Build.VERSION.SDK_INT>=21){backgroundTintList=null;stateListAnimator=null;elevation=0f};background=GlassUi.surface(this,18f);NativeUi.textSize(this,30f);setTextColor(GlassUi.colors(this@MainActivity));setPadding(dp(12),0,dp(12),0);setOnClickListener{ConnectionState.invalidate();networkAddress="";refreshInvite()};NativeUi.touchClicks(this)}
        qrBox.addView(refreshQr,LinearLayout.LayoutParams(-2,dp(40)))
        return qrBox
    }
    private fun refreshInvite(){
        val server=Hub.server
        if(server==null){
            Hub.retryConnection(this){if(!isDestroyed)updateHome()}
            return
        }
        AppThreads.onPersist {
            val refreshed=server.refreshInvite()
            handler.post{if(!isDestroyed && Hub.server===server){
                updateHome()
                NativeUi.notice(this,if(refreshed)"二维码已刷新，手机需重新扫码连接" else "未能刷新二维码，请重试")
            }}
        }
    }
    private fun updateHome(){
        if(screen=="home")weather.update()
        val state=Hub.connection
        val server=state.server
        val addresses=if(server!=null)addresses()else emptyList()
        if(networkAddress !in addresses)networkAddress=addresses.firstOrNull().orEmpty()
        val payload=if(server!=null&&networkAddress.isNotEmpty())"$networkAddress/#connect=${server.scanSecret()}" else ""
        val notice=when{
            server==null->state.notice
            networkAddress.isEmpty()->"请先连接局域网"
            else->""
        }
        val refresh=(controlQr?.parent as? ViewGroup)?.findViewWithTag<Button>("refresh-connection")
        refresh?.text=if(server==null)"重试手机连接" else "刷新二维码"
        home.update(networkAddress,server?.pin().orEmpty(),payload,notice,server?.hasRecentClient()==true)
        val qr=home.qrBitmap();val summary=home.connectionLineText()
        bootRemotePrompt.refresh()
        if(qr!==lastControlQr){controlQr?.setImageBitmap(qr);lastControlQr=qr}
        if(summary!=lastControlSummary){controlQrLabel?.text=summary;lastControlSummary=summary}
        val connected=home.phoneConnected()
        if(lastControlConnected!=connected){controlQrDot?.background=GradientDrawable().apply{shape=GradientDrawable.OVAL;setColor(if(connected)0xff4caf50.toInt() else Color.WHITE)};lastControlConnected=connected}
    }
    internal fun returnToOneHome():Boolean {
        if(!visible||screen=="home"&&!isCasting)return false
        NativeUi.dismissDialogs()
        showHome()
        return true
    }
    fun showHome(keepDialog:Boolean=false,resetHome:Boolean=false){home.focusMemoryFrozen=true;screenSaver.input();liveOpenGeneration++;liveOpenPending=false;appsPanel?.let{root.removeView(it)};appsPanel=null;desktopButton=null;controlQr=null;controlQrLabel=null;controlQrDot=null;lastControlQr=null;lastControlSummary="";if(!keepDialog&&startupDialog?.isShowing!=true)NativeUi.dialogCommand("back");if(screen!="home")homeEnteredAt=android.os.SystemClock.elapsedRealtime();screen="home";stopCastIfActive();livePanel?.stop();livePanel?.let{root.removeView(it)};livePanel=null;home.visibility=View.VISIBLE;home.refreshAppearance();home.refreshApps();if(resetHome){homeReturnKey=null;home.resetToInitial()}else{val key=homeReturnKey;homeReturnKey=null;if(key!=null&&key!="控制中心")home.focusKey(key)else home.focusFirst()};handler.post{home.focusMemoryFrozen=false};window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);weather.refreshIfMissing();updateHome();if(HomeAppearance.mode(this)=="bing")HomeAppearance.refreshBingIfStale(this){if(!isDestroyed){home.refreshAppearance();home.invalidate()}}}
    private var castPanel:LivePanel?=null
    private var castReturnFocus:View?=null
    private var mirrorPanel:MirrorPanel?=null
    private val isCasting get()=castPanel!=null||mirrorPanel!=null

    internal fun showMirror(receiver:MirrorReceiver):Boolean{
        if(!visible||isFinishing||isDestroyed||castPanel!=null)return false
        if(mirrorPanel!=null)return true
        prepareCastOverlay()
        val panel=MirrorPanel(this,receiver,AirPlayReceiver::disconnect)
        mirrorPanel=panel
        root.addView(panel,FrameLayout.LayoutParams(-1,-1))
        panel.requestFocus()
        return true
    }

    internal fun updateMirrorSize(width:Int,height:Int){mirrorPanel?.videoSize(width,height)}
    internal fun mirrorFirstFrame(){mirrorPanel?.firstFrame()}

    internal fun closeMirror(){
        val panel=mirrorPanel?:return
        mirrorPanel=null
        root.removeView(panel)
        restoreCastOverlay(restore=true)
    }

    private fun prepareCastOverlay(){
        castReturnFocus=currentFocus
        startupDialog?.dismiss()
        NativeUi.dismissDialogs()
        livePanel?.pause()
        livePanel?.releaseInBackground()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    internal fun showCast(request:CastReceiver.SurfaceRequest):Boolean{
        if(!visible||isFinishing||isDestroyed||mirrorPanel!=null||!CastReceiver.isCurrent(request))return false
        val state=request.session.state
        if(state!=TransportState.TRANSITIONING&&state!=TransportState.PLAYING&&state!=TransportState.PAUSED_PLAYBACK)return false
        val player=CastReceiver.playerPort()?.player?:return false
        val panel=castPanel?:run{
            prepareCastOverlay()
            LivePanel(this,Hub.live,{CastReceiver.stopSession()},onCastInterrupted={CastReceiver.stopSession()},castOnly=true)
                .also{castPanel=it;root.addView(it,FrameLayout.LayoutParams(-1,-1))}
        }
        panel.playCast(player,LiveChannel("cast",request.title?:"投屏","投屏",listOf(request.uri)))
        panel.requestFocus()
        return true
    }

    internal fun closeCast(restore:Boolean=true){
        val panel=castPanel?:return
        castPanel=null
        panel.stop()
        root.removeView(panel)
        restoreCastOverlay(restore)
    }

    private fun restoreCastOverlay(restore:Boolean){
        val previous=castReturnFocus
        castReturnFocus=null
        if(restore&&visible&&!isDestroyed){
            resumeLivePanel()
            if(previous?.isShown==true)previous.requestFocus()
            if(screen=="home"&&currentFocus==null)home.focusFirst()
        }
    }

    private fun stopCastIfActive(){
        if(mirrorPanel!=null)AirPlayReceiver.disconnect()
        if(castPanel!=null){CastReceiver.stopSession();closeCast(restore=false)}
    }

    fun showLive(autoPlay:Boolean=true){
        if(!Hub.live.isLoaded){
            if(!liveOpenPending){
                liveOpenPending=true
                val generation=++liveOpenGeneration
                NativeUi.notice(this,"正在加载节目单")
                Hub.live.whenLoaded{
                    if(generation==liveOpenGeneration){liveOpenPending=false;if(visible&&!isDestroyed)showLive(autoPlay)}
                }
            }
            return
        }
        startupDialog?.dismiss()
        val previous=if(autoPlay)Hub.live.resumeChannel()else null
        if(autoPlay&&previous==null){showLiveSetup();return}
        if(screen=="live")return
        if(screen!="home"){showHome()}
        homeReturnKey=home.focusedKey()
        home.visibility=View.GONE
        screen="live"
        livePanel=LivePanel(this,Hub.live,{showHome()},noSources={showLiveSetup()},onCastInterrupted={CastReceiver.stopSession()});root.addView(livePanel,FrameLayout.LayoutParams(-1,-1))
        if(autoPlay&&previous!=null)livePanel?.play(previous,false)
    }
    private fun showLiveSetup(){
        showHome();home.visibility=View.GONE;screen="liveSetup"
        val setup=FrameLayout(this).apply{background=GlassUi.backdrop(this)}
        val header=LinearLayout(this).apply{gravity=Gravity.CENTER_VERTICAL}
        button(header,"返回"){showHome()}
        setup.addView(header,FrameLayout.LayoutParams(-2,dp(48),Gravity.TOP or Gravity.START).apply{leftMargin=dp(48);topMargin=dp(28)})
        val card=connectionCard("手机连接，导入直播源")
        setup.addView(card,FrameLayout.LayoutParams(dp(360),-2,Gravity.CENTER))
        appsPanel=setup;root.addView(setup,FrameLayout.LayoutParams(-1,-1))
        card.findViewWithTag<View>("refresh-connection")?.requestFocus()
    }
    fun appsUpdated(){home.refreshApps()}
    private fun resumeLivePanel(){
        resumeLiveEntry()
        livePanel?.resume()
    }
    fun hasRemotePopup()=castPanel?.hasRemotePopup==true||livePanel?.hasRemotePopup==true
    fun appearanceUpdated(keepDialog:Boolean=false){if(!keepDialog)NativeUi.dismissBackgroundDialogs();home.refreshAppearance();if(screen=="control"||screen=="settings")showAppSettings(keepDialog=true)else root.invalidate();HomeAppearance.prewarm(this)}
    fun playChannel(id:String):Boolean{if(!Hub.live.isLoaded)return false;val channel=Hub.live.findChannel(id)?:return false;stopCastIfActive();showLive(false);livePanel?.play(channel,true);return true}
    private fun isInSettings(view:View):Boolean{var current:View?=view;while(current!=null){if(current===appsPanel)return true;current=current.parent as? View};return false}
    private fun moveSettingsFocus(cmd:String):Boolean{
        val panel=appsPanel?:return false
        return NativeUi.pressKey(panel,cmd)
    }
    private fun ensureSettingsFocus(){
        if(screen!="settings")return
        val focus=currentFocus
        if(focus!=null&&isInSettings(focus)){
            return
        }
        desktopButton?.requestFocusFromTouch()
    }
    fun weatherCityChanged(){if(!isFinishing&&!isDestroyed&&::home.isInitialized)weather.reload()}

    fun command(cmd:String,value:String,code:Int=RemoteNavigation.keyCode(cmd)):Boolean {
        screenSaver.input()
        if(bootRemotePrompt.input()&&cmd=="back")return true
        if(code!=0)NativeUi.dialogCommand(cmd)?.let{return it}
        val panelKey=code in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER||code==KeyEvent.KEYCODE_MENU
        if(isCasting && cmd.startsWith("live"))return false
        mirrorPanel?.let{
            if(cmd.startsWith("video"))return false
            if(cmd=="back"){it.back();return true}
            if(panelKey)return it.handleKey(code)
        }
        castPanel?.let{
            if(cmd=="back"){if(!it.back())CastReceiver.stopSession();return true}
            if(cmd in setOf("videoToggle","videoPause","videoBack","videoForward"))return false
            if(it.command(cmd,value))return true
            if(cmd.startsWith("video"))return false
            if(panelKey)return it.handleKey(code)
        }
        BrowserActivity.active?.let{if(it.remoteCommand(cmd,value))return true}
        if(cmd=="inputText")return NativeUi.inputDialogText(value)?:RemoteText.insert(currentFocus,value)
        if(NativeUi.isDialogShowing())return false
        if(cmd=="filesOpen"){showFiles();return true}
        if(cmd=="remoteSettings"){systemRemote();return true}
        if(cmd=="liveOpen"){openTelevision();return true};if(cmd=="livePlay")return playChannel(value)
        if(screen=="live"&&livePanel?.command(cmd,value)==true)return true
        if(screen=="live"&&panelKey&&livePanel?.handleKey(code)==true)return true
        if(cmd=="menu"&&screen=="home"){if(!home.handleKey(KeyEvent.KEYCODE_MENU))showAppSettings();return true}
        if(cmd=="back"){
            if(screen!="home"||!home.handleKey(KeyEvent.KEYCODE_BACK))onBackPressed()
            return true
        }
        if(code !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER)return false
        if(screen=="settings")ensureSettingsFocus()
        if(screen=="home" && cmd!="ok")return home.handleKey(code)||NativeUi.move(root,cmd)
        if(screen=="settings" && moveSettingsFocus(cmd))return true
        if(screen!="settings" && cmd!="ok" && NativeUi.pressKey(root,cmd))return true
        return RemoteNavigation.press(code,true,::dispatchKeyEvent)
    }
    private fun requestGlobalPointer(){
        if(pointerConnecting||pointerSettingsRequest!=0||pointerSetupDialog?.isShowing==true)return
        GlobalPointer.requested=true
        when{
            PointerGestures.ready || (Hub.adb.ready&&GlobalPointer.permitted(this))->showGlobalPointer()
            Build.VERSION.SDK_INT<24->requestAdbPointer()
            else->{
                val dialog=NativeUi.show(AlertDialog.Builder(this).setTitle("启用全局光标")
                    .setMessage("在系统无障碍设置中开启「One 光标遥控」，返回后即可在其他应用中点击和滚动。")
                    .setPositiveButton("去授权"){_,_->openPointerSettings(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),gestureRequest)}
                    .setNeutralButton("使用 ADB"){_,_->requestAdbPointer()}
                    .setNegativeButton("取消"){_,_->GlobalPointer.requested=false})
                pointerSetupDialog=dialog
                dialog.setOnCancelListener{GlobalPointer.requested=false}
                dialog.setOnDismissListener{NativeUi.handleExternalDismiss(dialog);pointerSetupDialog=null}
            }
        }
    }
    private fun openPointerSettings(intent:Intent,request:Int){
        pointerSettingsRequest=request
        try{startActivityForResult(intent,request)}catch(_:RuntimeException){
            pointerSettingsRequest=0
            NativeUi.notice(this,if(request==gestureRequest)"此设备无法打开无障碍设置，可选择使用 ADB" else "请在系统设置中允许 One 显示悬浮窗")
        }
    }
    private fun requestAdbPointer(){
        if(!GlobalPointer.permitted(this)){
            openPointerSettings(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,android.net.Uri.parse("package:$packageName")),overlayRequest)
            return
        }
        if(Hub.adb.ready){showGlobalPointer();return}
        pointerConnecting=true
        AppThreads.onIo(onRejected={pointerConnecting=false;NativeUi.notice(this,"任务繁忙，请稍后重试")}){
            val connected=Hub.adb.connect(Hub.adb.port())
            runOnUiThread{
                pointerConnecting=false
                if(isFinishing||isDestroyed||!GlobalPointer.requested)return@runOnUiThread
                if(connected||PointerGestures.ready)showGlobalPointer() else NativeUi.notice(this,Hub.adb.message)
            }
        }
    }
    private fun showGlobalPointer(){
        waitingForGestures=false
        try{
            RemoteHostService.ensureStarted(this,"pointer")
            if(!GlobalPointer.show(this))NativeUi.notice(this,"无法显示光标，请检查光标授权")
        }catch(_:RuntimeException){NativeUi.notice(this,"无法开启全局光标")}
    }
    internal fun onPointerServiceConnected(){
        if(waitingForGestures&&GlobalPointer.requested&&visible&&!isDestroyed&&!isFinishing)showGlobalPointer()
    }
    private fun pointerSettingsReturned(request:Int){
        pointerSettingsRequest=0
        if(!GlobalPointer.requested)return
        if(request==overlayRequest){
            if(GlobalPointer.permitted(this))requestAdbPointer() else NativeUi.notice(this,"ADB 光标需要悬浮窗权限")
            return
        }
        if(PointerGestures.ready){showGlobalPointer();return}
        val service=ComponentName(this,PointerGestures::class.java)
        val enabled=Settings.Secure.getString(contentResolver,Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        waitingForGestures=enabled.split(':').any{ComponentName.unflattenFromString(it)==service}
        if(!waitingForGestures)NativeUi.notice(this,"尚未启用「One 光标遥控」")
    }
    private var remoteConnecting=false
    private fun systemRemote(){
        if(Hub.adb.ready){NativeUi.notice(this,"手机遥控已就绪");return}
        if(remoteConnecting)return
        remoteConnecting=true
        AppThreads.onNet(onRejected={remoteConnecting=false;NativeUi.notice(this,"任务繁忙，请稍后重试")}){val ok=Hub.adb.connect(Hub.adb.port());runOnUiThread{
            remoteConnecting=false
            if(!isFinishing&&!isDestroyed)NativeUi.notice(this,if(ok)"ADB 系统遥控已连接" else Hub.adb.message)
        }}
    }
    private fun previewFile(file:File){
        if(file.extension.lowercase() in listOf("jpg","jpeg","png","webp","gif","bmp")){
            AppThreads.onIo{
                val options=android.graphics.BitmapFactory.Options().apply{inJustDecodeBounds=true}
                android.graphics.BitmapFactory.decodeFile(file.absolutePath,options)
                options.inSampleSize=1;while(options.outWidth/options.inSampleSize>1920||options.outHeight/options.inSampleSize>1080)options.inSampleSize*=2
                options.inJustDecodeBounds=false
                val bitmap=try{android.graphics.BitmapFactory.decodeFile(file.absolutePath,options)}catch(_:OutOfMemoryError){null}
                runOnUiThread{if(isFinishing||isDestroyed){bitmap?.recycle();return@runOnUiThread};if(bitmap==null){NativeUi.notice(this,"无法预览此图片");return@runOnUiThread}
                    val image=ImageView(this).apply{setImageBitmap(bitmap);adjustViewBounds=true;maxHeight=dp(260);scaleType=ImageView.ScaleType.FIT_CENTER;minimumHeight=dp(220)}
                    val dialog=NativeUi.show(AlertDialog.Builder(this).setTitle(file.name).setView(image).setPositiveButton("关闭",null))
                    dialog.setOnDismissListener{NativeUi.handleExternalDismiss(dialog);image.setImageDrawable(null);bitmap.recycle()}
                }
            }
        }else{showLive(false);livePanel?.play(LiveChannel("cast",file.name,"文件",listOf(android.net.Uri.fromFile(file).toString())),true)}
    }
    private fun installApk(file:File){ApkInstaller.of(this).request(file)}
    private fun showFiles(manual:Boolean=true){
        if(manual)BootOpen.done(this)
        val receivedDir=File(filesDir,"received").apply{if(!isDirectory)mkdirs()}
        data class Item(val file:File,val size:Long,val modified:Long)
        var files=emptyList<Item>()
        var filesDialog:AlertDialog?=null
        var scanning=false
        var dirty=false
        fun refreshFiles(){
            val dialog=filesDialog?.takeIf{it.isShowing}?:return
            if(scanning){dirty=true;return}
            scanning=true
            AppThreads.onIo(onRejected={scanning=false;handler.postDelayed({refreshFiles()},300)}){
                val updated=receivedDir.listFiles{f->f.isFile&&TransferFiles.visible(f.name)}.orEmpty()
                    .map{Item(it,it.length(),it.lastModified())}.sortedByDescending{it.modified}
                val labels=updated.map{"${it.file.name}  (${it.size/1024} KB)"}
                handler.post{
                    scanning=false
                    if(!dialog.isShowing)return@post
                    if(dirty){dirty=false;refreshFiles();return@post}
                    if(updated==files)return@post
                    files=updated
                    NativeUi.refreshListItems(dialog,labels)
                }
            }
        }
        val fileObserver=object:android.os.FileObserver(receivedDir.path,android.os.FileObserver.CREATE or android.os.FileObserver.CLOSE_WRITE or android.os.FileObserver.MOVED_TO or android.os.FileObserver.DELETE or android.os.FileObserver.MOVED_FROM){
            override fun onEvent(event:Int,path:String?){if(path==null||TransferFiles.visible(path))handler.post{refreshFiles()}}
        }
        filesDialog=NativeUi.show(AlertDialog.Builder(this).setTitle("收到的文件").setNegativeButton("关闭",null),maxListHeightDp=240,listItems=emptyList(),onListItem=onListItem@{which->val file=files.getOrNull(which)?.file?:return@onListItem
            val extension=file.extension.lowercase()
            val options=(if(extension in listOf("jpg","jpeg","png","webp","gif","bmp","mp4","mkv","webm","mov","m4v","ts"))listOf("预览")else emptyList())+(if(extension in listOf("jpg","jpeg","png","webp","gif","bmp"))listOf("设为桌面背景")else emptyList())+(if(extension=="apk")listOf("安装 APK")else emptyList())+(if(extension in listOf("m3u","m3u8","txt","json","csv","pls","xspf"))listOf("导入直播节目单")else emptyList())+listOf("保存到下载","删除")
            NativeUi.show(AlertDialog.Builder(this).setTitle(file.name).setNegativeButton("关闭",null),listItems=options,onListItem={index->when(options[index]){
                "预览"->previewFile(file)
                "安装 APK"->installApk(file)
                "设为桌面背景"->AppThreads.onIo{val error=try{HomeAppearance.importImage(this,file.inputStream());null}catch(_:OutOfMemoryError){"图片尺寸过大"}catch(e:Throwable){e.message?:"背景导入失败"};runOnUiThread{if(isFinishing||isDestroyed)return@runOnUiThread;if(error==null){appearanceUpdated();NativeUi.notice(this,"背景已更新")}else NativeUi.notice(this,error)}}
                "保存到下载"->fileExporter.request(file)
                "导入直播节目单"->AppThreads.onIo{
                    val ok=Hub.live.importFile(file)
                    val message=if(ok)"节目单已导入" else Hub.live.lastMessage
                    runOnUiThread{if(!isFinishing&&!isDestroyed)NativeUi.notice(this,message)}
                }
                else->NativeUi.show(AlertDialog.Builder(this).setMessage("确认删除？").setPositiveButton("删除"){_,_->if(!file.delete()&&file.exists())NativeUi.notice(this,"无法删除文件") else if(filesDialog?.isShowing==true)refreshFiles() else showFiles()}.setNegativeButton("取消",null))
            }})
        })
        filesDialog?.setOnDismissListener{dialog->
            (dialog as? AlertDialog)?.let(NativeUi::handleExternalDismiss)
            fileObserver.stopWatching()
        }
        fileObserver.startWatching()
        refreshFiles()
    }
    override fun onActivityResult(request:Int,result:Int,data:Intent?){super.onActivityResult(request,result,data);if(!::root.isInitialized)return;if(request==overlayRequest||request==gestureRequest){pointerSettingsReturned(request);return};if(ApkInstaller.attached(this)?.onResult(request)==true)return;if(request==20){desktopConnectionChanged();return};if(request==52){if(::home.isInitialized)home.refreshApps();return}}
    internal fun exportFile(file:java.io.File){fileExporter.request(file)}
    override fun onRequestPermissionsResult(request:Int,permissions:Array<out String>,results:IntArray){
        super.onRequestPermissionsResult(request,permissions,results)
        if(request==CastAlerts.REQUEST){
            refreshCastStatus?.invoke()
            if(CastAlerts.delivery(this)==CastAlerts.Delivery.FOREGROUND)
                NativeUi.notice(this,"未开启通知，投屏时请保持 One 在前台")
        }else if(::fileExporter.isInitialized)fileExporter.onPermissionResult(request,results)
    }
    override fun dispatchKeyEvent(event:KeyEvent):Boolean = if(!::root.isInitialized)super.dispatchKeyEvent(event) else com.tvbridge.browserui.RemotePress.shared.consume(event,DesktopGuardService::checkKeyDelivery) || dispatchOneKey(event)
    private fun dispatchOneKey(event:KeyEvent):Boolean {
        if(screen=="settings"&&settingsFocus.recover(event))return true
        mirrorPanel?.let{
            if(event.action==KeyEvent.ACTION_DOWN&&it.handleKey(event.keyCode))return true
            return super.dispatchKeyEvent(event)
        }
        castPanel?.let{
            if(event.action==KeyEvent.ACTION_DOWN&&it.handleKey(event.keyCode,event.repeatCount))return true
            return super.dispatchKeyEvent(event)
        }
        if(event.action==KeyEvent.ACTION_DOWN&&event.keyCode!=KeyEvent.KEYCODE_UNKNOWN){
            val closed=bootRemotePrompt.input()
            if(closed&&event.keyCode==KeyEvent.KEYCODE_BACK){screenSaver.input();return true}
        }
        if(screen=="home"&&::home.isInitialized&&home.consumeMenuConfirm(event))return true
        UiSounds.key(this,event)
        if(event.action==KeyEvent.ACTION_DOWN&&screen=="home"&&::home.isInitialized&&home.handleKey(event.keyCode))return true
        if(event.action==KeyEvent.ACTION_DOWN&&event.repeatCount==0&&screen=="home"&&event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER)&&::home.isInitialized&&home.visibility==View.VISIBLE){
            home.ensureFocus()
        }
        if(event.action==KeyEvent.ACTION_DOWN&&screen=="home"&&event.keyCode==KeyEvent.KEYCODE_SETTINGS){showAppSettings();return true}
        if(event.action==KeyEvent.ACTION_DOWN&&screen=="home"&&event.keyCode==KeyEvent.KEYCODE_MENU){showAppSettings();return true}
        if(event.action==KeyEvent.ACTION_DOWN&&screen=="live"&&livePanel?.handleKey(event.keyCode,event.repeatCount)==true)return true
        val result=super.dispatchKeyEvent(event)
        return result
    }
    private fun exitOne(){DesktopTakeover.cancel(this);DesktopGuardService.allowStockLauncher();runCatching{startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))};if(Build.VERSION.SDK_INT>=21)finishAndRemoveTask()else finish()}
    private fun showExitDialog(){if(!visible||isFinishing||isDestroyed)return;NativeUi.show(AlertDialog.Builder(this).setMessage("退出One？").setPositiveButton("退出"){_,_->exitOne()}.setNegativeButton("继续使用",null))}
    override fun onBackPressed(){if(!::root.isInitialized)return;mirrorPanel?.let{it.back();return};if(castPanel!=null){if(castPanel?.back()!=true)CastReceiver.stopSession();return};when(screen){"settings","control","liveSetup"->showHome();"live"->if(livePanel?.back()!=true)showHome();else->if(!isDefaultHome()&&!DesktopTakeover.wanted(this)){
        val now=System.currentTimeMillis()
        if(now-lastHomeBackMs<500){handler.removeCallbacks(homeBackExitDelay);lastHomeBackMs=0;exitOne()}
        else{lastHomeBackMs=now;handler.removeCallbacks(homeBackExitDelay);handler.postDelayed(homeBackExitDelay,500)}
    }}}
    override fun onSaveInstanceState(state:Bundle){super.onSaveInstanceState(state);if(!::root.isInitialized)return;if(screen=="settings"&&guardDialog?.get()?.isShowing==true){state.putBoolean("guardDialog",true)};ApkInstaller.attached(this)?.save(state);state.putInt("pointerSettingsRequest",pointerSettingsRequest);state.putBoolean("waitingForGestures",waitingForGestures)}
    internal fun remoteInputReceived(){bootRemotePrompt.input()}
    override fun onUserInteraction(){super.onUserInteraction();if(!::root.isInitialized)return;screenSaver.input();bootRemotePrompt.interaction()}
    override fun onResume(){super.onResume();if(!::root.isInitialized){handler.post(awaitStorage);return};LauncherApps.refreshIfStale();InstallHandoff.acknowledgeSelfUpdate(this);screenSaver.resume();Hub.activity=this;GlassUi.invalidateScene();DesktopTakeover.recover(this);ApkInstaller.of(this).apply{onResume();checkInstallStatus()};visible=true;refreshCastStatus?.invoke();if(PointerGestures.ready)onPointerServiceConnected();resumeHomeFront();if(::home.isInitialized&&screen=="home"){home.refreshApps();home.focusFirst()};if(::home.isInitialized){handler.removeCallbacks(ticker);handler.post(ticker)};if(!isCasting)resumeLivePanel()else castPanel?.resume();if(!AirPlayReceiver.presentPending(this))CastReceiver.presentPending(this);if(screen=="home")scheduleBootApp();bootRemotePrompt.resume();SystemControls.resumeSettingsFallback(this);if(!RemoteHostService.running)root.post{if(visible&&!isFinishing&&!isDestroyed)RemoteHostService.ensureStarted(this,"resume")}}
    override fun onPostResume() {
        super.onPostResume()
        if(!::root.isInitialized)return
        if (SystemClock.elapsedRealtime() < 180000) onBootSignal()
        CrashReporter.flush(this)
    }

    fun resumeLiveEntry(){
        if(visible&&!isCasting&&::home.isInitialized&&screen=="liveSetup"&&Hub.live.isLoaded&&Hub.live.resumeChannel()!=null){
            showLive(false)
            livePanel?.command("liveFull","")
        }
    }
    private fun resumeHomeFront(){DesktopTakeover.advance(this,true);SystemControls.homeResumed();DesktopRecovery.setHomeInFront(this,true);if(startupPrefs.getBoolean("boot",false)&&!BootReceiver.arrivedThisBoot(this))BootReceiver.markArrived(this);DesktopGuardService.onOneResumed();desktopConnectionChanged()}
    override fun onPause(){if(!::root.isInitialized){handler.removeCallbacks(awaitStorage);super.onPause();return};pausedAtElapsed=android.os.SystemClock.elapsedRealtime();handler.removeCallbacks(homeBackExitDelay);bootRemotePrompt.pause();screenSaver.pause();ApkInstaller.attached(this)?.onPause();bootStability?.let{handler.removeCallbacks(it)};bootStability=null;startupDialog?.dismiss();visible=false;if(mirrorPanel!=null)AirPlayReceiver.disconnect();DesktopRecovery.setHomeInFront(this,false);DesktopGuardService.onOnePaused();handler.removeCallbacks(ticker);(castPanel?:livePanel)?.pause();super.onPause()}
    override fun onWindowFocusChanged(hasFocus:Boolean){
        super.onWindowFocusChanged(hasFocus)
        if(!hasFocus||!::home.isInitialized||screen!="home"||isCasting)return
        screenSaver.input()
        home.postOnAnimation{
            if(visible&&hasWindowFocus()&&screen=="home"&&!isCasting&&home.isShown&&!NativeUi.isDialogShowing())
                home.ensureFocus()
        }
    }
    override fun onStop(){livePanel?.releaseInBackground();super.onStop()}
    override fun onDestroy(){if(!::root.isInitialized){super.onDestroy();return};bootRemotePrompt.pause();NativeUi.dismissDialogs(this);desktopButton=null;ApkInstaller.attached(this)?.destroy();updates.destroy();runCatching{unregisterReceiver(clockReceiver)};weather.close();if(catalogReceiverRegistered){unregisterReceiver(catalogReceiver);catalogReceiverRegistered=false};handler.removeCallbacksAndMessages(null);stopCastIfActive();livePanel?.stop();if(Hub.activity===this){Hub.activity=null;if(!RemoteHostService.running)Hub.stop()};super.onDestroy()}
}
