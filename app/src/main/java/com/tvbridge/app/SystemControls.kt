package com.tvbridge.app

import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.net.*
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.view.*
import android.widget.*

object SystemControls {
    enum class Kind{Hdmi,DisplayPort,Av,Tuner,Other,Usb}
    data class Input(val id:String,val label:String,val intent:Intent,val kind:Kind=Kind.Other,val connected:Boolean=false,val deviceName:String?=null)
    fun network(context:Context):String {
        val manager=context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if(Build.VERSION.SDK_INT>=23&&manager!=null)runCatching{
            val active=manager.activeNetwork?.let{manager.getNetworkCapabilities(it)}
            if(active!=null){
                val networks=if(active.hasTransport(NetworkCapabilities.TRANSPORT_VPN)&&
                    !active.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)&&!active.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)){
                    manager.allNetworks.filter{manager.getNetworkInfo(it)?.isConnected==true}.mapNotNull{manager.getNetworkCapabilities(it)}
                }else listOf(active)
                if(networks.any{it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)})return "有线网络"
                if(networks.any{it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)})return "Wi-Fi"
                if(networks.any{it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)})return "移动网络"
            }
        }
        val info=runCatching{manager?.activeNetworkInfo}.getOrNull()
        return when{info?.isConnected!=true->"未连接";info.type==ConnectivityManager.TYPE_WIFI->"Wi-Fi";info.type==ConnectivityManager.TYPE_ETHERNET->"有线网络";info.type==ConnectivityManager.TYPE_MOBILE->"移动网络";else->"网络已连接"}
    }
    private val fengOsPanel=ComponentName("cn.formovie.fengos.settings","cn.formovie.fengos.settings.ui.activity.MainActivity")
    private fun fengOsSettings(context:Context)=Intent(Intent.ACTION_MAIN).setComponent(fengOsPanel).takeIf{resolves(context,it)}
    private val xiaomiSettingsComponent=ComponentName("com.xiaomi.mitv.settings","com.xiaomi.mitv.settings.entry.MainActivity")
    private fun xiaomiPopupIntent(context:Context):Intent?{
        val intent=Intent("com.xiaomi.intent.action.show.globalsetting").setPackage("com.xiaomi.mitv.settings")
        val receiver=runCatching{context.packageManager.queryBroadcastReceivers(intent,0)}.getOrNull().orEmpty()
            .mapNotNull{it.activityInfo}.firstOrNull{it.exported&&it.enabled&&it.applicationInfo?.enabled==true&&(it.permission.isNullOrEmpty()||context.checkCallingOrSelfPermission(it.permission)==PackageManager.PERMISSION_GRANTED)}
        if(receiver==null)return null
        intent.component=ComponentName(receiver.packageName,receiver.name)
        return intent
    }
    private val haierSettingsPanel=ComponentName("com.haier.tv.menusetting.ui","com.haier.tv.menusetting.ui.SettingsService")
    private fun smartisanSettings(context:Context):Intent? = runCatching {
        val intent=Intent(Settings.ACTION_SETTINGS)
        val info=context.packageManager.resolveActivity(intent,PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
        if(info?.name?.startsWith("com.smartisan.settings.")==true&&info.exported&&info.enabled&&info.applicationInfo.enabled)
            intent.setComponent(ComponentName(info.packageName,info.name)) else null
    }.getOrNull()
    private var settingsFallback:Intent?=null
    private var settingsRest:List<Intent> = emptyList()
    private var settingsArmedAt=0L
    private var settingsCoveredAt=0L
    fun coveredByStockHome(){
        val now=SystemClock.uptimeMillis()
        if(settingsRest.isNotEmpty()&&now-settingsArmedAt<=2500L)settingsCoveredAt=now
    }
    private fun openChained(activity:Activity,options:List<Intent>,fallback:Intent?=null){
        settingsFallback=fallback
        val (opened,rest)=openRest(activity,options)
        settingsRest=rest
        settingsArmedAt=SystemClock.uptimeMillis()
        settingsCoveredAt=0L
        if(!opened){
            settingsFallback=null;settingsRest=emptyList()
            if(fallback==null||!runCatching{activity.sendBroadcast(fallback)}.isSuccess)NativeUi.notice(activity,"系统未提供此入口")
        }
    }
    fun openSettings(activity:Activity){
        openChained(activity,listOfNotNull(
            fengOsSettings(activity),ChanghongSettings.intent(activity),
            Intent("com.xiaomi.mitv.settings.SETTINGS").setComponent(xiaomiSettingsComponent),
            Intent("com.haier.settings.intent.action.SettingsService").setComponent(haierSettingsPanel).putExtra("command",0),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.haier.tv.menusetting","com.haier.tv.menusetting.RootActivity")),
            smartisanSettings(activity),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.konka.tvsettings","com.konka.settingcenter.settings.view.MainSettingsActivity")),
            Intent(Settings.ACTION_SETTINGS).setComponent(ComponentName("com.android.tv.settings","com.hisense.systemsettings.MainActivity")),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.stv.globalsetting","com.stv.globalsetting.activity.SettingActivity")),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.stv.t2.globalsetting","com.stv.t2.globalsetting.GlobalSettingActivity")),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.skyworthdigital.settings","com.skyworthdigital.settings.activity.MainActivity")),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.baofengtv.settings","com.baofengtv.settings.MainActivity")),
            Intent(Intent.ACTION_MAIN).addCategory("android.intent.category.LEANBACK_SETTINGS").setComponent(ComponentName("com.amazon.tv.launcher","com.amazon.tv.launcher.ui.MainSettingsActivity")),
            Intent(Settings.ACTION_SETTINGS),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.konka.systemsetting","com.konka.systemsetting.MainActivity")),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.android.settings","com.asu.settings.TvMainActivity")),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.tcl.settings","com.tcl.settings.ui.MainActivity")),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.tcl.settings","com.tcl.settings.MainActivity")),
            tclMs901Settings(activity),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.pptv.setting","com.pptv.setting.root.SettingsActivity")),
            Intent(Intent.ACTION_VIEW,android.net.Uri.parse("Settings://com.xgimi.misckey.main/mainPage")),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.android.newsettings","com.xgimi.newsettings.mock.MockActivity")),
            Intent(Intent.ACTION_VIEW,android.net.Uri.parse("tvsetting://com.huawei.homevision.settings/main")),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.helios.setting","com.helios.activity.StartActivity")),
            Intent("com.xgimi.settings.SETTINGS").setComponent(xgimiSettingsService).putExtra("data","Settings://com.xgimi.misckey.main/mainPage").putExtra("packageName","com.xgimi.misckey").putExtra("unlocked",false),
            Intent("com.konka.settings.action.SETTING_MAIN_VIEW").setComponent(konkaSettingsService)),xiaomiPopupIntent(activity))
    }
    fun resumeSettingsFallback(context:Context){
        val age=SystemClock.uptimeMillis()-settingsArmedAt
        val soon=age<=800L||(settingsCoveredAt>=settingsArmedAt&&age<=2500L)
        if(settingsRest.isNotEmpty()&&soon){
            val (opened,rest)=openRest(context,settingsRest)
            if(opened){
                settingsRest=rest
                settingsArmedAt=SystemClock.uptimeMillis()
                settingsCoveredAt=0L
                return
            }
        }
        settingsRest=emptyList()
        val intent=settingsFallback
        settingsFallback=null
        if(intent==null||age>800L)return
        runCatching{context.sendBroadcast(intent)}
    }
    private fun tclMs901Settings(context:Context):Intent?{
        val main=ComponentName("com.tcl.mstar.settings","com.tcl.mstar.settings.TclSettings")
        val net=ComponentName("com.tcl.mstar.settings","com.tcl.mstar.settings.NetworkSettingsActivity")
        val both=listOf(main,net).all{runCatching{context.packageManager.getActivityInfo(it,0)}.getOrNull()?.let{a->a.exported&&a.enabled}==true}
        return if(both)Intent(Intent.ACTION_MAIN).setComponent(main)else null
    }

    fun networkIntents(context:Context):List<Intent> {
        val wired=network(context)=="有线网络"
        val seen=mutableSetOf<String>()
        return listOfNotNull(
            Intent("com.letv.setting.NETWORK").setComponent(ComponentName("com.stv.globalsetting","com.stv.globalsetting.activity.NetworkActivity")),
            fengOsSettings(context)?.let{Intent(Settings.ACTION_WIFI_SETTINGS).setPackage(fengOsPanel.packageName)},
            ChanghongSettings.intent(context,ChanghongSettings.NETWORK),
            Intent(if(wired)"com.xiaomi.mitv.settings.ETHERNET_SETTINGS"else "com.xiaomi.mitv.settings.WIFI_SETTINGS").setPackage("com.xiaomi.mitv.settings"),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.android.tv.settings","com.android.tv.settings.connectivity.NetworkActivity")),
            Intent("com.pptv.intent.action.WIFI_ACTIVITY").setComponent(ComponentName("com.pptv.setting","com.pptv.setting.wifi.WifiWorkActivity")),
            Intent(if(wired)Settings.ACTION_WIRELESS_SETTINGS else Settings.ACTION_WIFI_SETTINGS),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.tcl.settings","com.tcl.settings.ui.MainActivity")),
            Intent("heliossetting.action.applaunch").setComponent(ComponentName("com.helios.setting","com.helios.activity.StartActivity")).putExtra("Data","page=network"),
            Intent(Intent.ACTION_MAIN).setComponent(ComponentName("com.helios.setting","com.helios.activity.StartActivity")),
            Intent(Settings.ACTION_WIRELESS_SETTINGS),Intent(Settings.ACTION_SETTINGS)
        ).filter{intent->
            if(intent.component==ChanghongSettings.component)return@filter seen.add(ChanghongSettings.component.flattenToString())
            val info=runCatching{context.packageManager.resolveActivity(intent,0)?.activityInfo}.getOrNull()
            info!=null&&info.exported&&seen.add("${info.packageName}/${info.name}")
        }
    }
    private fun resolves(context:Context,intent:Intent)=runCatching{context.packageManager.resolveActivity(intent,0)?.activityInfo?.exported==true}.getOrDefault(false)
    private fun startableTarget(context:Context,intent:Intent):android.content.pm.ActivityInfo?{
        val info=runCatching{context.packageManager.resolveActivity(intent,0)?.activityInfo}.getOrNull()?:return null
        if(info.packageName==context.packageName)return info
        if(!info.exported)return null
        val permission=info.permission?:return info
        return if(context.checkCallingOrSelfPermission(permission)==PackageManager.PERMISSION_GRANTED)info else null
    }
    private val xgimiSettingsService=ComponentName("com.android.newsettings","com.xgimi.newsettings.SettingService")
    private val konkaSettingsService=ComponentName("com.konka.tvsettings","com.konka.service.SettingService")
    private fun serviceAvailable(context:Context,component:ComponentName)=runCatching{
        val info=context.packageManager.resolveService(Intent().setComponent(component),0)?.serviceInfo
        info!=null&&info.exported&&info.enabled&&info.applicationInfo.enabled&&(info.permission.isNullOrEmpty()||context.checkCallingOrSelfPermission(info.permission)==PackageManager.PERMISSION_GRANTED)
    }.getOrDefault(false)
    private val specialOpeners=listOf<(Context,Intent)->Boolean>(
        {context,intent->runCatching{HisenseInputAdapter.open(context,intent)}.getOrDefault(false)},
        {context,intent->intent.component==ChanghongSettings.component&&ChanghongSettings.open(context,intent)},
        {context,intent->HisenseInputAdapter.openLegacy(context,intent)},
        {context,intent->val component=intent.component;(component==xgimiSettingsService||component==konkaSettingsService)&&serviceAvailable(context,component)&&runCatching{context.startService(intent)}.getOrNull()!=null},
        {context,intent->intent.component==haierSettingsPanel&&serviceAvailable(context,haierSettingsPanel)&&runCatching{if(Build.VERSION.SDK_INT>=26)context.startForegroundService(intent)else context.startService(intent)}.getOrNull()!=null}
    )
    fun open(context:Context,options:List<Intent>,reportFailure:Boolean=true):Boolean {
        val opened=openRest(context,options).first
        if(!opened&&reportFailure)NativeUi.notice(context,"系统未提供此入口")
        return opened
    }
    private fun openRest(context:Context,options:List<Intent>):Pair<Boolean,List<Intent>> {
        options.forEachIndexed{index,intent->
            for(opener in specialOpeners)if(opener(context,intent))return true to if(intent.component in setOf(haierSettingsPanel,xgimiSettingsService,konkaSettingsService))emptyList() else options.drop(index+1)
            val target=startableTarget(context,intent)
            if(target!=null)try{
                val start=Intent(intent)
                if(!(context is Activity&&target.packageName=="com.android.tv.settings"&&target.name=="com.android.tv.settings.MainSettings"))start.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(start);return true to options.drop(index+1)
            }catch(_:RuntimeException){}
        }
        return false to emptyList()
    }
    fun sources(context:Context):List<Input> {
        val standard=if(Build.VERSION.SDK_INT>=21)InputFramework.list(context)else emptyList()
        if(standard.any{it.kind!=Kind.Tuner})return standard.take(64)
        val vendor=VendorSources.load(context,standard.isEmpty())
        return (vendor+standard).distinctBy{it.id}.take(64)
    }
    @Volatile private var sourceChoice=0L
    fun homeResumed(){ sourceChoice++ }

    fun openSources(activity:Activity){
        sourceChoice++
        val unit=NativeUi.scale(activity);fun dp(n:Int)=(n*2*unit).toInt()
        val body=android.widget.FrameLayout(activity)
        val loading=android.widget.TextView(activity).apply{text="正在读取信号源…";gravity=android.view.Gravity.CENTER;NativeUi.textSize(this,30f);setTextColor(GlassUi.ink(activity));setPadding(0,dp(16),0,dp(16))}

        val list=com.tvbridge.browserui.UnifiedList(activity,unit,com.tvbridge.browserui.UnifiedList.Style(
            gapDp=0,paddingDp=0,panelBackground=false,fillHeight=true,rowPaddingDp=12,showCheck=false,requireFocus=true,
            textColor=GlassUi.ink(activity),valueColor=GlassUi.ink(activity),
            rowBackground={rowView,_,_->GlassUi.selectedBorder(rowView,18f)},
            iconDrawable={key,color->AppIcons.Vector(key){color}}
        )).apply{visibility=android.view.View.INVISIBLE}
        val inSettings=activity.window.decorView.findViewWithTag<View>(NativeUi.CONTROL_DETAIL)?.height?.let{it>0}==true
        body.addView(list,android.widget.FrameLayout.LayoutParams(-1,if(inSettings)0 else dp(250)))
        body.addView(loading,android.widget.FrameLayout.LayoutParams(-1,if(inSettings)0 else -2,Gravity.CENTER))
        val dialog=NativeUi.show(AlertDialog.Builder(activity).setTitle("信号源").setView(body).setNegativeButton("关闭",null),fillDetailWith=if(inSettings)list else null)
        if(inSettings)loading.layoutParams=loading.layoutParams.apply{height=-2}
        AppThreads.onIo(onRejected={dialog.dismiss();NativeUi.notice(activity,"任务繁忙，请稍后重试")}){val inputs=sources(activity.applicationContext)
            val previous=if(Build.MANUFACTURER.equals("haier",true))haierSource() else null
            activity.runOnUiThread{
            if(!dialog.isShowing||activity.isFinishing||activity.isDestroyed)return@runOnUiThread
            if(inputs.isEmpty()){dialog.dismiss();inputPanel(activity);return@runOnUiThread}
            loading.visibility=android.view.View.GONE;list.visibility=android.view.View.VISIBLE
            list.setRows((inputs.map{it.label}+"信号源设置").mapIndexed{index,label->
                val input=inputs.getOrNull(index)
                val icon=when(input?.kind){
                    Kind.Hdmi,Kind.DisplayPort->"input_hdmi"
                    Kind.Tuner->"input_tuner"
                    Kind.Av->"input_av"
                    Kind.Other,Kind.Usb->"monitor"
                    null->"settings"
                }
                com.tvbridge.browserui.UnifiedList.Row(label,value=input?.deviceName?:if(input?.connected==true)"已连接" else null,icon=icon){
                    if(index==inputs.size){DesktopGuardService.sourceSwitchStarted();dialog.dismiss();inputPanel(activity)}
                    else{
                        DesktopGuardService.sourceSwitchStarted()
                        dialog.dismiss()
                        val intent=inputs[index].intent
                        val jmgoHome=intent.component==ComponentName("com.jmgo.tv","com.jmgo.tv.MainActivity")&&intent.hasExtra("inputSrc")
                        if(jmgoHome)DesktopGuardService.allowStockLauncher()
                        val haierDroidlogic=inputs[index].id.startsWith("com.droidlogic.tvinput/")
                        val haierHdmi=haierDroidlogic&&openHaierHdmi(activity,inputs[index],previous)
                        if(!haierHdmi&&!VendorSources.openBroadcast(activity,intent)&&!open(activity,listOf(intent),false)){
                            if(jmgoHome)DesktopGuardService.allowStockLauncher(false)
                            if(haierDroidlogic||!openHaierHdmi(activity,inputs[index],previous))inputPanel(activity)
                        }
                    }
                }
            })
            list.post{list.focusInitial()}
        }}
    }
    private fun haierSource():Int? = runCatching {
        val type=Class.forName("com.droidlogic.app.tv.TvControlManager")
        type.getMethod("GetCurrentSourceInput").invoke(type.getMethod("getInstance").invoke(null)) as? Int
    }.getOrNull()

    private fun openHaierHdmi(context: Context, input: Input, previous:Int?): Boolean {
        if (!Build.MANUFACTURER.equals("haier", true) || input.kind != Kind.Hdmi)
            return false
        val hardware = Regex("/HW(\\d+)$").find(input.id)?.groupValues?.get(1)?.toIntOrNull() ?: return false
        val intent = Intent(Intent.ACTION_MAIN)
            .setComponent(ComponentName("com.haier.tv.menusetting", "com.haier.tv.menusetting.RootActivity"))
            .putExtra("isNewSource", 1).putExtra("sourceid", hardware)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if(!open(context,listOf(intent),false))return false
        if(input.id.startsWith("com.droidlogic.tvinput/") && hardware in 5..7){
            val choice=++sourceChoice
            AppThreads.main.postDelayed({
                if(choice==sourceChoice)AppThreads.onIo {
                    runCatching {
                        val type=Class.forName("com.droidlogic.app.tv.TvControlManager")
                        val source=Class.forName("com.droidlogic.app.tv.TvControlManager\$SourceInput")
                        val hdmi=source.enumConstants?.getOrNull(hardware)?:return@runCatching
                        if(hdmi.toString()!="HDMI${hardware-4}")return@runCatching
                        val manager=type.getMethod("getInstance").invoke(null)?:return@runCatching
                        val current=type.getMethod("GetCurrentSourceInput").invoke(manager) as? Int?:return@runCatching
                        if(current>=0 && current==previous && current!=hardware && choice==sourceChoice)
                            type.getMethod("SetSourceInput",source).invoke(manager,hdmi)
                    }
                }
            },1200)
        }
        return true
    }
    private fun inputPanel(context:Context){
        val cultraview = Intent("com.cultraview.common.signalsource").setComponent(
            ComponentName("com.cultraview.livetv", "com.cultraview.livetv.MainActivity"))
        if(open(context,listOf(cultraview),false))return
        val hotkey=Intent("com.android.sky.SendHotKey")
        val receiver=runCatching{context.packageManager.queryBroadcastReceivers(hotkey,0)}.getOrNull().orEmpty()
            .mapNotNull{it.activityInfo}.firstOrNull{it.packageName.substringAfterLast('.')=="ccosservice"&&(it.applicationInfo?.flags?:0) and android.content.pm.ApplicationInfo.FLAG_SYSTEM!=0&&it.exported&&it.enabled&&it.applicationInfo?.enabled==true&&(it.permission.isNullOrEmpty()||context.checkCallingOrSelfPermission(it.permission)==PackageManager.PERMISSION_GRANTED)}
        if(receiver!=null){
            hotkey.component=ComponentName(receiver.packageName,receiver.name)
            hotkey.putExtra("specialKey",android.view.KeyEvent.KEYCODE_TV_INPUT)
            if(runCatching{context.sendBroadcast(hotkey)}.isSuccess)return
        }
        changhongInputPanel(context)?.let{intent->if(runCatching{context.startService(intent)}.getOrNull()!=null)return}
        if(DeviceAdapters.xgimiPage(context,"Settings://com.xgimi.settings.signalSource/hdmi_misckey"))return
        if(open(context,listOf(Intent("com.dangbei.action.INPUTSOURCE_CHOOSER_ACTIVITY").setPackage("com.huanglong.tvui")),false))return
        if(openTclInputPanel(context))return
        if(open(context,listOf(Intent("android.settings.TV_INPUT_SETTINGS"),Intent("android.intent.action.TV_INPUT_SETTINGS"),Intent("coocaa.intent.action.SOURCE_DIALOG")),false))return
        for(intent in listOf(Intent("com.hisense.tv.start_inputs").setComponent(ComponentName("com.hisense.tv.inputs","com.hisense.tv.InputsUIService")))){
            val info=runCatching{context.packageManager.resolveService(intent,0)?.serviceInfo}.getOrNull()
            if(info?.exported==true)try{if(Build.VERSION.SDK_INT>=26&&info.packageName=="com.hisense.tv.inputs")context.startForegroundService(intent)else context.startService(intent);return}catch(_:RuntimeException){}
        }
        val mstarList=ComponentName("com.mstar.tvsetting","com.mstar.tvsetting.hotkey.InputSourceListViewActivity")
        if(runCatching{context.packageManager.getActivityInfo(mstarList,0)}.getOrNull()?.exported==true&&runCatching{context.startActivity(Intent(Intent.ACTION_MAIN).setComponent(mstarList).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))}.isSuccess)return
        val letvSources=ComponentName("com.stv.signalsourcemanager","com.stv.signalsourcemanager.MainActivity")
        if(runCatching{context.packageManager.getActivityInfo(letvSources,0)}.getOrNull()?.exported==true){
            // Open the vendor picker without changing enabled desktop tabs.
            if(runCatching{context.startActivity(Intent().setComponent(letvSources).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))}.isSuccess)return
        }
        val mstar=Intent("com.mstar.tv.tvplayer.ui.intent.action.SOURCE_INFO").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if(runCatching{context.packageManager.resolveActivity(mstar,0)?.activityInfo}.getOrNull()?.exported==true&&runCatching{context.startActivity(mstar)}.isSuccess)return
        val alliance=Intent(Intent.ACTION_VIEW,android.net.Uri.parse("alliance://start_signal")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if(runCatching{context.packageManager.resolveActivity(alliance,0)?.activityInfo}.getOrNull()?.exported==true&&runCatching{context.startActivity(alliance)}.isSuccess)return
        NativeUi.notice(context,"设备未提供可用的信号源入口")
    }
    private fun openTclInputPanel(context:Context):Boolean {
        val options=listOfNotNull(
            Intent("com.tcl.tvstatusbar.action.SHOW_WINDOW").setPackage("com.android.systemui")
                .putExtra("TvStatusBar_Type","Source").putExtra("TvStatusBar_StartFrom","input")
                .takeIf{context.packageManager.hasSystemFeature("com.tcl.software.systemui_custom_tv_source")},
            Intent("com.tcl.insrc.SHOW_WINDOW").setPackage("com.tcl.settings"),
            Intent("com.tcl.insrc.SHOW_WINDOW").setPackage("com.tcl.tv")
        )
        for(intent in options){
            val info=runCatching{context.packageManager.resolveService(intent,0)?.serviceInfo}.getOrNull()?:continue
            val component=ComponentName(info.packageName,info.name)
            if(serviceAvailable(context,component)&&runCatching{context.startService(intent.setComponent(component))}.getOrNull()!=null)return true
        }
        return false
    }
    private fun changhongInputPanel(context:Context):Intent?{
        val intent=Intent("CH_MENU_SOURCE").setComponent(ComponentName("com.changhong.SourceMenu","com.changhong.source.SourceMenuService")).putExtra("MenuSource","menuSource").putExtra("keyCode",2001)
        return intent.takeIf{
            runCatching{
                val info=context.packageManager.resolveService(it,0)?.serviceInfo
                info!=null&&info.exported&&info.enabled&&info.applicationInfo.enabled&&(info.permission.isNullOrEmpty()||context.checkCallingOrSelfPermission(info.permission)==PackageManager.PERMISSION_GRANTED)
            }.getOrDefault(false)
        }
    }
    private fun wifiIcon(context:Context):String {
        val level=runCatching{
            val wifi=context.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            val rssi=wifi.connectionInfo.rssi
            if(rssi in -126..0)android.net.wifi.WifiManager.calculateSignalLevel(rssi,4)else 3
        }.getOrDefault(3)
        return "wifi"+level
    }
    fun quickActions(activity:Activity):LinearLayout {
        val unit=NativeUi.scale(activity);fun dp(n:Int)=(n*2*unit).toInt()
        val body=LinearLayout(activity).apply{orientation=LinearLayout.HORIZONTAL}
        val net=network(activity)
        val iconSize=(36*unit).toInt()
        val buttonWidth=(android.graphics.Paint().apply{textSize=NativeUi.BODY_TEXT_SIZE*unit}.measureText("系统设置")+iconSize+dp(26)).toInt()
        fun row(title:String,icon:String,action:()->Unit):Button{
            val b=Button(activity).apply{
                text=title;isAllCaps=false;minWidth=0;minimumWidth=0;minHeight=0;minimumHeight=0
                NativeUi.textSize(this,NativeUi.BODY_TEXT_SIZE);gravity=Gravity.CENTER;includeFontPadding=false
                setPadding(dp(10),0,dp(10),0);maxLines=1;setTextColor(GlassUi.colors(activity))
                if(Build.VERSION.SDK_INT>=21){backgroundTintList=null;stateListAnimator=null}
                background=GlassUi.surface(this,20f)
                val image=AppIcons.Vector(icon){currentTextColor}.apply{setBounds(0,0,iconSize,iconSize)}
                setCompoundDrawablesRelative(image,null,null,null);compoundDrawablePadding=dp(6)
                val inset=((buttonWidth-paint.measureText(title)-iconSize-compoundDrawablePadding)/2).toInt().coerceAtLeast(0)
                setPadding(inset,0,inset,0)
                setOnClickListener{NativeUi.selectControl(this);action()};NativeUi.touchClicks(this)
            }
            body.addView(b,LinearLayout.LayoutParams(buttonWidth,-1).apply{if(body.childCount>0)leftMargin=dp(6)})
            return b
        }
        row("信号源","monitor"){openSources(activity)}
        val netButton=row(if(net=="网络已连接")"网络"else net,when(net){"有线网络"->"ethernet";"未连接"->"network_off";"Wi-Fi"->wifiIcon(activity);"移动网络"->"cellular";else->"monitor"}){
            if(!DeviceAdapters.xgimiPage(activity,"Settings://com.xgimi.settings.net/wifi_misckey"))openChained(activity,networkIntents(activity))
        }
        var shown=""
        fun refreshNet(){
            if(!body.isAttachedToWindow||activity.isFinishing||activity.isDestroyed)return
            val n=network(activity);val label=if(n=="网络已连接")"网络" else n
            val icon=when(n){"有线网络"->"ethernet";"未连接"->"network_off";"Wi-Fi"->wifiIcon(activity);"移动网络"->"cellular";else->"monitor"}
            if("$label|$icon"==shown)return
            shown="$label|$icon"
            netButton.text=label
            netButton.setCompoundDrawablesRelative(AppIcons.Vector(icon){netButton.currentTextColor}.apply{setBounds(0,0,iconSize,iconSize)},null,null,null)
            val inset=((buttonWidth-netButton.paint.measureText(label)-iconSize-netButton.compoundDrawablePadding)/2).toInt().coerceAtLeast(0)
            netButton.setPadding(inset,0,inset,0)
        }
        val settle=Runnable{refreshNet()}
        fun scheduleRefresh(){AppThreads.main.removeCallbacks(settle);AppThreads.main.postDelayed(settle,400)}
        val manager=activity.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if(Build.VERSION.SDK_INT>=21&&manager!=null){
            val callback=object:ConnectivityManager.NetworkCallback(){
                override fun onAvailable(network:android.net.Network){scheduleRefresh()}
                override fun onLost(network:android.net.Network){scheduleRefresh()}
                override fun onCapabilitiesChanged(network:android.net.Network,capabilities:NetworkCapabilities){scheduleRefresh()}
                override fun onLinkPropertiesChanged(network:android.net.Network,linkProperties:android.net.LinkProperties){scheduleRefresh()}
            }
            body.addOnAttachStateChangeListener(object:android.view.View.OnAttachStateChangeListener{
                override fun onViewAttachedToWindow(v:android.view.View){
                    refreshNet()
                    runCatching{if(Build.VERSION.SDK_INT>=24)manager.registerDefaultNetworkCallback(callback) else manager.registerNetworkCallback(android.net.NetworkRequest.Builder().addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),callback)}
                }
                override fun onViewDetachedFromWindow(v:android.view.View){AppThreads.main.removeCallbacks(settle);runCatching{manager.unregisterNetworkCallback(callback)}}
            })
        }else{
            val receiver=object:android.content.BroadcastReceiver(){override fun onReceive(c:Context,intent:Intent){scheduleRefresh()}}
            body.addOnAttachStateChangeListener(object:android.view.View.OnAttachStateChangeListener{
                override fun onViewAttachedToWindow(v:android.view.View){runCatching{activity.registerReceiver(receiver,android.content.IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION))}}
                override fun onViewDetachedFromWindow(v:android.view.View){AppThreads.main.removeCallbacks(settle);runCatching{activity.unregisterReceiver(receiver)}}
            })
        }
        row("系统设置","settings"){openSettings(activity)}
        return body
    }
    internal fun allDisconnected(states:List<Int>)=states.isNotEmpty()&&states.all{
        it==android.media.tv.TvInputManager.INPUT_STATE_DISCONNECTED
    }

    fun allPassthroughDisconnected(context:Context):Boolean =
        Build.VERSION.SDK_INT>=21&&InputFramework.allPassthroughDisconnected(context)

    @android.annotation.TargetApi(21)
    private object InputFramework {
        fun allPassthroughDisconnected(context:Context):Boolean=runCatching{
            val manager=context.getSystemService(Context.TV_INPUT_SERVICE) as android.media.tv.TvInputManager
            val inputs=manager.tvInputList.filter{it.isPassthroughInput&&it.type!=android.media.tv.TvInputInfo.TYPE_TUNER}
            allDisconnected(inputs.map{manager.getInputState(it.id)})
        }.getOrDefault(false)
        fun list(context:Context):List<Input> = runCatching{
            val manager=context.getSystemService(Context.TV_INPUT_SERVICE) as android.media.tv.TvInputManager
            val profile=DeviceAdapters.profile(context)
            val all=manager.tvInputList
            val children=if(Build.VERSION.SDK_INT>=24)all.filter{it.parentId!=null}.groupBy{it.parentId}else emptyMap()
            val sources=all.filter{input->
                (Build.VERSION.SDK_INT<24 || input.parentId==null) && (input.isPassthroughInput ||
                    input.type==android.media.tv.TvInputInfo.TYPE_TUNER &&
                    input.serviceInfo.applicationInfo.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)!=0) &&
                    (Build.VERSION.SDK_INT<24 || !runCatching{input.isHidden(context)}.getOrDefault(false)) &&
                    DeviceAdapters.hardware(input.id) !in profile.hidden
            }.mapNotNull{input->
                val hardware=DeviceAdapters.hardware(input.id)
                val kind=when(input.type){
                    android.media.tv.TvInputInfo.TYPE_HDMI -> Kind.Hdmi
                    android.media.tv.TvInputInfo.TYPE_DISPLAY_PORT -> Kind.DisplayPort
                    android.media.tv.TvInputInfo.TYPE_TUNER -> Kind.Tuner
                    android.media.tv.TvInputInfo.TYPE_COMPOSITE,android.media.tv.TvInputInfo.TYPE_SVIDEO,android.media.tv.TvInputInfo.TYPE_COMPONENT -> Kind.Av
                    else -> Kind.Other
                }
                val label=hardware?.let{profile.labels[it]}?:(if(Build.VERSION.SDK_INT>=24)runCatching{input.loadCustomLabel(context)?.toString()}.getOrNull()else null)
                    ?:runCatching{input.loadLabel(context).toString()}.getOrNull()?.takeIf{it.isNotBlank()}?:return@mapNotNull null
                fun connected(id:String)=runCatching{manager.getInputState(id)==android.media.tv.TvInputManager.INPUT_STATE_CONNECTED}.getOrDefault(false)
                val cec=children[input.id]?.firstOrNull{connected(it.id)}
                val name=cec?.let{runCatching{it.loadLabel(context).toString()}.getOrNull()}
                    ?.takeIf{it.isNotBlank()&&!it.equals(label,true)&&!genericCec.matches(it)}
                val uri=if(kind==Kind.Tuner)android.media.tv.TvContract.buildChannelsUriForInput(input.id)
                    else android.media.tv.TvContract.buildChannelUriForPassthroughInput(input.id)
                val portIntent=Intent(Intent.ACTION_VIEW,uri)
                val cecIntent=cec?.let{Intent(Intent.ACTION_VIEW,android.media.tv.TvContract.buildChannelUriForPassthroughInput(it.id))}
                val route=InputRoutes.route(context,input.id,hardware,input.type,label,profile,cecIntent?.takeIf{resolves(context,it)}?:portIntent)
                Input(input.id,label,route,kind,kind!=Kind.Tuner&&(cec!=null||connected(input.id)),name)
            }
            val shared=sources.filter{it.kind==Kind.Tuner}.groupingBy{it.label}.eachCount()
            sources.map{source->
                if(source.kind!=Kind.Tuner||(shared[source.label]?:0)<2)source else {
                    val service=source.id.substringBefore("/HW").lowercase()
                    when {
                        "analog" in service||"atv" in service -> source.copy(label="Tuner (ATV)")
                        "digital" in service||"dvb" in service||"dtv" in service||"dtmb" in service -> source.copy(label="Tuner (DTV)")
                        else -> source
                    }
                }
            }.sortedWith(compareBy<Input>{it.kind.ordinal}.thenBy{it.label})
        }.getOrDefault(emptyList())
        private val genericCec=Regex("(?i)(HDMI|CEC|Playback|Recorder|Tuner)([ _-]*[0-9]+)?")
    }
}
