package com.tvbridge.app

import android.content.*
import android.media.AudioManager
import android.os.*
import com.tvbridge.app.cast.CastReceiver
import org.json.JSONObject
import java.util.concurrent.*

object Hub {
    private val artworkCache=object:android.util.LruCache<String,ByteArray>(OneApplication.cacheBytes(8,2)){override fun sizeOf(key:String,value:ByteArray)=value.size}
    fun trimMemory(low:Boolean){
        if(low)artworkCache.evictAll() else artworkCache.trimToSize(artworkCache.maxSize()/2)
        if(low && ::live.isInitialized)live.trimMemory()
    }
    @Volatile private var activityRef: java.lang.ref.WeakReference<MainActivity>? = null
    var activity: MainActivity?
        get() = activityRef?.get()
        set(value) { activityRef = value?.let { java.lang.ref.WeakReference(it) } }
    @JvmField @Volatile var server:LanServer?=null
    lateinit var live:LiveRepository
    lateinit var adb:AdbRemote;private set
    @JvmField var error=""
    private val textMessage=ThreadLocal<String>()
    private val main=Handler(Looper.getMainLooper())
    private val repositoriesLock=Any()
    fun prepare(context:Context)=synchronized(repositoriesLock){
        val app=context.applicationContext
        if(!::live.isInitialized)live=LiveRepository(app)
        if(!::adb.isInitialized)adb=AdbRemote(app)
    }
    fun start(context:Context,onReady:()->Unit={}){
        val app=context.applicationContext
        prepare(app)
        AppThreads.onBoot{startBlocking(app);main.post{onReady()}}
    }
    val pointerInputReady:Boolean get()=PointerGestures.ready||adb.ready

    private fun isNavigationKey(cmd: String) = RemoteNavigation.keyCode(cmd) != 0

    private fun systemKey(cmd:String):Boolean {
        if (adb.ready) {
            if (adb.command(cmd)) return true
            textMessage.set(adb.message)
            return false
        }
        if (isNavigationKey(cmd)) {
            val task = FutureTask { RemoteNavigation.dispatch(cmd) }
            when (val result = runOnMain(task)) {
                RemoteNavigation.Result.SENT, RemoteNavigation.Result.FOCUSED -> {
                    textMessage.set(if (result == RemoteNavigation.Result.FOCUSED && cmd == "ok")
                        "已定位，请再按确认" else "按键已发送")
                    return true
                }
                RemoteNavigation.Result.UNHANDLED -> Unit
                null -> {
                    textMessage.set("遥控按键未完成，请重试")
                    return false
                }
            }
        }
        if(adb.tryAutoConnect()&&adb.command(cmd))return true
        textMessage.set(when {
            adb.needsPairing -> "adbPairRequired"
            isNavigationKey(cmd) && !adb.ready -> "navigationSetupRequired"
            else -> adb.message
        })
        return false
    }

    private fun <T> runOnMain(task: FutureTask<T>): T? {
        if (!main.post(task)) return null
        return try {
            task.get(3, TimeUnit.SECONDS)
        } catch (_: ExecutionException) {
            null
        } catch (_: TimeoutException) {
            task.cancel(false)
            main.removeCallbacks(task)
            null
        } catch (_: InterruptedException) {
            task.cancel(false)
            main.removeCallbacks(task)
            Thread.currentThread().interrupt()
            null
        }
    }

