package com.tvbridge.app

import android.content.*
import android.content.pm.PackageManager
import org.json.JSONArray

class LauncherApps(context:Context){
    private val context=context.applicationContext
    companion object{
        const val STOCK_HOME_ID="one:stock-home"
        private val orderLock=Any()
        private val scanLock=Any()
        private val revision=java.util.concurrent.atomic.AtomicLong()
        private data class Catalog(val pm:PackageManager,val revision:Long,val entries:List<Entry>,val stock:Entry?,val scannedAt:Long)
        @Volatile private var catalog:Catalog?=null
        private val squares=object:android.util.LruCache<String,android.graphics.Bitmap>(OneApplication.cacheBytes(6,3)){override fun sizeOf(key:String,value:android.graphics.Bitmap)=value.byteCount}
        private val tints:MutableMap<String,Int> = java.util.concurrent.ConcurrentHashMap()
        fun trimMemory(critical:Boolean){
            if(critical)squares.evictAll() else squares.trimToSize(squares.maxSize()/2)
        }
        fun trimUnusedIcons(retained:Collection<Entry>){
            val keep=retained.mapTo(hashSetOf()){ "${it.component.flattenToString()}:${it.updated}" }
            squares.snapshot().keys.filterNot{it in keep}.forEach{squares.remove(it)}
        }
        fun refreshIfStale(){
            val current=catalog?:return
            if(current.revision==revision.get() && android.os.SystemClock.elapsedRealtime()-current.scannedAt>=60_000L)
                revision.compareAndSet(current.revision,current.revision+1)
        }
        fun invalidateCatalog(){revision.incrementAndGet()}

        internal fun mergeOrder(saved:List<String>,defaults:List<String>):List<String>{
            val available=defaults.toMutableSet()
            return saved.filter{available.remove(it)}+defaults.filter{available.remove(it)}
        }
    }
    data class Entry(val component:ComponentName,val label:String,val category:String=Intent.CATEGORY_LAUNCHER,val updated:Long=0)
    private val prefs=context.getSharedPreferences("launcher-apps",Context.MODE_PRIVATE)
    fun stockHomeEntry():Entry?{
        if(android.os.Looper.myLooper()!==android.os.Looper.getMainLooper())installed()
        return catalog?.takeIf{it.pm===context.packageManager}?.stock
    }
    private fun resolveStockHome():Entry?{
        val component=DesktopTakeover.originalHome(context)?:return null
        val stamp=try{context.packageManager.getPackageInfo(component.packageName,0).lastUpdateTime}catch(_:Exception){0L}
        return Entry(component,"原桌面","",stamp)
    }
    fun catalogReady()=catalog?.let{it.pm===context.packageManager && it.revision==revision.get()}==true
    fun catalogEmpty()=catalog?.entries.isNullOrEmpty()

    fun installed():List<Entry>{
        val pm=context.packageManager
        val snapshot=catalog?.takeIf{it.pm===pm}
        if(snapshot?.revision==revision.get() || android.os.Looper.myLooper()===android.os.Looper.getMainLooper())
            return snapshot?.entries.orEmpty()
        return synchronized(scanLock){
            catalog?.takeIf{it.pm===pm && it.revision==revision.get()}?.let{return@synchronized it.entries}
            val version=revision.get()
            val entries=scan(pm)?:return@synchronized catalog?.takeIf{it.pm===pm}?.entries.orEmpty()
            val stock=runCatching{resolveStockHome()}.getOrElse{catalog?.takeIf{it.pm===pm}?.stock}
            if(version==revision.get())catalog=Catalog(pm,version,entries,stock,android.os.SystemClock.elapsedRealtime())
            entries
        }
    }

