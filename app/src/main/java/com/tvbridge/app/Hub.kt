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
    private val host=LanHost()
    val server:LanServer? get()=host.state.server
    internal val connection get()=host.state
    fun retryConnection(context: Context, onReady: () -> Unit) {
        val app = context.applicationContext
        AppThreads.onBoot { host.start{fatal->createServer(app,fatal)}; main.post(onReady) }
    }
    lateinit var live:LiveRepository
    lateinit var adb:AdbRemote;private set

    private val textMessage=ThreadLocal<String>()
    private val main=Handler(Looper.getMainLooper())
    private val repositoriesLock=Any()
    fun prepare(context:Context)=synchronized(repositoriesLock){
        val app=context.applicationContext
        if(!::live.isInitialized)live=LiveRepository(app).also{it.observe{activity?.resumeLiveEntry()}}
        if(!::adb.isInitialized)adb=AdbRemote(app)
    }
    fun start(context:Context,onReady:()->Unit={}){
        val app=context.applicationContext
        prepare(app)
        adb.reconnectInBackground()
        AppThreads.onBoot{
            runCatching{LegacyTls.install(app)}
            // This obsolete switch must not keep an upgraded installation offline.
            app.getSharedPreferences("remote",Context.MODE_PRIVATE).edit().remove("enabled").apply()
            app.getSharedPreferences("startup",Context.MODE_PRIVATE).edit()
                .remove("restore_adb_on_wake").remove("adb_before_sleep").apply()
            host.start{fatal->createServer(app,fatal)}
            CastReceiver.start(app)
            main.post(onReady)
        }
    }
    val pointerInputReady:Boolean get()=PointerGestures.ready||adb.ready

    private fun systemKey(cmd:String,code:Int):Boolean {
        fun sendAdb():Boolean?{
            val result=adb.command(cmd,code)
            if(result==AdbRemote.KeyResult.SENT){textMessage.set("按键已发送");return true}
            if(!adb.ready)adb.reconnectInBackground()
            if(result==AdbRemote.KeyResult.NOT_SENT)return null
            textMessage.set(adb.message)
            return false
        }
        val wasReady=adb.ready
        if(wasReady)sendAdb()?.let{return it}
        if (code!=0) {
            val task = FutureTask { RemoteNavigation.dispatch(code) }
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
        if(!wasReady&&adb.tryAutoConnect())sendAdb()?.let{return it}
        textMessage.set(when {
            adb.pairing -> "正在配对，当前按键未发送"
            adb.probing -> "正在连接，当前按键未发送"
            adb.needsPairing -> "adbPairRequired"
            cmd=="menu" && !adb.ready -> "menuSetupRequired"
            code!=0 && !adb.ready -> "navigationSetupRequired"
            else -> adb.message
        })
        return false
    }

    private fun <T> runOnMain(task: FutureTask<T>,timeoutSeconds:Long=3): T? {
        if (!main.post(task)) return null
        return try {
            task.get(timeoutSeconds, TimeUnit.SECONDS)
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
    internal fun createServer(app: Context, onFatal: (LanServer) -> Unit): LanServer {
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
        return LanServer(app.filesDir, app.assets.open("remote.html"), onFatal = onFatal) { cmd, value ->
            dispatch(app, cmd, value)
        }.also { s ->
            s.weatherSearch{query->org.json.JSONArray().apply{HomeWeather.searchCities(app,query).forEach{choice->
                put(JSONObject().put("name",choice.name).put("detail",choice.detail).put("lat",choice.lat).put("lon",choice.lon).put("timezone",choice.timezone))
            }}.toString()}
            s.capabilities{
                val stores=BrowserStores(app)
                val startup=app.getSharedPreferences("startup",Context.MODE_PRIVATE)
                val browserState=JSONObject(BrowserActivity.active?.remotePlaybackState()?:GeckoPluginBridge.remoteState?:"{}")
                if(!browserState.has("history"))browserState.put("history",stores.history.toJson())
                val pointerReady=pointerInputReady
                adb.status(JSONObject())
                    .put("browserSettings",stores.settings.snapshot())
                    .put("browser",browserState)
                    .put("weatherCity",HomeWeather.manualLabel(app))
                    .put("appearance",if(HomeAppearance.dark(app))"dark"else "light")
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
            s.liveImport { live.importReader(it) }
            s.liveData { live.snapshot(it.removePrefix("v2:"), compact = it.startsWith("v2:")) }
            s.appsData(::appsSnapshot)
            s.appArtwork(::appArtwork)
            s.liveMessage { live.lastMessage }
            s.playbackData { PlaybackDiagnostics.snapshot() }
            s.textMessage { textMessage.get().orEmpty().also { textMessage.remove() } }
        }
    }

    private fun dispatch(app: Context, cmd: String, value: String): Boolean {
        textMessage.remove()
        BootRemotePromptState.input()
        if (cmd != "back") main.post { activity?.remoteInputReceived() }
        when (cmd) {
            "appsEdit", "appsOrder" -> return editApps(app, cmd, value)
            "liveImport", "liveSubscribe", "liveSource", "liveFavorite", "liveRemove", "liveDirect" ->
                return editLive(cmd, value)
            "pointerMode", "touchMove", "touchClick", "touchScroll" -> return pointerCommand(app, cmd, value)
            "weatherCity" -> {
                val choice=if(value.isEmpty())null else runCatching{
                    val data=JSONObject(value)
                    val name=data.getString("name").trim()
                    val lat=data.getDouble("lat")
                    val lon=data.getDouble("lon")
                    require(name.length in 1..36&&name.none{it.isISOControl()}&&lat in -90.0..90.0&&lon in -180.0..180.0)
                    HomeWeather.CityChoice(name,"",lat,lon,HomeWeather.zoneId(data.optString("timezone")))
                }.getOrElse{return false}
                return runOnMain(FutureTask {
                    HomeWeather.setManual(app, choice)
                    activity?.weatherCityChanged()
                    true
                }) == true
            }
            "browserSearchEngine", "browserAutoFullscreen" -> {
                val settings = BrowserStores(app).settings
                if (cmd == "browserSearchEngine") {
                    if (!settings.setEngine(value)) return false
                } else {
                    val enabled = value.toBooleanStrictOrNull() ?: return false
                    settings.setAutoFullscreen(enabled)
                }
                main.post {
                    BrowserActivity.active?.onBrowserSettingsChanged()
                    GeckoPluginBridge.remoteCommand("browserSettingsChanged")
                }
                return true
            }
            "inputText" -> {
                textMessage.set("请先选中电视输入框；控制其他应用需先连接系统遥控")
                if (!RemoteText.valid(value)) return false
            }
            "browserPlay" -> {
                val done=CountDownLatch(1)
                var played=false
                main.post{
                    val browser=BrowserActivity.active
                    if(browser==null){played=GeckoPluginBridge.remoteCommand(cmd,value);done.countDown()}
                    else browser.playDetectedVideo{played=it;done.countDown()}
                }
                return done.await(5,TimeUnit.SECONDS)&&played
            }
            "navigationSetup" -> {
                val settings = when (value) {
                    "accessibility" -> android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS
                    "keyboard" -> android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS
                    "wireless" -> android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                    else -> return false
                }
                return runCatching {
                    app.startActivity(Intent(settings).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    true
                }.getOrDefault(false)
            }
            "adbPair", "adbConnect" -> {
                val request=value.substringAfter('\n',"")
                val input=value.substringBefore('\n')
                val pairing=cmd=="adbPair"
                val accepted=if(pairing)adb.pairWireless(input,request) else adb.connect(input.toIntOrNull()?:5555,request)
                if(accepted&&!pairing&&request.isEmpty())main.post{RemoteHostService.ensureStarted(app,"adb_connect")}
                textMessage.set(when{
                    !accepted->adb.message
                    pairing->"正在配对…"
                    request.isNotEmpty()->"正在连接…"
                    else->adb.message
                })
                return accepted
            }
            "adbCancelPair" -> {
                adb.cancelRequest(value)
                return true
            }
            "adbPrepare" -> return adb.tryAutoConnect()
            "adbDisconnect" -> {
                adb.disconnect()
                main.post { if (!pointerInputReady) GlobalPointer.hide() }
                return true
            }
            "wallpaperSet" -> {
                return runCatching {
                    val folder = TransferFiles(app.filesDir).received
                    val file = java.io.File(folder, value)
                    require(value == file.name && file.isFile && file.canonicalFile.parentFile == folder.canonicalFile)
                    HomeAppearance.importImage(app, file.inputStream())
                    main.post { activity?.appearanceUpdated() }
                    true
                }.getOrDefault(false)
            }
        }
        return interactiveCommand(app, cmd, value)
    }

    private fun editApps(app: Context, cmd: String, value: String): Boolean {
        val ok = runCatching {
            val repository = LauncherApps(app)
            if (cmd == "appsOrder") {
                val data = org.json.JSONArray(value)
                require(data.length() in 1..4096)
                val ids = List(data.length()) { data.get(it) as String }
                require(ids.all { it.isNotBlank() && it.length <= 1024 } && ids.toSet().size == ids.size)
                val current = repository.orderedIds()
                require(current.toSet().containsAll(ids))
                repository.setOrder(ids, current)
                true
            } else {
                val data = JSONObject(value)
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
            }
        }.getOrDefault(false)
        if (ok) main.post { activity?.appsUpdated() }
        return ok
    }

    private fun editLive(cmd: String, value: String): Boolean {
        val ok=when(cmd){
            "liveImport"->live.importText(value)
            "liveSubscribe"->live.subscribe(value,activate=true)
            "liveSource"->live.selectSource(value)
            "liveFavorite"->live.toggleFavorite(value)
            "liveRemove"->live.removeSource(value)
            "liveDirect"->{
                val item=runCatching{JSONObject(value)}.getOrNull()
                if(item==null){textMessage.set("直播地址格式错误");return false}
                live.addDirect(item.optString("name"),item.optString("url"))
            }
            else -> false
        }
        if(!ok)textMessage.set(live.lastMessage)
        return ok
    }

    private fun interactiveCommand(app: Context, cmd: String, value: String): Boolean {
        val code=RemoteNavigation.keyCode(cmd)
        val navigation=code!=0
        if(activity?.visible!=true&&BrowserActivity.active==null&&GeckoPluginBridge.remoteState==null&&navigation){
            return systemKey(cmd,code)
        }
        var localNavigation=false
        var localEditor=false
        val result=runOnMain(FutureTask{
            val a=activity
            val localWindow=a?.visible==true&&(a.hasWindowFocus()||NativeUi.isDialogShowing()||a.hasRemotePopup())
            localNavigation=navigation&&cmd!="recents"&&(localWindow||BrowserActivity.active!=null)
            if(cmd=="inputText"){
                val focus=when {
                    NativeUi.isDialogShowing()->NativeUi.focusedDialogView()
                    BrowserActivity.active!=null->BrowserActivity.active?.currentFocus
                    localWindow->a.currentFocus
                    else->null
                }
                if(focus is android.widget.EditText){
                    localEditor=true
                    return@FutureTask if(BrowserActivity.active?.currentFocus===focus)
                        BrowserActivity.active?.remoteCommand(cmd,value)==true
                    else RemoteText.insert(focus,value)
                }
            }
            when {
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
                        val url=BrowserNavigation.resolve(value,BrowserStores(app).settings.engine())?:return@FutureTask false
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
                localWindow&&cmd !in setOf("home","recents","power")->a.command(cmd,value,code)
                else->false
            }
        },if(navigation) 3 else 5)?:return false
        if(cmd=="inputText"){
            if(result){textMessage.set("已输入到电视");return true}
            if(localEditor){textMessage.set("输入框未完整接收文字，请检查长度或格式");return false}
            if(RemoteInputService.isActive&&RemoteInputService.commit(value,500)){textMessage.set("已输入到电视");return true}
            if(adb.tryAutoConnect()){val ok=adb.sendText(value);textMessage.set(adb.message);return ok}
            return false
        }
        if(result){
            if(navigation)textMessage.set("按键已发送")
            return true
        }
        if(localNavigation){
            textMessage.set(when(cmd){
                "ok"->"当前控件无法确认，请先选择目标"
                "up","down","left","right"->"当前方向无法移动"
                else->"当前页面未处理此按键"
            })
            return false
        }
        if(cmd.startsWith("browser")||cmd.startsWith("live")||cmd.startsWith("video"))return false
        return systemKey(cmd,code)
    }

    fun stop(){
        main.post{GlobalPointer.hide()}
        AppThreads.onBoot{host.stop();CastReceiver.stop()}
    }
}