    private fun pointerCommand(app:Context,cmd:String,value:String):Boolean{
        if(cmd=="pointerMode"&&value=="on"&&!adb.ready)adb.tryAutoConnect()
        var sendInput:(()->Boolean)?=null
        val input=FutureTask<Boolean>{
            if(cmd=="pointerMode"){
                return@FutureTask when(value){
                    "off"->{GlobalPointer.hide();true}
                    "on"->if(pointerInputReady&&GlobalPointer.canShow(app)){
                        RemoteHostService.ensureStarted(app,"remote_pointer")
                        GlobalPointer.show(app)
                    }else false
                    else->false
                }
            }
            if(!GlobalPointer.enabled||!pointerInputReady)return@FutureTask false
            if(cmd=="touchClick"){
                val (x,y)=GlobalPointer.position()
                val browser=BrowserActivity.active
                if(browser!=null){browser.pointerClick(x,y);return@FutureTask true}
                sendInput={(PointerGestures.tap(x,y)==true)||(adb.tryAutoConnect()&&adb.pointerTap(x,y))}
            }else{
                val parts=value.split(',')
                if(parts.size!=2)return@FutureTask false
                val dx=parts[0].toFloatOrNull()?:return@FutureTask false
                val dy=parts[1].toFloatOrNull()?:return@FutureTask false
                if(!dx.isFinite()||!dy.isFinite())return@FutureTask false
                if(cmd=="touchMove")return@FutureTask GlobalPointer.move(dx,dy)
                val points=GlobalPointer.scroll(dx,dy)
                sendInput={(PointerGestures.scroll(points)==true)||(adb.tryAutoConnect()&&adb.pointerScroll(points))}
            }
            true
        }
        val accepted=runOnMain(input) ?: return false
        return accepted&&(sendInput?.invoke()?:true)
    }
    @Synchronized private fun startBlocking(context:Context){
        try{LegacyTls.install(context)}catch(_:Throwable){}
        if(server!=null)return
        val app=context.applicationContext
        val bundleVersion=runCatching{app.packageManager.getPackageInfo(app.packageName,0).lastUpdateTime}.getOrDefault(0L)
        val versionName=runCatching{app.packageManager.getPackageInfo(app.packageName,0).versionName}.getOrNull()
        fun webp(drawable:android.graphics.drawable.Drawable):ByteArray{
            val bitmap=android.graphics.Bitmap.createBitmap(192,192,android.graphics.Bitmap.Config.ARGB_8888)
            return try{
                drawable.setBounds(0,0,192,192);drawable.draw(android.graphics.Canvas(bitmap))
                val output=java.io.ByteArrayOutputStream()
                bitmap.compress(android.graphics.Bitmap.CompressFormat.WEBP,90,output)
                output.toByteArray()
            }finally{bitmap.recycle()}
        }
        fun appArtwork(id:String):ByteArray?{
            if(id=="one:icon-glass"){
                val material=AppIconGlass.prepare()
                return webp(android.graphics.drawable.BitmapDrawable(app.resources,material))
            }
            val key="sq:$id"
            if(id.startsWith("module:"))return artworkCache.get(key)?:AppModules.square(app,id)?.let{webp(it)}?.also{artworkCache.put(key,it)}
            val repository=LauncherApps(app)
            val entry=(if(id==LauncherApps.STOCK_HOME_ID)repository.stockHomeEntry() else repository.installed().firstOrNull{it.component.flattenToString()==id})?:return null
            val versioned="$key:${entry.updated}"
            artworkCache.get(versioned)?.let{return it}
            repository.squareIconWebp(entry)?.let { cached ->
                artworkCache.put(versioned, cached)
                return cached
            }
            return runCatching{repository.squareIcon(entry)?.let{webp(it).also{bytes->artworkCache.put(versioned,bytes)}}}.getOrNull()
        }
        fun appsSnapshot(known:String):String{
            val repository=LauncherApps(app)
            val snapshot=repository.installed()
            val ids=repository.orderedIds(snapshot)
            val byId=snapshot.associateBy{it.component.flattenToString()}
            val modules=AppModules.all.associateBy{it.id}
            val hidden=repository.hiddenIds().toSet()
            val folders=JSONObject()
            val layout=repository.folderLayout(ids)
            layout.forEach{(name,members)->folders.put(name,org.json.JSONArray(members))}
            val membership=layout.entries.flatMap{(name,members)->members.map{it to name}}.toMap()
            val arr=org.json.JSONArray()
            ids.forEach{id->
                val original=modules[id]?.title?:byId[id]?.label?:if(id==LauncherApps.STOCK_HOME_ID)repository.stockHomeEntry()?.label else null
                if(original==null)return@forEach
                val folder=membership[id]
                arr.put(JSONObject().put("id",id).put("title",repository.displayTitle(id,original))
                    .put("original",original).put("hidden",id in hidden).put("folder",folder?:JSONObject.NULL))
            }
            val stamps=byId.mapValues{it.value.updated}+listOfNotNull(repository.stockHomeEntry()?.let{LauncherApps.STOCK_HOME_ID to it.updated}).toMap()
            val artVersion="sq1:$bundleVersion:${stamps.hashCode()}"
            val columns=HomeAppearance.homeColumns(app)
            val version=(arr.toString()+folders.toString()+artVersion+columns).hashCode().toString()
            if(known==version)return ""
            return JSONObject().put("version",version).put("apps",arr).put("folders",folders).put("artworkVersion",artVersion).put("columns",columns).toString()
        }
        try{
            server=LanServer(app.filesDir,app.assets.open("remote.html"),onFatal={dead->synchronized(this){if(server===dead)server=null}}){cmd,value->
                textMessage.remove()
                BootRemotePromptState.input()
                if(cmd!="back")main.post{activity?.remoteInputReceived()}
                if(cmd=="weatherCity"){
                    val choice=if(value.isEmpty())null else runCatching{
                        val data=JSONObject(value)
                        val name=data.getString("name").trim()
                        val lat=data.getDouble("lat")
                        val lon=data.getDouble("lon")
                        require(name.length in 1..36&&name.none{it.isISOControl()}&&lat in -90.0..90.0&&lon in -180.0..180.0)
                        HomeWeather.CityChoice(name,"",lat,lon)
                    }.getOrElse{return@LanServer false}
                    val change=FutureTask<Boolean>{HomeWeather.setManual(app,choice);activity?.weatherCityChanged();true}
                    if(!main.post(change))return@LanServer false
                    return@LanServer try{change.get(3,TimeUnit.SECONDS)}catch(_:Exception){change.cancel(false);main.removeCallbacks(change);false}
                }
                if (cmd == "browserSearchEngine") {
                    val ok = BrowserStores(app).settings.setEngine(value)
                    if (ok) main.post { BrowserActivity.active?.onBrowserSettingsChanged(); GeckoPluginBridge.remoteCommand("browserSettingsChanged") }
                    return@LanServer ok
                }
                if (cmd == "browserAutoFullscreen") {
                    if (value !in setOf("true", "false")) return@LanServer false
                    BrowserStores(app).settings.setAutoFullscreen(value == "true")
                    main.post { BrowserActivity.active?.onBrowserSettingsChanged(); GeckoPluginBridge.remoteCommand("browserSettingsChanged") }
                    return@LanServer true
                }
                if(cmd=="inputText"){
                    textMessage.set("请先选中电视输入框；控制其他应用需先连接系统遥控")
                    if(!RemoteText.valid(value))return@LanServer false
                }
                if(cmd=="browserPlay"){
                    val done=CountDownLatch(1)
                    var played=false
                    main.post{
                        val browser=BrowserActivity.active
                        if(browser==null){played=GeckoPluginBridge.remoteCommand(cmd,value);done.countDown()}
                        else browser.playDetectedVideo{played=it;done.countDown()}
                    }
                    return@LanServer done.await(5,TimeUnit.SECONDS)&&played
                }
                if (cmd == "navigationSetup") {
                    val settings = when (value) {
                        "accessibility" -> android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS
                        "keyboard" -> android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS
                        "wireless" -> android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                        else -> return@LanServer false
                    }
                    return@LanServer runCatching {
                        app.startActivity(Intent(settings).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        true
                    }.getOrDefault(false)
                }
                if(cmd=="adbPair"){
                    val paired = adb.pairWireless(value)
                    if(!paired)textMessage.set(adb.message)
                    else main.post{RemoteHostService.ensureStarted(app,"adb_connect")}
                    return@LanServer paired
                }
                if(cmd=="adbPrepare")return@LanServer adb.tryAutoConnect()
                if(cmd=="adbConnect"){val connected=adb.connect(value.toIntOrNull()?:5555);if(connected)main.post{RemoteHostService.ensureStarted(app,"adb_connect")};return@LanServer connected}
                if(cmd=="adbDisconnect"){
                    adb.disconnect()
                    main.post{if(!pointerInputReady)GlobalPointer.hide()}
                    return@LanServer true
                }
                if(cmd=="pointerMode"||cmd in setOf("touchMove","touchClick","touchScroll"))
                    return@LanServer pointerCommand(app,cmd,value)
                if(cmd=="wallpaperSet"){
                    val folder=java.io.File(app.filesDir,"received");val file=java.io.File(folder,value)
                    if(value!=file.name||!file.isFile||file.canonicalFile.parentFile!=folder.canonicalFile)return@LanServer false
                    try{HomeAppearance.importImage(app,file.inputStream());main.post{activity?.appearanceUpdated()};return@LanServer true}catch(_:Throwable){return@LanServer false}
                }
                if(cmd=="appsEdit"){
                    val ok=runCatching{
                        val data=JSONObject(value)
                        val repository=LauncherApps(app)
                        val id=data.optString("id")
                        val name=data.optString("name").trim()
                        val folder=data.optString("folder")
                        val valid=repository.appTitle(id)!=null
                        val folders=repository.folderNames()
                        when(data.optString("op")){
                            "rename"->valid&&name.length<=30&&run{repository.setTitle(id,name);true}
                            "hide","show"->valid&&run{repository.setHidden(id,data.getString("op")=="hide");true}
                            "folder"->valid&&(name.isEmpty()||name in folders)&&run{repository.moveToFolder(id,name.ifEmpty{null});true}
                            "newFolder"->valid&&name.length in 1..20&&name !in folders&&run{repository.moveToFolder(id,name);true}
                            "renameFolder"->name.length in 1..20&&repository.renameFolder(folder,name)
                            "dissolve"->folder in folders&&run{repository.dissolveFolder(folder);true}
                            else->false
                        }
                    }.getOrDefault(false)
                    if(ok)main.post{activity?.appsUpdated()}
                    return@LanServer ok
                }
                if(cmd=="appsOrder"){
                    val ok=try{
                        val arr=org.json.JSONArray(value)
                        val ids=(0 until arr.length()).map{arr.optString(it)}.filter{it.isNotEmpty()}
                        if(ids.isEmpty())false else {LauncherApps(app).setOrder(ids);true}
                    }catch(_:Exception){false}
                    if(ok)main.post{activity?.appsUpdated()}
                    return@LanServer ok
                }
                if(cmd in setOf("liveImport","liveSubscribe","liveSource","liveFavorite","liveRemove","liveDirect")){
                    val ok=when(cmd){
                        "liveImport"->live.importText(value)
                        "liveSubscribe"->live.subscribe(value,activate=true)
                        "liveSource"->live.selectSource(value).also{done->
                            if(!done)textMessage.set("切换失败：直播源不存在")
                        }
                        "liveFavorite"->live.toggleFavorite(value).also{done->
                            if(!done)textMessage.set("收藏失败：频道不存在，或收藏已达上限 ${LiveRepository.MAX_FAVORITES} 个")
                        }
                        "liveRemove"->live.removeSource(value).also{done->
                            if(!done)textMessage.set("删除失败：直播源不存在")
                        }
                        else->runCatching{val item=JSONObject(value);live.addDirect(item.optString("name"),item.optString("url"))}.getOrDefault(false).also{done->
                            if(!done)textMessage.set(live.lastMessage)
                        }
                    }
                    if(ok)main.post{activity?.liveUpdated(cmd=="liveSource")}
                    return@LanServer ok
                }
                val navigation = isNavigationKey(cmd)
                if(activity?.visible!=true&&BrowserActivity.active==null&&GeckoPluginBridge.remoteState==null&&navigation){
                    return@LanServer systemKey(cmd)
                }
                val done=CountDownLatch(1);var result=false
                var localNavigation=false
                main.post{try{
                    val a=activity
                    val localWindow=a?.visible==true&&(a.hasWindowFocus()||NativeUi.isDialogShowing()||a.hasRemotePopup())
                    localNavigation=navigation&&cmd!="recents"&&(localWindow||BrowserActivity.active!=null)
                    result=when {
                        cmd=="volumeMute"->{
                            val audio=app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            if(Build.VERSION.SDK_INT>=23)audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,AudioManager.ADJUST_TOGGLE_MUTE,AudioManager.FLAG_SHOW_UI)
                            else {
                                val saved=app.getSharedPreferences("remote_audio",Context.MODE_PRIVATE)
                                val current=audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                                if(current>0)saved.edit().putInt("before_mute",current).apply()
                                val volume=if(current>0)0 else saved.getInt("before_mute",audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)/3).coerceIn(1,audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1))
                                audio.setStreamVolume(AudioManager.STREAM_MUSIC,volume,AudioManager.FLAG_SHOW_UI)
                            };true
                        }
                        cmd=="volumeUp"||cmd=="volumeDown"->{(app.getSystemService(Context.AUDIO_SERVICE) as AudioManager).adjustStreamVolume(AudioManager.STREAM_MUSIC,if(cmd=="volumeUp")AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,AudioManager.FLAG_SHOW_UI);true}
                        cmd=="power"->DesktopGuardService.showPowerMenu()
                        cmd=="pointerSetup"->{
                            app.startActivity(Intent(app,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("pointer_setup",true))
                            true
                        }
                        cmd=="browserNavigate" && GeckoPluginBridge.remoteState!=null->{
                            val url=BrowserNavigation.resolve(value,BrowserStores(app).settings.engine())
                            if(url==null) false else if(GeckoPluginBridge.remoteCommand(cmd,url)) true else {
                                app.startActivity(Intent(app,BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("address",url))
                                true
                            }
                        }
                        GeckoPluginBridge.remoteCommand(cmd,value)->true
                        cmd=="browserOpen"||(cmd=="browserNavigate"||cmd=="browserHome")&&BrowserActivity.active==null->{
                            val intent=Intent(app,BrowserActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            if(cmd=="browserNavigate"){
                                val url=BrowserNavigation.resolve(value,BrowserStores(app).settings.engine())?:return@post
                                intent.putExtra("address",url)
                            }
                            if(BrowserActivity.active==null)app.startActivity(intent)
                            true
                        }
                        cmd=="home"&&BrowserActivity.active?.returnToOneHome()==true->true
                        cmd=="browserHistoryDelete"->{BrowserStores(app).history.remove(value);true}
                        cmd=="browserHistoryClear"->{BrowserStores(app).history.clear();true}
                        BrowserActivity.active?.remoteCommand(cmd,value)==true->true
                        cmd=="home"&&a?.returnToOneHome()==true->true
                        cmd=="home"&&a?.visible==true->{a.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME));true}
                        localWindow&&a!=null&&cmd !in setOf("home","recents","power")->a.command(cmd,value)
                        else->false
                    }
                }catch(_:Exception){result=false}finally{done.countDown()}}
                if(!done.await(5,TimeUnit.SECONDS))return@LanServer false
                if(cmd=="inputText"){
                    if(result){textMessage.set("已输入到电视");return@LanServer true}
                    if(RemoteInputService.isActive&&RemoteInputService.commit(value,500)){textMessage.set("已输入到电视");return@LanServer true}
                    if(adb.tryAutoConnect()){val ok=adb.sendText(value);textMessage.set(adb.message);return@LanServer ok}
                    return@LanServer false
                }
                if(result)return@LanServer true
                if(localNavigation){
                    if(cmd!="ok")return@LanServer true
                    textMessage.set("当前控件无法确认，请先选择目标")
                    return@LanServer false
                }
                if(cmd.startsWith("browser")){return@LanServer false}
                systemKey(cmd)
            }.also{s->
                s.weatherSearch{query->org.json.JSONArray().apply{HomeWeather.searchCities(app,query).forEach{choice->
                    put(JSONObject().put("name",choice.name).put("detail",choice.detail).put("lat",choice.lat).put("lon",choice.lon))
                }}.toString()}
                s.capabilities{
                    val stores=BrowserStores(app)
                    val startup=app.getSharedPreferences("startup",Context.MODE_PRIVATE)
                    val browserState=JSONObject(BrowserActivity.active?.remotePlaybackState()?:GeckoPluginBridge.remoteState?:"{}")
                    if(!browserState.has("history"))browserState.put("history",stores.history.toJson())
                    val pointerReady=pointerInputReady
                    JSONObject()
                        .put("browserSettings",stores.settings.snapshot())
                        .put("browser",browserState)
                        .put("weatherCity",HomeWeather.manualLabel(app))
                        .put("appearance",if(HomeAppearance.dark(app))"dark"else "light")
                        .put("systemRemote",adb.ready)
                        .put("adbEnabled",adb.enabled())
                        .put("adbReady",adb.ready)
                        .put("adbMessage",adb.message)
                        .put("engineNeeded",false)
                        .put("engineInstalled",true)
                        .put("pointerInputReady",pointerReady)
                        .put("pointerReady",GlobalPointer.enabled&&pointerReady)
                        .put("overlayAllowed",GlobalPointer.canShow(app))
                        .put("foreground",activity?.visible==true||BrowserActivity.active!=null||GeckoPluginBridge.remoteState!=null)
                        .put("version",versionName)
                        .put("bootEnabled",startup.getBoolean("boot",false))
                        .put("bootState",startup.getString("boot_status","unknown"))
                        .toString()
                }
                s.liveImport{live.importReader(it)};s.liveData{live.snapshot(it)};s.appsData{appsSnapshot(it)};s.appArtwork{appArtwork(it)};s.liveMessage{live.lastMessage};s.playbackData{PlaybackDiagnostics.snapshot()};s.textMessage{textMessage.get().orEmpty().also{textMessage.remove()}};s.start()
            };error=""
        }catch(e:Exception){error=e.message.orEmpty();server=null}
        CastReceiver.start(app)
    }
    fun stop(){main.post{GlobalPointer.hide()};AppThreads.onBoot{synchronized(this){server?.close();server=null;CastReceiver.stop()}}}
}