    private fun scan(pm:PackageManager):List<Entry>?{
        val found=linkedMapOf<String,Entry>()
        for(category in listOf(Intent.CATEGORY_LEANBACK_LAUNCHER,Intent.CATEGORY_LAUNCHER,"android.intent.category.APPSTORE_LAUNCHER")){
            val matches=try{pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category),0)}
            catch(_:RuntimeException){
                if(category==Intent.CATEGORY_LAUNCHER||catalog?.pm===pm&&catalog?.entries?.any{it.category==category}==true)return null
                continue
            }
            for(result in matches){
                val info=result.activityInfo?:continue
                if(info.packageName==context.packageName||!info.exported||!info.enabled||found.containsKey(info.packageName))continue
                runCatching{
                    val stamp=try{pm.getPackageInfo(info.packageName,0).lastUpdateTime}catch(_:PackageManager.NameNotFoundException){0L}
                    found[info.packageName]=Entry(ComponentName(info.packageName,info.name),result.loadLabel(pm).toString(),category,stamp)
                }
            }
        }
        for((component,fallbackLabel) in listOf(
            ComponentName("com.gitv.dvb.live","com.gitv.dvb.live.activity.PlayActivity") to null,
            ComponentName("com.xiaomi.mitv.appstore","com.xiaomi.mitv.appstore.MainActivity") to null,
            ComponentName("com.xiaomi.mitv.mediaexplorer","com.xiaomi.mitv.mediaexplorer.NewScraperMainEntryActivity") to null,
            ComponentName("com.xiaomi.smarthome.tv","com.xiaomi.smarthome.tv.ui.MainActivity") to null,
            ComponentName("com.sony.dtv.searchapp","com.ktcp.aiagent.xwability.activity.VoipHomeActivity") to "小微畅聊"
        )){
            if(component.packageName in found)continue
            runCatching{
                pm.getActivityInfo(component,0).takeIf{it.exported&&it.enabled&&it.applicationInfo.enabled}?.let{info->
                    val label=info.loadLabel(pm).toString().takeIf{it.isNotBlank()&&it!=component.packageName}?:fallbackLabel?:component.packageName
                    val stamp=try{pm.getPackageInfo(component.packageName,0).lastUpdateTime}catch(_:PackageManager.NameNotFoundException){0L}
                    found[component.packageName]=Entry(component,label,category="",updated=stamp)
                }
            }
        }
        return found.values.sortedBy{it.label.lowercase()}
    }
    private fun rasterize(original:android.graphics.drawable.Drawable):android.graphics.Bitmap {
        val image=android.graphics.Bitmap.createBitmap(128,128,android.graphics.Bitmap.Config.ARGB_8888)
        val w=original.intrinsicWidth.coerceAtLeast(1);val h=original.intrinsicHeight.coerceAtLeast(1);val scale=128f/maxOf(w,h)
        val width=(w*scale).toInt();val height=(h*scale).toInt()
        original.setBounds((128-width)/2,(128-height)/2,(128+width)/2,(128+height)/2);original.draw(android.graphics.Canvas(image))
        return image
    }

    fun cachedSquare(entry:Entry) = squares.get(artKey(entry))?.let {
        android.graphics.drawable.BitmapDrawable(context.resources,it)
    }

    private val tileMagic = 0x4F4E4554
    private val artVersion = 8
    private val artSize = 192

    private fun artKey(entry: Entry) = "${entry.component.flattenToString()}:${entry.updated}"

    private fun tileFile(entry: Entry): java.io.File {
        val dir = java.io.File(context.cacheDir, "tiles")
        if (!dir.isDirectory) dir.mkdirs()
        return java.io.File(dir, entry.component.packageName + ".tile")
    }

    fun tileTint(entry: Entry): Int = tints[artKey(entry)] ?: 0

    private inline fun <T> readTile(entry: Entry, read: (java.io.DataInputStream, Int) -> T?): T? {
        val file = tileFile(entry)
        if (!file.isFile || file.length() !in 21L..(512L * 1024)) return null
        return runCatching {
            java.io.DataInputStream(file.inputStream().buffered()).use { input ->
                if (input.readInt() != tileMagic || input.readLong() != entry.updated || input.readInt() != artVersion) return null
                val tint = input.readInt()
                read(input, tint)
            }
        }.getOrNull()
    }

    private fun loadTileArt(entry: Entry) = readTile(entry) { input, tint ->
        val bitmap = android.graphics.BitmapFactory.decodeStream(input) ?: return@readTile null
        val key = artKey(entry)
        if (tint != 0) tints[key] = tint
        squares.put(key, bitmap)
        bitmap
    }

    private fun writeTileArt(entry: Entry, bitmap: android.graphics.Bitmap, tint: Int) {
        runCatching {
            val file = tileFile(entry)
            val tmp = java.io.File.createTempFile(file.name, ".tmp", file.parentFile)
            try {
                java.io.DataOutputStream(tmp.outputStream().buffered()).use { out ->
                    out.writeInt(tileMagic)
                    out.writeLong(entry.updated)
                    out.writeInt(artVersion)
                    out.writeInt(tint)
                    check(bitmap.compress(android.graphics.Bitmap.CompressFormat.WEBP, 90, out))
                }
                check(tmp.renameTo(file))
            } finally {
                tmp.delete()
            }
        }
    }

    fun packageChanged(pkg:String,removed:Boolean){
        invalidateCatalog()
        val prefix="$pkg/"
        squares.snapshot().keys.filter{it.startsWith(prefix)}.forEach{squares.remove(it)}
        for(key in tints.keys)if(key.startsWith(prefix))tints.remove(key)
        if(removed){
            clearBootAppOfPackage(pkg)
            synchronized(orderLock){
                val editor=prefs.edit()
                fun removeComponents(key:String):List<String> {
                    val before=readIds(key).orEmpty()
                    val remaining=before.filterNot{it.startsWith(prefix)}
                    if(remaining.size!=before.size)editor.putString(key,JSONArray(remaining).toString())
                    return remaining
                }
                removeComponents(Defaults.ORDER_KEY)
                removeComponents("home_hidden")
                prefs.all.keys.filter{it.startsWith("home_title:$prefix")}.forEach{editor.remove(it)}
                val folders=folderNames().filter{name->
                    val key="home_folder:$name"
                    val keep=removeComponents(key).isNotEmpty()
                    if(!keep)editor.remove(key)
                    keep
                }
                editor.putString("home_folders",JSONArray(folders).toString()).apply()
            }
        }
        if('/' !in pkg)AppThreads.onIo{java.io.File(context.cacheDir,"tiles/$pkg.tile").delete()}
    }

    private fun dominantTint(bitmap: android.graphics.Bitmap): Int {
        var r = 0.0
        var g = 0.0
        var b = 0.0
        var weight = 0.0
        val stepX = maxOf(1, bitmap.width / 24)
        val stepY = maxOf(1, bitmap.height / 24)
        val hsv = FloatArray(3)
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if (android.graphics.Color.alpha(pixel) >= 200) {
                    android.graphics.Color.RGBToHSV(android.graphics.Color.red(pixel), android.graphics.Color.green(pixel), android.graphics.Color.blue(pixel), hsv)
                    val neutralExtreme = hsv[1] < 0.15f && (hsv[2] > 0.88f || hsv[2] < 0.15f)
                    val w = if (neutralExtreme) 0.02 else 0.05 + (hsv[1] * hsv[1]).toDouble()
                    r += android.graphics.Color.red(pixel) * w
                    g += android.graphics.Color.green(pixel) * w
                    b += android.graphics.Color.blue(pixel) * w
                    weight += w
                }
                x += stepX
            }
            y += stepY
        }
        if (weight <= 0.0) return 0
        return android.graphics.Color.rgb((r / weight).toInt(), (g / weight).toInt(), (b / weight).toInt())
    }

    private fun tintBase(canvas: android.graphics.Canvas, size: Int, tint: Int) {
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        val hsv = FloatArray(3)
        if (tint != 0) android.graphics.Color.RGBToHSV(android.graphics.Color.red(tint), android.graphics.Color.green(tint), android.graphics.Color.blue(tint), hsv)
        val top: Int
        val bottom: Int
        if (tint != 0 && hsv[1] > 0.08f) {
            hsv[1] = hsv[1].coerceIn(0.5f, 0.85f)
            hsv[2] = 0.56f
            top = android.graphics.Color.HSVToColor(hsv)
            hsv[2] = 0.40f
            bottom = android.graphics.Color.HSVToColor(hsv)
        } else {
            top = 0xff4a4a52.toInt()
            bottom = 0xff2e2e35.toInt()
        }
        paint.shader = android.graphics.LinearGradient(0f, 0f, 0f, size.toFloat(), top, bottom, android.graphics.Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, size.toFloat(), size.toFloat(), paint)
    }

    fun squareIcon(entry: Entry): android.graphics.drawable.Drawable? {
        val key = artKey(entry)
        cachedSquare(entry)?.let { return it }
        loadTileArt(entry)?.let { return android.graphics.drawable.BitmapDrawable(context.resources, it) }
        val size = artSize
        val pm = context.packageManager
        val resolved = try { pm.getActivityIcon(entry.component) } catch (_: Exception) { null }
        val original = resolved ?: return null
        val out = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(out)
        val raster = rasterize(original)
        val tint: Int
        try {
            tint = dominantTint(raster)
            if (tint != 0) tints[key] = tint
            if (android.os.Build.VERSION.SDK_INT >= 26 && original is android.graphics.drawable.AdaptiveIconDrawable) {
                tintBase(canvas, size, tint)
                val lo = -size / 5
                val hi = size + size / 5
                original.background?.let { it.setBounds(lo, lo, hi, hi); it.draw(canvas) }
                original.foreground?.let { it.setBounds(lo, lo, hi, hi); it.draw(canvas) }
            } else {
                val bitmap = raster
                val iw = original.intrinsicWidth.coerceAtLeast(1)
                val ih = original.intrinsicHeight.coerceAtLeast(1)
                val nearSquare = maxOf(iw, ih) <= minOf(iw, ih) * 1.25f
                val solidArtwork = isOpaque(bitmap, roundedCorners = nearSquare)
                if (solidArtwork && nearSquare) {
                    val side = minOf(bitmap.width, bitmap.height)
                    val edge = (0..side / 12).firstOrNull { bitmap.hasOpaqueEdgeCenters(it) } ?: 0
                    val edgeBg = bitmap.edgeCenterColor(edge)
                    if (edgeBg != 0) canvas.drawColor(edgeBg) else tintBase(canvas, size, tint)
                    val cropSide = (side - 2 * edge).coerceAtLeast(1)
                    val drawScale = size.toFloat() / cropSide.toFloat()
                    val drawW = bitmap.width * drawScale
                    val drawH = bitmap.height * drawScale
                    val dl = ((size - drawW) / 2f).toInt()
                    val dt = ((size - drawH) / 2f).toInt()
                    original.setBounds(dl, dt, dl + drawW.toInt(), dt + drawH.toInt())
                    original.draw(canvas)
                } else if (solidArtwork) {
                    tintBase(canvas, size, tint)
                    val inner = size * 0.88f
                    val s = inner / maxOf(iw, ih)
                    val dw = iw * s
                    val dh = ih * s
                    original.setBounds(((size - dw) / 2).toInt(), ((size - dh) / 2).toInt(), ((size + dw) / 2).toInt(), ((size + dh) / 2).toInt())
                    original.draw(canvas)
                } else {
                    tintBase(canvas, size, tint)
                    val inner = size * 0.76f
                    val s = inner / maxOf(iw, ih)
                    val dw = iw * s
                    val dh = ih * s
                    original.setBounds(((size - dw) / 2).toInt(), ((size - dh) / 2).toInt(), ((size + dw) / 2).toInt(), ((size + dh) / 2).toInt())
                    original.draw(canvas)
                }
            }
        } finally {
            raster.recycle()
        }
        squares.put(key, out)
        writeTileArt(entry, out, tint)
        return android.graphics.drawable.BitmapDrawable(context.resources, out)
    }

    fun squareIconWebp(entry: Entry) = readTile(entry) { input, _ ->
        input.readBytes().takeIf { it.isNotEmpty() }
    }

    private fun android.graphics.Bitmap.edgeCenterColor(inset: Int): Int {
        val x = width / 2
        val y = height / 2
        val pts = intArrayOf(getPixel(x, inset), getPixel(x, height - 1 - inset), getPixel(inset, y), getPixel(width - 1 - inset, y))
        var r = 0; var g = 0; var b = 0; var n = 0
        for (p in pts) {
            if (android.graphics.Color.alpha(p) >= 240) {
                r += android.graphics.Color.red(p); g += android.graphics.Color.green(p); b += android.graphics.Color.blue(p); n++
            }
        }
        return if (n > 0) android.graphics.Color.rgb(r / n, g / n, b / n) else 0
    }

    private fun android.graphics.Bitmap.hasOpaqueEdgeCenters(inset: Int): Boolean {
        val x = width / 2
        val y = height / 2
        return android.graphics.Color.alpha(getPixel(x, inset)) >= 250 &&
            android.graphics.Color.alpha(getPixel(x, height - 1 - inset)) >= 250 &&
            android.graphics.Color.alpha(getPixel(inset, y)) >= 250 &&
            android.graphics.Color.alpha(getPixel(width - 1 - inset, y)) >= 250
    }

    private fun isOpaque(bitmap: android.graphics.Bitmap, roundedCorners: Boolean = false): Boolean {
        val stepX = maxOf(1, bitmap.width / 16)
        val stepY = maxOf(1, bitmap.height / 16)
        var total = 0
        var clear = 0
        val insetX = if (roundedCorners) bitmap.width / 6 else 0
        val insetY = if (roundedCorners) bitmap.height / 6 else 0
        var y = insetY
        while (y < bitmap.height - insetY) {
            var x = insetX
            while (x < bitmap.width - insetX) {
                total++
                if (android.graphics.Color.alpha(bitmap.getPixel(x, y)) < 250) clear++
                x += stepX
            }
            y += stepY
        }
        return total > 0 && clear * 50 <= total
    }
    private fun readIds(key:String):List<String>? = try{val raw=prefs.getString(key,null)?:return null;val a=JSONArray(raw);(0 until a.length()).map{a.getString(it)}}catch(_:Exception){null}
    private fun writeIds(key:String,ids:List<String>){prefs.edit().putString(key,JSONArray(ids).toString()).apply()}
    private object Defaults{
        const val ORDER_KEY="app-order-v2"
        val preferredOrder=listOf("com.ktcp.video","com.gitvdemo.video","com.cibn.tv","com.hunantv.license","com.xiaodianshi.tv.yst","com.netflix.ninja","com.google.android.youtube.tv","com.apple.atve.androidtv.appletv","com.disney.disneyplus","com.amazon.amazonvideo.livingroom","com.hbo.hbonow","com.spotify.tv.android","com.mitv.mivideoplayer","com.quark.yun.tv")
        val utilityOrder=listOf("com.xiaomi.mitv.settings","com.android.tv.settings","com.xiaomi.mitv.tvmanager","com.mitv.tvhome","com.google.android.tvlauncher","com.google.android.apps.tv.launcherx")
        fun isUtility(pkg:String)=pkg in utilityOrder||pkg.startsWith("com.android.")
        val defaultComparator=compareBy<Entry>({preferredOrder.indexOf(it.component.packageName).let{i->if(i<0)Int.MAX_VALUE else i}},{if(isUtility(it.component.packageName))1 else 0},{utilityOrder.indexOf(it.component.packageName)},{it.label.lowercase()})
    }
    fun orderedIds(installedEntries:List<Entry> = installed(),stock:Entry? = stockHomeEntry()):List<String> {
        val modules=AppModules.all.map{it.id}
        val defaults=modules+installedEntries.sortedWith(Defaults.defaultComparator).map{it.component.flattenToString()}+listOfNotNull(stock?.let{STOCK_HOME_ID})
        val saved=readIds(Defaults.ORDER_KEY).orEmpty()
        return mergeOrder(if(saved.none{it in modules})modules+saved else saved,defaults)
    }
    fun setOrder(ids:List<String>,current:List<String> = orderedIds())=synchronized(orderLock){
        val valid=current.toSet()
        val chosen=ids.filter{it in valid}.distinct()
        val modules=AppModules.all.map{it.id}
        val order=if(chosen.none{it in modules})modules+chosen else chosen
        val merged=mergeOrder(order,current)
        val saved=readIds(Defaults.ORDER_KEY).orEmpty()
        val next=merged.iterator()
        val result=saved.mapNotNull{if(it !in valid)it else if(next.hasNext())next.next() else null}
        writeIds(Defaults.ORDER_KEY,result+next.asSequence().toList())
    }
    fun hiddenIds()=readIds("home_hidden").orEmpty()
    fun setHidden(id:String,hidden:Boolean)=synchronized(orderLock){
        val ids=hiddenIds()
        writeIds("home_hidden",if(hidden)(ids+id).distinct() else ids-id)
    }
    fun folderNames()=readIds("home_folders").orEmpty()
    fun folderMembers(name:String)=readIds("home_folder:"+name).orEmpty()
    fun folderLayout(order:List<String>):Map<String,List<String>> = synchronized(orderLock){
        val positions=order.withIndex().associate{it.value to it.index}
        folderNames().associateWith{folder->
            folderMembers(folder).filter{it in positions}.distinct().sortedBy{positions.getValue(it)}
        }.filterValues{it.isNotEmpty()}
    }
    fun moveToFolder(id:String,name:String?)=synchronized(orderLock){
        val folders=folderNames()
        val names=if(name==null)folders else (folders+name).distinct()
        val editor=prefs.edit()
        val remaining=names.filter{folder->
            val before=folderMembers(folder)
            val after=if(folder==name)(before+id).distinct() else before-id
            if(after.isEmpty())editor.remove("home_folder:"+folder)
            else if(after!=before)editor.putString("home_folder:"+folder,JSONArray(after).toString())
            after.isNotEmpty()
        }
        editor.putString("home_folders",JSONArray(remaining).toString()).apply()
    }
    fun renameFolder(old:String,name:String):Boolean=synchronized(orderLock){
        val folders=folderNames()
        if(old !in folders||name.isBlank()||name in folders)return@synchronized false
        prefs.edit().putString("home_folders",JSONArray(folders.map{if(it==old)name else it}).toString())
            .putString("home_folder:"+name,JSONArray(folderMembers(old)).toString()).remove("home_folder:"+old).apply()
        true
    }
    fun dissolveFolder(name:String)=synchronized(orderLock){
        prefs.edit().putString("home_folders",JSONArray(folderNames()-name).toString())
            .remove("home_folder:"+name).apply()
    }
    fun bootApp():String?{
        val startup=context.getSharedPreferences("startup",0)
        return startup.getString("boot_app",null)?:if(startup.getBoolean("live",false))"module:live" else null
    }
    fun clearBootAppOfPackage(pkg:String){
        val startup=context.getSharedPreferences("startup",0)
        val id=startup.getString("boot_app",null)?:return
        if(!id.startsWith("module:")&&id.substringBefore("/")==pkg)startup.edit().remove("boot_app").apply()
    }
    fun toggleBootApp(id:String):Boolean{
        val enable=bootApp()!=id
        context.getSharedPreferences("startup",0).edit().putString("boot_app",if(enable)id else null).remove("live").apply()
        return enable
    }
    fun displayTitle(id:String,fallback:String)=prefs.getString("home_title:"+id,null)?:fallback
    fun setTitle(id:String,name:String){
        prefs.edit().putString("home_title:"+id,name.takeIf{it.isNotBlank()}).apply()
    }
    fun appTitle(id:String)=(AppModules.all.firstOrNull{it.id==id}?.title
        ?:installed().firstOrNull{it.component.flattenToString()==id}?.label
        ?:if(id==STOCK_HOME_ID)stockHomeEntry()?.label else null)?.let{displayTitle(id,it)}

    fun bootTargetTitle(id:String):String? {
        AppModules.all.firstOrNull{it.id==id}?.let{return displayTitle(id,it.title)}
        val component=ComponentName.unflattenFromString(id)?:return null
        val title=runCatching{context.packageManager.getActivityInfo(component,0).loadLabel(context.packageManager).toString()}
            .getOrDefault(component.packageName)
        return displayTitle(id,title)
    }

    // Resolve only at launch. The stored tile, folder and boot IDs must survive firmware updates.
    private fun start(component:ComponentName, homes:Set<ComponentName>, category:String=""):Boolean {
        val target=DesktopPolicy.launchTarget(context,component,homes) ?: return false
        val intent=Intent(Intent.ACTION_MAIN).setComponent(target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        if(target==component && category.isNotEmpty())intent.addCategory(category)
        return try{context.startActivity(intent);true}catch(_:RuntimeException){false}
    }

    fun launchBootTarget(id:String):Boolean {
        val component=ComponentName.unflattenFromString(id)?:return false
        val homes=DesktopTakeover.homes(context)
        val homeTarget=component.packageName!=context.packageName&&homes.any{it.packageName==component.packageName}
        if(homeTarget)DesktopGuardService.allowStockLauncher(true,component.packageName)
        val opened=start(component,homes)
        if(opened)DesktopRecovery.noteLeftForApp()
        else if(homeTarget)DesktopGuardService.allowStockLauncher(false)
        return opened
    }

    fun launch(entry:Entry):Boolean {
        if(entry.component.packageName in setOf("com.android.settings","com.android.tv.settings","com.changhong.easysetting")){
            val intent=ChanghongSettings.intent(context)
            if(intent!=null&&ChanghongSettings.open(context,intent)){BootOpen.done(context);return true}
        }
        val homes=DesktopTakeover.homes(context)
        fun direct()=start(entry.component,homes,entry.category)
        val stock=homes.any{it.packageName==entry.component.packageName}||
            stockHomeEntry()?.component?.packageName==entry.component.packageName
        val opened=if(stock)DesktopGuardService.openStock(context,entry.component,::direct)else direct()
        if(opened&&!stock)DesktopRecovery.noteLeftForApp()
        if(!opened)DesktopGuardService.allowStockLauncher(false)
        if(opened)BootOpen.done(context)
        return opened
    }
}
