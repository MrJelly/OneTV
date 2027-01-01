package com.tvbridge.app

import java.io.*
import java.net.*
import java.security.*
import java.util.*
import java.util.concurrent.*

internal object RemoteTiming {
    private val adbMs=ThreadLocal<Long>()
    fun start()=adbMs.remove()
    fun recordAdb(started:Long){adbMs.set((System.nanoTime()-started)/1_000_000)}
    fun header(started:Long):String {
        val tvMs=(System.nanoTime()-started)/1_000_000
        val adb=adbMs.get()
        adbMs.remove()
        return "Server-Timing: tv;dur=$tvMs"+(if(adb==null)"" else ", adb;dur=$adb")+"\r\n"
    }
}

class LanServer(
    base: File,
    html: InputStream,
    private val onFatal: ((LanServer) -> Unit)? = null,
    private val bindAddress: InetAddress? = null,
    private val commands: Commands
) : Closeable {
    fun interface TextSource { fun get():String }
    fun interface Commands { @Throws(Exception::class) fun run(command:String,value:String):Boolean }
    private val transfers=TransferFiles(base)
    private val directory=transfers.received
    private val uploadDir=transfers.prepareUploads()
    private val page=html.use{it.readBytes()}
    private val random=SecureRandom()
    private val sessions=LinkedHashMap<String,Long>(32,.75f,true)
    private val sessionFile=File(base,"paired-sessions")
    private val pool=ThreadPoolExecutor(8,8,30,TimeUnit.SECONDS,ArrayBlockingQueue(32)).apply{allowCoreThreadTimeOut(true)}
    private val playlistImports=java.util.concurrent.Semaphore(1)
    private val weatherSearches=Semaphore(1)
    private val connections=java.util.Collections.newSetFromMap(ConcurrentHashMap<Socket,Boolean>())
    private val uploads=Semaphore(1)
    private val keepAliveSlots=Semaphore(4)
    private val downloadTickets=ConcurrentHashMap<String,Pair<String,Long>>()
    private var listener:ServerSocket?=null
    @Volatile private var boundPort=0
    fun port()=boundPort
    @Volatile private var closed=false
    private var code=""
    private var scan=""
    private var codeExpires=0L
    private var failures=0
    private var blockedUntil=0L

    @Volatile private var capabilities=TextSource{"{}"}
    @Volatile private var liveData:(String)->String={"{}"}
    @Volatile private var playlistImport:((Reader)->Boolean)?=null
    fun liveImport(value:(Reader)->Boolean){playlistImport=value}
    @Volatile private var appArtwork:(String)->ByteArray?={null}
    fun appArtwork(value:(String)->ByteArray?){appArtwork=value}
    @Volatile private var appsData:(String)->String={"{}"}
    @Volatile private var weatherSearch:(String)->String={"[]"}
    fun weatherSearch(value:(String)->String){weatherSearch=value}
    @Volatile private var liveMessage=TextSource{"直播源操作失败"}
    @Volatile private var playbackData=TextSource{"{}"}
    @Volatile private var textMessage=TextSource{"请先选中电视输入框，并连接系统遥控"}
    init{

        try{if(sessionFile.isFile&&sessionFile.length()<=16384)sessionFile.readLines().filter{it.matches(Regex("[0-9a-f]{64}"))}.take(32).forEach{sessions[it]=0L}}catch(_:IOException){}
        newPin()
    }
    private val sessionWriteLock = Any()
    private fun saveSessions(tokens: List<String>){
        val temp=File(sessionFile.parentFile,"paired-sessions.tmp")
        FileOutputStream(temp).use{it.write(tokens.joinToString("\n").toByteArray(Charsets.US_ASCII));it.fd.sync()}
        if(!temp.renameTo(sessionFile)){temp.copyTo(sessionFile,true);temp.delete()}
    }
    @Synchronized fun pin():String {if(System.currentTimeMillis()>codeExpires)newPin();return code}
    @Synchronized fun scanSecret():String {pin();return scan}
    private fun newPin(){code=String.format(Locale.US,"%06d",random.nextInt(1000000));scan=randomToken();codeExpires=System.currentTimeMillis()+600000}
    fun refreshInvite():Boolean = synchronized(sessionWriteLock) {
        try{saveSessions(emptyList())}catch(_:IOException){return false}
        synchronized(this){
            newPin()
            failures=0
            blockedUntil=0
            sessions.clear()
            downloadTickets.clear()
        }
        true
    }

    @Synchronized fun hasRecentClient(now:Long=System.nanoTime()):Boolean =
        sessions.values.any{it!=0L && now-it in 0L..TimeUnit.SECONDS.toNanos(30)}

    @Synchronized private fun hasSession(token:String):Boolean {
        if(!sessions.containsKey(token))return false
        sessions[token]=System.nanoTime()
        return true
    }
    fun capabilities(value:TextSource){capabilities=value}
    fun liveData(value:(String)->String){liveData=value}
    fun appsData(value:(String)->String){appsData=value}
    fun liveMessage(value:TextSource){liveMessage=value}
    fun playbackData(value:TextSource){playbackData=value}
    fun textMessage(value:TextSource){textMessage=value}
    fun pair(candidate:String,existing:String=""):String? = synchronized(sessionWriteLock) {
        val (token, snapshot) = synchronized(this) {
            val now=System.currentTimeMillis();if(now<blockedUntil||now>codeExpires)return null
            val bytes=candidate.toByteArray()
            if(!MessageDigest.isEqual(code.toByteArray(),bytes)&&!MessageDigest.isEqual(scan.toByteArray(),bytes)){
                if(++failures>=5){blockedUntil=now+60000;failures=0};return null
            }
            if(hasSession(existing)){failures=0;return existing}
            val created=randomToken()
            created to (sessions.keys.toList().takeLast(31)+created)
        }
        saveSessions(snapshot)
        synchronized(this){
            sessions.keys.retainAll(snapshot.toSet())
            sessions[token]=System.nanoTime()
            failures=0
        }
        token
    }
    private fun randomToken()=ByteArray(32).also{random.nextBytes(it)}.joinToString(""){"%02x".format(it)}
    @Synchronized @Throws(IOException::class)
    fun start() {
        check(!closed && listener == null) { "Listener is already started or closed" }
        var lastError:IOException?=null
        for(candidate in 8888..8999){
            var pending:ServerSocket?=null
            try{
                pending = ServerSocket()
                pending.reuseAddress = true
                pending.bind(InetSocketAddress(bindAddress, candidate))
                listener = pending
                boundPort = pending.localPort
                lastError = null
                break
            }catch(e:IOException){lastError=e;try{pending?.close()}catch(_:IOException){}}
        }
        if(lastError!=null)throw lastError
        Thread({
            var failures=0
            while(!closed){
                try{
                    val server=listener?:throw IllegalStateException("LanServer listener is gone")
                    val socket=server.accept()
                    connections.add(socket)
                    if(closed){connections.remove(socket);socket.close();return@Thread}
                    failures=0
                    try{pool.execute{handle(socket)}}catch(_:RejectedExecutionException){
                        try{reply(socket.getOutputStream(),503,"服务器繁忙，请稍后再试")}catch(_:Throwable){}
                        connections.remove(socket)
                        try{socket.close()}catch(_:Throwable){}
                    }
                }catch(t:Throwable){
                    if(closed)return@Thread
                    failures++
                    android.util.Log.w("LanServer","accept failed ($failures): ${t.javaClass.simpleName} ${t.message}")
                    if(failures>=10||listener==null||listener?.isClosed==true){try{close()}catch(_:Throwable){};onFatal?.invoke(this);return@Thread}
                    try{Thread.sleep(200)}catch(_:InterruptedException){return@Thread}
                }
            }
        },"tvbridge-http").apply{isDaemon=true;start()}
    }
    private fun line(input: InputStream, socket: Socket, deadlineNanos: Long, idleMillis: Int): String {
        val remainingMillis = (deadlineNanos - System.nanoTime()) / 1_000_000
        if (remainingMillis <= 0) throw SocketTimeoutException("Header deadline exceeded")
        socket.soTimeout = minOf(idleMillis.toLong(), remainingMillis).coerceAtLeast(1).toInt()
        val out = ByteArrayOutputStream()
        while (true) {
            if (System.nanoTime() >= deadlineNanos) throw SocketTimeoutException("Header deadline exceeded")
            val c = input.read()
            if (c < 0) throw EOFException()
            if (c == 10) return out.toString("US-ASCII").replace("\r", "")
            if (out.size() >= 8192) throw IOException("Header too long")
            out.write(c)
        }
    }
    private fun handle(socket: Socket) {
        var holdingKeepAlive = false
        try {
            socket.use { s ->
                s.soTimeout=30000
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()
                var handled = 0
                while (!closed && handled < 64) {
                    val headerBudgetMillis = if (handled == 0) 15_000L else 13_000L
                    val headerDeadline = System.nanoTime() + headerBudgetMillis * 1_000_000
                    var requestLine = ""
                    try {
                        while (requestLine.isEmpty()) {
                            requestLine = line(input, s, headerDeadline, if (handled == 0) 15_000 else 3_000)
                        }
                    } catch (_: EOFException) {
                        return
                    } catch (_: SocketTimeoutException) {
                        return
                    }
                    handled++
                    val wantsKeepAlive = handled < 64 && (holdingKeepAlive || keepAliveSlots.tryAcquire().also { if (it) holdingKeepAlive = true })
                    if (!handleOne(requestLine, input, out, wantsKeepAlive, s, headerDeadline)) return
                }
            }
        } catch (_: Exception) {
        } finally {
            if (holdingKeepAlive) keepAliveSlots.release()
            connections.remove(socket)
        }
    }

    private fun handleOne(requestLine: String, input: InputStream, out: OutputStream, allowKeepAlive: Boolean, socket: Socket, headerDeadline: Long): Boolean {
        try {
            val first = requestLine.split(' ')
            if (first.size != 3) {
                reply(out, 400, "Bad request", keepAlive = false)
                return false
            }
            val headers = HashMap<String, String>()
            var total = 0
            while (true) {
                val value = try {
                    line(input, socket, headerDeadline, 30_000)
                } catch (_: SocketTimeoutException) {
                    return false
                }
                total += value.length
                if (total > 16384) {
                    reply(out, 431, "Headers too large", keepAlive = false)
                    return false
                }
                if (value.isEmpty()) break
                val colon = value.indexOf(':')
                if (colon <= 0) {
                    reply(out, 400, "Bad header", keepAlive = false)
                    return false
                }
                val headerName = value.substring(0, colon).lowercase(Locale.ROOT)
                val headerVal = value.substring(colon + 1).trim()
                val existingHeader = headers.put(headerName, headerVal)
                if (existingHeader != null && headerName in setOf("content-length", "host", "origin", "sec-fetch-site", "x-tv-token", "transfer-encoding", "connection")) {
                    reply(out, 400, "Duplicate header", keepAlive = false)
                    return false
                }
            }
            socket.soTimeout = 30_000
            if (headers.containsKey("transfer-encoding")) {
                reply(out, 411, "Content-Length required", keepAlive = false)
                return false
            }
            val clientClose = headers["connection"].orEmpty().contains("close", ignoreCase = true)
            val reqPath = first[1].substringBefore('?').substringBefore('#')
            val heavyPath = reqPath == "/files/download" || reqPath == "/upload" || reqPath == "/live/import"
            val keepAlive = allowKeepAlive && !clientClose && !heavyPath
            val method = first[0]
            val path = first[1]
            val pagePath = path.substringBefore('?').substringBefore('#')
            if (method == "GET" && pagePath in setOf("/", "/index.html", "/remote", "/remote.html")) {
                response(out, 200, "text/html; charset=utf-8", page, keepAlive)
                return keepAlive
            }
            if (method == "GET" && pagePath == "/files/download") {
                val query = path.substringAfter('?', "")
                val ticket = query.split('&').firstOrNull { it.startsWith("ticket=") }?.removePrefix("ticket=").orEmpty()
                val entry = if (ticket.matches(Regex("[0-9a-f]{32}"))) downloadTickets.remove(ticket) else null
                if (entry == null || System.currentTimeMillis() > entry.second) {
                    reply(out, 403, "下载链接已失效，请重新点击保存", keepAlive = false)
                    return false
                }
                streamFileDownload(out, entry.first)
                return false
            }
            if (method != "POST") {
                reply(out, 405, "请通过手机控制页操作，或重新扫描电视二维码。", keepAlive = false)
                return false
            }
            fun reject(code: Int, message: String): Boolean {
                val bytes = headers["content-length"]?.toLongOrNull() ?: 0
                if (bytes in 1..8192) read(input, bytes.toInt())
                reply(out, code, message, keepAlive = false)
                return false
            }
            val origin = headers["origin"]
            if (origin != null && origin != "http://${headers["host"]}") return reject(403, "Origin rejected")
            if (headers["sec-fetch-site"]?.let { it != "same-origin" } == true) return reject(403, "Same origin required")
            val length = headers["content-length"]?.toLongOrNull() ?: -1
            if (length < 0) {
                reply(out, 411, "Content-Length required", keepAlive = false)
                return false
            }
            if (path == "/pair") {
                if (length > 64) {
                    reply(out, 413, "Too large", keepAlive = false)
                    return false
                }
                val token = pair(read(input, length.toInt()), headers["x-tv-token"].orEmpty())
                reply(out, if (token == null) 403 else 200, token ?: "配对失败：请刷新电视二维码后重扫，连续失败请等待一分钟。", keepAlive)
                return keepAlive
            }
            if (!hasSession(headers["x-tv-token"].orEmpty())) return reject(401, "请重新配对")
            when (path) {
                "/status" -> {
                    if (length > 8192) return reject(413, "请求体过大")
                    if (length > 0) read(input, length.toInt())
                    response(out, 200, "application/json; charset=utf-8", capabilities.get().toByteArray(), keepAlive)
                    return keepAlive
                }
                "/live" -> {
                    if (length > 32) return reject(413, "直播版本无效")
                    response(out, 200, "application/json; charset=utf-8", liveData(read(input, length.toInt())).toByteArray(), keepAlive)
                    return keepAlive
                }
                "/playback" -> {
                    if (length > 8192) return reject(413, "请求体过大")
                    if (length > 0) read(input, length.toInt())
                    response(out, 200, "application/json; charset=utf-8", playbackData.get().toByteArray(), keepAlive)
                    return keepAlive
                }
                "/weather/search" -> {
                    if(length !in 1..256)return reject(400,"城市名无效")
                    val query=read(input,length.toInt()).trim()
                    if(query.length !in 1..40){reply(out,400,"城市名无效",keepAlive=false);return false}
                    if(!weatherSearches.tryAcquire()){reply(out,409,"正在搜索，请稍候",keepAlive=false);return false}
                    try{
                        val result=runCatching{weatherSearch(query)}.getOrNull()
                        if(result==null){reply(out,503,"天气城市搜索失败，请稍后重试",keepAlive=false);return false}
                        response(out,200,"application/json; charset=utf-8",result.toByteArray(),keepAlive)
                    }finally{weatherSearches.release()}
                    return keepAlive
                }
                "/appArtwork" -> {
                    if (length !in 1..1024) return reject(400, "无效应用")
                    val bytes = appArtwork(read(input, length.toInt()))
                    if (bytes == null) reply(out, 404, "应用图标不存在", keepAlive)
                    else response(out, 200, "image/webp", bytes, keepAlive)
                    return keepAlive
                }
                "/apps" -> {
                    if (length > 32) return reject(413, "应用版本无效")
                    response(out, 200, "application/json; charset=utf-8", appsData(read(input, length.toInt())).toByteArray(), keepAlive)
                    return keepAlive
                }
                "/apps/order" -> {
                    if(length>256*1024)return reject(413,"排序列表过长")
                    val ok=commands.run("appsOrder",read(input,length.toInt()))
                    reply(out,if(ok)200 else 409,if(ok)"排序已保存" else "应用列表有变化，请刷新后重试",keepAlive)
                    return keepAlive
                }
                "/files" -> {
                    if (length > 32) return reject(413, "页码无效")
                    val request=read(input,length.toInt())
                    val page=request.removePrefix("page:").toIntOrNull()
                    if(request.isNotEmpty() && (!request.startsWith("page:")||page==null||page<0)){
                        reply(out,400,"页码无效",keepAlive)
                        return keepAlive
                    }
                    val files=directory.listFiles{f->f.isFile&&TransferFiles.visible(f.name)}.orEmpty()
                        .sortedWith(compareByDescending<File>{it.lastModified()}.thenBy{it.name})
                    val pageSize=100
                    val index=(page?:0).coerceAtMost((files.size-1).coerceAtLeast(0)/pageSize)
                    val start=index*pageSize
                    val rows=files.subList(start,minOf(start+pageSize,files.size)).joinToString(",", "[", "]") {
                        "{\"name\":${quote(it.name)},\"size\":${it.length()}}"
                    }
                    val json=if(page==null)rows else
                        """{"page":$index,"pageSize":$pageSize,"total":${files.size},"files":$rows}"""
                    response(out, 200, "application/json; charset=utf-8", json.toByteArray(), keepAlive)
                    return keepAlive
                }
                "/files/delete" -> {
                    if (length !in 1..1024) return reject(400, "无效文件名")
                    val name = read(input, length.toInt())
                    if (name.any { it == '\\' || it.isISOControl() }) {
                        reply(out, 400, "无效文件名", keepAlive)
                        return keepAlive
                    }
                    val file = File(directory, name)
                    val canonical = file.canonicalFile
                    if (file.name != name || !TransferFiles.visible(name) || canonical.parentFile != directory.canonicalFile || canonical.name != name) {
                        reply(out, 400, "无效文件名", keepAlive)
                        return keepAlive
                    }
                    if (!file.isFile) {
                        reply(out, 404, "文件已不存在", keepAlive)
                        return keepAlive
                    }
                    val deleted = file.delete()
                    reply(out, if (deleted) 200 else 409, if (deleted) "已删除文件" else "无法删除文件", keepAlive)
                    return keepAlive
                }
                "/files/download-ticket" -> {
                    if (length !in 1..1024) return reject(400, "无效文件名")
                    val name = read(input, length.toInt())
                    val file = validReceivedFile(name)
                    if (file == null) {
                        reply(out, 400, "无效文件名", keepAlive)
                        return keepAlive
                    }
                    if (!file.isFile) {
                        reply(out, 404, "文件已不存在", keepAlive)
                        return keepAlive
                    }
                    val now = System.currentTimeMillis()
                    if (downloadTickets.size >= 64) {
                        for ((key, entry) in downloadTickets) {
                            if (entry.second < now) downloadTickets.remove(key, entry)
                        }
                        if (downloadTickets.size >= 64) downloadTickets.clear()
                    }
                    val bytes = ByteArray(16).also { random.nextBytes(it) }
                    val ticket = bytes.joinToString("") { "%02x".format(it) }
                    downloadTickets[ticket] = name to (now + 60_000L)
                    reply(out, 200, ticket, keepAlive)
                    return keepAlive
                }
                "/files/download" -> {
                    if (length !in 1..1024) return reject(400, "无效文件名")
                    val name = read(input, length.toInt())
                    if (name.any { it == '\\' || it.isISOControl() }) {
                        reply(out, 400, "无效文件名", keepAlive)
                        return keepAlive
                    }
                    val file = File(directory, name)
                    val canonical = file.canonicalFile
                    if (file.name != name || !TransferFiles.visible(name) || canonical.parentFile != directory.canonicalFile || canonical.name != name) {
                        reply(out, 400, "无效文件名", keepAlive)
                        return keepAlive
                    }
                    if (!file.isFile) {
                        reply(out, 404, "文件已不存在", keepAlive)
                        return keepAlive
                    }
                    val conn = if (keepAlive) "keep-alive\r\nKeep-Alive: timeout=3, max=64" else "close"
                    val encoded = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
                    val head = "HTTP/1.1 200 Response\r\nContent-Type: application/octet-stream\r\nContent-Length: ${file.length()}\r\nContent-Disposition: attachment; filename*=UTF-8''$encoded\r\nConnection: $conn\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n\r\n"
                    out.write(head.toByteArray(Charsets.US_ASCII))
                    file.inputStream().use { it.copyTo(out, 65536) }
                    out.flush()
                    return keepAlive
                }
                "/live/import", "/live/subscribe" -> {
                    if (length > if (path.endsWith("import")) 20 * 1024 * 1024 else 8192) {
                        reply(out, 413, "节目单超过大小限制", keepAlive = false)
                        return false
                    }
                    if(!playlistImports.tryAcquire()){
                        reply(out,409,"已有节目单正在导入，请稍后重试",keepAlive=false)
                        return false
                    }
                    try{
                        val importer=playlistImport
                        val ok = if(path.endsWith("import")&&importer!=null)importer(HttpBodies.reader(input,length.toInt()))
                            else commands.run(if (path.endsWith("import")) "liveImport" else "liveSubscribe", read(input, length.toInt()))
                        reply(out, if (ok) 200 else 409, liveMessage.get(), keepAlive)
                    }finally{playlistImports.release()}
                    return keepAlive
                }
                "/command" -> {
                    if (length > 8192) {
                        reply(out, 413, "输入过长", keepAlive = false)
                        return false
                    }
                    val body = read(input, length.toInt())
                    val split = body.indexOf('\n')
                    val cmd = if (split < 0) body else body.substring(0, split)
                    val value = if (split < 0) "" else body.substring(split + 1)
                    val importsPlaylist = cmd == "liveImport" || cmd == "liveSubscribe"
                    if (importsPlaylist && !playlistImports.tryAcquire()) {
                        reply(out,409,"已有节目单正在导入，请稍后重试",keepAlive=false)
                        return false
                    }
                    val timed=RemoteNavigation.keyCode(cmd)!=0
                    val started=if(timed)System.nanoTime() else 0L
                    if(timed)RemoteTiming.start()
                    val ok = try { commands.run(cmd, value) } finally {
                        if (importsPlaylist) playlistImports.release()
                    }
                    val detail = textMessage.get()
                    reply(
                        out,
                        if (ok) 200 else 409,
                        when {
                            cmd == "inputText" -> detail
                            ok && detail.isNotBlank() -> detail
                            ok -> "已执行"
                            detail.isNotBlank() -> detail
                            else -> "操作未完成，请检查电视连接。"
                        },
                        keepAlive,
                        if(timed)RemoteTiming.header(started) else ""
                    )
                    return keepAlive
                }
            }
            if (path.startsWith("/upload?name=")) {
                upload(input, out, path, length)
                return false
            }
            if (length > 8192) {
                reply(out, 404, "Not found", keepAlive = false)
                return false
            }
            if (length > 0) read(input, length.toInt())
            reply(out, 404, "Not found", keepAlive)
            return keepAlive
        } catch (t: Throwable) {
            android.util.Log.w("LanServer", "handle failed: ${t.javaClass.simpleName} ${t.message}")
            try {
                reply(out, 500, "服务器内部错误", keepAlive = false)
            } catch (_: Throwable) {
            }
            return false
        }
    }

    private fun upload(input: InputStream, out: OutputStream, path: String, length: Long) {
        if (length > 1073741824) {
            reply(out, 413, "单个文件最大 1 GB", keepAlive = false)
            return
        }
        if (!uploads.tryAcquire()) {
            reply(out, 409, "另一文件正在上传", keepAlive = false)
            return
        }
        var partial: File? = null
        try {
            if (length + 67108864 > directory.usableSpace) {
                reply(out, 507, "电视存储空间不足", keepAlive = false)
                return
            }
            val rawName = try {
                URLDecoder.decode(path.substringAfter("/upload?name="), "UTF-8")
            } catch (_: IllegalArgumentException) {
                reply(out, 400, "无效文件名", keepAlive = false)
                return
            }
            var name = rawName.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            while (name.endsWith(".part")) name = name.removeSuffix(".part")
            name = name.takeLast(120)
            if (name.isBlank() || name == "." || name == "..") {
                reply(out, 400, "无效文件名", keepAlive = false)
                return
            }
            val id = UUID.randomUUID().toString()
            partial = File(uploadDir, "$id.part")
            val uploadDeadline = System.nanoTime() + 10L * 60L * 1_000_000_000L
            partial.outputStream().buffered().use { file ->
                val buffer = ByteArray(65536)
                var remaining = length
                while (remaining > 0) {
                    if (System.nanoTime() > uploadDeadline) throw SocketTimeoutException("Upload timeout")
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (n < 0) throw EOFException()
                    file.write(buffer, 0, n)
                    remaining -= n
                }
            }
            val target = File(directory, id.take(8) + "_" + name)
            check(partial.renameTo(target)) { "保存失败" }

            reply(out, 200, "已保存：${target.name}", keepAlive = false)
        } catch (_: SocketTimeoutException) {
            reply(out, 408, "上传超时，请重新发送", keepAlive = false)
        } finally {
            partial?.takeIf { it.exists() }?.delete()
            uploads.release()
        }
    }

    private fun read(input: InputStream, count: Int): String = HttpBodies.readText(input,count)

    private fun quote(value: String) = buildString {
        append('"')
        for (c in value) {
            if (c == '"' || c == '\\') append('\\')
            if (c < ' ') append(String.format(Locale.US, "\\u%04x", c.code)) else append(c)
        }
        append('"')
    }

    private fun validReceivedFile(name: String): File? {
        if (name.any { it == '\\' || it.isISOControl() }) return null
        val file = File(directory, name)
        val canonical = file.canonicalFile
        if (file.name != name || !TransferFiles.visible(name) || canonical.parentFile != directory.canonicalFile || canonical.name != name) return null
        return file
    }

    private fun streamFileDownload(out: OutputStream, name: String) {
        val file = validReceivedFile(name)
        if (file == null) {
            reply(out, 400, "无效文件名", keepAlive = false)
            return
        }
        if (!file.isFile) {
            reply(out, 404, "文件已不存在", keepAlive = false)
            return
        }
        val encoded = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val head = "HTTP/1.1 200 Response\r\nContent-Type: application/octet-stream\r\nContent-Length: ${file.length()}\r\nContent-Disposition: attachment; filename*=UTF-8''$encoded\r\nConnection: close\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\n\r\n"
        out.write(head.toByteArray(Charsets.US_ASCII))
        file.inputStream().use { it.copyTo(out, 65536) }
        out.flush()
    }

    private fun reply(out: OutputStream, status: Int, text: String, keepAlive: Boolean = false,timing:String="") =
        response(out, status, "text/plain; charset=utf-8", text.toByteArray(), keepAlive,timing)

    private fun response(out: OutputStream, status: Int, type: String, bytes: ByteArray, keepAlive: Boolean = false,timing:String="") {
        val conn = if (keepAlive) "keep-alive\r\nKeep-Alive: timeout=3, max=64" else "close"
        val headers = "HTTP/1.1 $status Response\r\n${timing}Content-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: $conn\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nContent-Security-Policy: default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; img-src 'self' blob:; frame-ancestors 'none'; base-uri 'none'\r\n\r\n"
        out.write(headers.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    @Synchronized override fun close() {
        closed = true
        try { listener?.close() } catch (_: IOException) {}
        connections.forEach { try { it.close() } catch (_: IOException) {} }
        pool.shutdownNow()
    }
}
