package com.tvbridge.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.*
import android.os.*
import android.view.*
import android.widget.*
import android.app.AlertDialog
import android.media.AudioManager
import androidx.media3.common.*
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException
import androidx.media3.datasource.HttpDataSource
import com.tvbridge.app.cast.CastReceiver
import com.tvbridge.app.cast.OsdFormatter
import com.tvbridge.app.cast.PendingSeekTracker
import com.tvbridge.app.cast.PlaybackSpeedPolicy
import com.tvbridge.app.cast.TransportState
import com.tvbridge.browserui.PlaybackButtonStyle

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class LivePanel(context:Context,private val repo:LiveRepository,private val exit:()->Unit,private val noSources:(()->Unit)?=null,private val onCastInterrupted:(()->Unit)?=null,private val castOnly:Boolean=false):FrameLayout(context) {
    private val touchDevice=(resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_TYPE_MASK)!=android.content.res.Configuration.UI_MODE_TYPE_TELEVISION&&!context.packageManager.hasSystemFeature("android.software.leanback")
    private val ui=Handler(Looper.getMainLooper())
    private val routes=PlaybackRoutes(context)
    private val loadPolicy=object:DefaultLoadErrorHandlingPolicy(){
        override fun getMinimumLoadableRetryCount(dataType:Int):Int=3
        override fun getRetryDelayMsFor(info:LoadErrorHandlingPolicy.LoadErrorInfo):Long {
            val http=generateSequence<Throwable>(info.exception){it.cause}.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
            return if(info.exception is ParserException||http?.responseCode in listOf(401,403,404,410))C.TIME_UNSET else super.getRetryDelayMsFor(info)
        }
    }
    private val attempts=PlaybackAttempts()
    private var nativePlayer:androidx.media3.exoplayer.ExoPlayer?=null
    private var externalPlayer=false
    val isDlnaCastActive:Boolean get()=current?.id=="cast"&&externalPlayer
    private val castTime=TextView(context).apply{
        NativeUi.textSize(this,28f);setTextColor(Color.WHITE);gravity=Gravity.CENTER_VERTICAL;setSingleLine()
    }
    private var castSpeedButton:Button?=null
    private var castSpeedList:LinearLayout?=null
    private var castSeekEditing=false
    private var castSeekDragging=false
    private val castTrack by lazy { PlaybackSeekBar(context).apply {
        tag="seek"
        max=1000
        isFocusableInTouchMode=true
        setPadding(dp(10),0,dp(10),0)
        contentDescription="播放进度，按确认调整"
        background=PlaybackChrome.buttonBackground(this,24f,activateAsFocused=true)
        setOnFocusChangeListener{_,focused->if(!focused)stopCastSeekEditing()}
        setOnSeekBarChangeListener(object:android.widget.SeekBar.OnSeekBarChangeListener{
            override fun onProgressChanged(seekBar:android.widget.SeekBar,progress:Int,fromUser:Boolean){
                seekBar.invalidate()
                if(fromUser&&castSeekDragging)updateCastTime(castDurationMs()*progress/1000)
            }
            override fun onStartTrackingTouch(seekBar:android.widget.SeekBar){
                castSeekDragging=true
                ui.removeCallbacks(hide)
            }
            override fun onStopTrackingTouch(seekBar:android.widget.SeekBar){
                castSeekDragging=false
                seekCastTo(castDurationMs()*seekBar.progress/1000)
                scheduleCastHide()
            }
        })
    } }
    private val pendingCastSeek=PendingSeekTracker()
    private var castFirstFrame=false
    private var castToggleAction:Button?=null
    private var player:androidx.media3.exoplayer.ExoPlayer
        get(){
            nativePlayer?.let{return it}
            check(!released)
            val created=NativePlayback.player(context,live=true,asyncCodecQueue=asyncCodecQueue)
            nativePlayer=created;bindPlayer();playerView.player=created
            return created
        }
        set(value){nativePlayer=value}
    private val livePrefs = context.getSharedPreferences("live-prefs", Context.MODE_PRIVATE)
    private var softwarePlayer = 0
    private var manualSoftwareDecode = livePrefs.getBoolean("software_decode", false)
    private var asyncCodecQueue = livePrefs.getBoolean("async_codec_queue", false)
    private var afrEnabled = livePrefs.getBoolean("afr_enabled", false)
    private var aspectMode = livePrefs.getInt("aspect_mode", 0).coerceIn(0, 2)
    private var multicast:android.net.wifi.WifiManager.MulticastLock?=null
    private val playerView=NativeVideoView(context).apply{
        setShutterBackgroundColor(Color.BLACK)
        setBackgroundColor(Color.BLACK)
        isFocusable=false
        resizeMode = when (aspectMode) {
            1, 2 -> NativeVideoView.RESIZE_MODE_FILL
            else -> NativeVideoView.RESIZE_MODE_FIT
        }
    }
    private val videoSurface=FrameLayout(context).apply{background=GradientDrawable().apply{setColor(0xff292d32.toInt())};if(android.os.Build.VERSION.SDK_INT>=21)clipToOutline=true;addView(playerView,LayoutParams(-1,-1))}
    private var lastSource=""
    private val autoRefreshTried=java.util.concurrent.atomic.AtomicBoolean(false)
    private val title=TextView(context)
    private val loading=LoadingSpinner(context).apply{visibility=View.GONE}
    private val rail=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
    private val overlay=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
    private val fullTitle=TextView(context)
    private val controls=LinearLayout(context).apply{gravity=Gravity.CENTER}
    private var lastControlTag:String?=null
    private var favoriteAction:Button?=null
    private var lineAction:Button?=null
    private var decoderAction:Button?=null
    private var aspectAction:Button?=null
    private val drawer=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL;visibility=View.GONE;isClickable=true}
    private val drawerList=ListView(context).apply{divider=android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);dividerHeight=dp(4);isVerticalScrollBarEnabled=false}

    private var railColumn: LinearLayout? = null
    private lateinit var sourceButton:Button
    private var all=emptyList<LiveChannel>()
    private var shown=emptyList<LiveChannel>()
    private val shownItems=mutableListOf<LiveChannel>()
    private val focusColorWhite by lazy { liveFocusColors(Color.WHITE) }
    private val starFavDrawable by lazy { AppIcons.Vector("star") { 0xffffc233.toInt() } }
    private val starDimDrawable by lazy { AppIcons.Vector("star") { 0x59ffffff } }
    private class ChannelRowHolder(
        val badge: TextView,
        val name: TextView,
        val star: View,
        val starHit: View,
        var bgMode: Int = -1
    )
    private val channelAdapter by lazy {
        object : ArrayAdapter<LiveChannel>(context, android.R.layout.simple_list_item_1, shownItems) {
            override fun getView(position: Int, convert: View?, parent: ViewGroup): View {
                val item = getItem(position)!!
                val row: LinearLayout
                val holder: ChannelRowHolder
                if (convert is LinearLayout && convert.tag is ChannelRowHolder) {
                    row = convert
                    holder = convert.tag as ChannelRowHolder
                } else {
                    row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), 0, dp(6), 0)
                        minimumHeight = dp(if (touchDevice) 42 else 36)
                        val badge = TextView(context).apply {
                            gravity = Gravity.CENTER
                            includeFontPadding = false
                            background = GradientDrawable().apply {
                                setColor(0x2effffff)
                                cornerRadius = dp(4).toFloat()
                                setStroke(NativeUi.scale(context).toInt().coerceAtLeast(1), 0x59ffffff)
                            }
                            minWidth = dp(22)
                            maxLines = 1
                            setPadding(dp(3), 0, dp(3), 0)
                            NativeUi.textSize(this, 20f)
                        }
                        addView(badge, LinearLayout.LayoutParams(-2, dp(22)))
                        val name = TextView(context).apply {
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                            NativeUi.textSize(this, 28f)
                            setTextColor(focusColorWhite)
                        }
                        addView(name, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
                        val starHit = FrameLayout(context).apply { contentDescription = "收藏" }
                        val star = View(context)
                        starHit.addView(star, FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER))
                        addView(starHit, LinearLayout.LayoutParams(dp(32), -1).apply { marginStart = dp(2) })
                        background = PlaybackButtonStyle.listRowStateList(NativeUi.scale(context), GlassUi.CHIP_RADIUS)
                        tag = ChannelRowHolder(badge, name, star, starHit)
                    }
                    holder = row.tag as ChannelRowHolder
                }
                val favorite = repo.favorite(item.id)
                val playing = item.id == current?.id
                val focused = (parent as? AbsListView)?.selectedItemPosition == position
                row.isSelected = focused || playing
                val mode = if (focused) 1 else if (playing) 2 else 0
                if (holder.bgMode != mode) {
                    holder.bgMode = mode
                    row.background = when (mode) {
                        1 -> PlaybackButtonStyle.listRow(NativeUi.scale(context), GlassUi.CHIP_RADIUS, highlighted = true)
                        2 -> PlaybackButtonStyle.listRow(NativeUi.scale(context), GlassUi.CHIP_RADIUS, selected = true)
                        else -> PlaybackButtonStyle.listRowStateList(NativeUi.scale(context), GlassUi.CHIP_RADIUS)
                    }
                }
                holder.badge.text = (position + 1).toString()
                (holder.badge.background as? GradientDrawable)?.setColor(if (playing) 0xd9ffffff.toInt() else 0x2effffff)
                holder.badge.setTextColor(if (playing) 0xff292f32.toInt() else 0xffc8d0d8.toInt())
                holder.name.text = item.name
                holder.name.setTypeface(null, if (playing) Typeface.BOLD else Typeface.NORMAL)
                holder.star.background = if (favorite) starFavDrawable else starDimDrawable
                holder.starHit.setOnClickListener {
                    val pos = drawerList.firstVisiblePosition
                    val top = drawerList.getChildAt(0)?.top ?: 0
                    repo.toggleFavorite(item.id)
                    refresh()
                    drawerList.setSelectionFromTop(pos, top)
                }
                return row
            }
        }
    }
    private var current:LiveChannel?=null
    private val recovery=PlaybackRetryBudget()
    private var readySince=0L
    private val stablePlayback=Runnable{
        if(!released&&!paused&&readySince>0&&SystemClock.elapsedRealtime()-readySince>=10_000&&nativePlayer?.playbackState==Player.STATE_READY)recovery.reset()
    }
    private var liveEdgeRetryDelay = 300L
    private fun playbackReady(){liveEdgeRetryDelay=300L;readySince=SystemClock.elapsedRealtime();ui.removeCallbacks(stablePlayback);ui.postDelayed(stablePlayback,10_000)}
    private var line=0
    private var category=""
    private var favoritesOnly=false
    private var groupPopup:ListPopupWindow?=null
    private var released=false
    private var paused=false
    private var resumePlayback=false
    private var parkedPosition=0L
    private var lastFailure=""
    private var finalPlaybackCode: Int? = null
    private var finalPlaybackHttp: Int? = null
    private var finalPlaybackStage = "playback"
    private var pendingRetry:Runnable?=null
    private var playbackEpoch=0
    private var renderedEpoch=-1
    private var openedAt=0L
    private var bufferingAt=0L
    private var mediaProgressAt=0L
    private var lastBufferedPosition=0L
    private var rebufferAt:Long?=null
    private val rebufferCover=Runnable{
        if(!released&&!paused&&nativePlayer?.playbackState==Player.STATE_BUFFERING){
            showCover("${current?.name.orEmpty()}\n正在缓冲",true)
        }
    }
    private val hide=Runnable{if(drawer.visibility!=View.VISIBLE&&(touchDevice||!controls.hasFocus()||isDlnaCastActive))hideControls()}
    private val castPlayerListener=object:Player.Listener,AnalyticsListener{
        override fun onEvents(player:Player,events:Player.Events){
            if(!isDlnaCastActive)return
            updateAwake()
            updateCastToggleLabel()
        }
        override fun onPlaybackStateChanged(state:Int){
            if(!isDlnaCastActive)return
            val p=nativePlayer?:return
            when(state){
                Player.STATE_BUFFERING->{if(!castFirstFrame)showCover("${current?.name.orEmpty()}\n正在加载",true)else ui.postDelayed(rebufferCover,750)}
                Player.STATE_READY->{ui.removeCallbacks(rebufferCover);if(castFirstFrame||!p.currentTracks.containsType(C.TRACK_TYPE_VIDEO)){castFirstFrame=true;hideCover();refreshTitle("正在播放");if(overlay.visibility!=View.VISIBLE){ui.removeCallbacks(hide);ui.postDelayed(hide,2500)}}}
                Player.STATE_ENDED->{ui.removeCallbacks(rebufferCover);hideCover();refreshTitle("播放结束");updateAwake()}
                else->{}
            }
        }
        override fun onRenderedFirstFrame(eventTime:AnalyticsListener.EventTime,output:Any,renderTimeMs:Long){
            if(!isDlnaCastActive)return
            castFirstFrame=true;ui.removeCallbacks(rebufferCover);hideCover();refreshTitle("正在播放");updateAwake()
            if(overlay.visibility!=View.VISIBLE){ui.removeCallbacks(hide);ui.postDelayed(hide,2500)}
        }
    }
    private val castOsdTick=Runnable{onCastOsdTick()}
    private fun onCastOsdTick(){if(released||!isDlnaCastActive)return;updateCastOsd();if(overlay.visibility==View.VISIBLE)ui.postDelayed(castOsdTick,500)}
    private val timeout=object:Runnable{override fun run(){
        if(released||paused||current==null||externalPlayer)return
        if(player.playbackState==Player.STATE_READY){
            if(renderedEpoch==playbackEpoch||!player.currentTracks.containsType(C.TRACK_TYPE_VIDEO))return
            lastFailure="视频首帧超时"
            finalPlaybackStage="first_frame_timeout"
            finalPlaybackCode=PlaybackException.ERROR_CODE_TIMEOUT
            finalPlaybackHttp=null
            if(attempts.softwareFallback(NativePlayback.softwareAvailable(),2))startLine()else recover(lastFailure)
            return
        }
        val now=SystemClock.elapsedRealtime()
        val bufferedPosition=player.bufferedPosition
        if(bufferedPosition>lastBufferedPosition)mediaProgressAt=now
        lastBufferedPosition=bufferedPosition
        if(PlaybackAttempts.waitForMedia(now-bufferingAt,now-mediaProgressAt))ui.postDelayed(this,5000)
        else{lastFailure="缓冲超时，请检查网络或切换线路";finalPlaybackStage="buffer_timeout";finalPlaybackCode=PlaybackException.ERROR_CODE_TIMEOUT;finalPlaybackHttp=null;recover(lastFailure)}
    }}
    init {
        setBackgroundColor(Color.BLACK);clipToPadding=false
        addView(videoSurface,LayoutParams(-1,-1))
        NativeUi.textSize(title,28f);title.setTextColor(0xffdce1e5.toInt());title.gravity=Gravity.CENTER
        title.background=GradientDrawable(GradientDrawable.Orientation.TL_BR,intArrayOf(0xff292d32.toInt(),0xff353a41.toInt()))
        addView(title,LayoutParams(-1,-1));addView(loading,LayoutParams(dp(22),dp(22)))
        NativeUi.textSize(fullTitle,28f);fullTitle.setTextColor(Color.WHITE);fullTitle.setPadding(dp(20),dp(12),dp(20),dp(12));fullTitle.background=PlaybackChrome.panel(fullTitle,top=true);fullTitle.visibility=View.GONE
        overlay.background=PlaybackChrome.panel(overlay);overlay.setPadding(dp(12),dp(10),dp(12),dp(10));overlay.visibility=View.GONE;overlay.addView(controls,LinearLayout.LayoutParams(-1,dp(if(castOnly)40 else 48)))
        buildControls(castOnly)
        drawer.background=android.graphics.drawable.ColorDrawable(PlaybackButtonStyle.PANEL_COLOR);drawer.setPadding(dp(12),dp(10),dp(12),dp(16))
        val drawerBody=LinearLayout(context).apply{orientation=LinearLayout.HORIZONTAL}
        val column=LinearLayout(context).apply{orientation=LinearLayout.VERTICAL}
        railColumn=column
        sourceButton=action(column,"直播源",true){sources()}
        (sourceButton.layoutParams as LinearLayout.LayoutParams).apply{width=-1;height=if(touchDevice)dp(42) else dp(36);marginEnd=0;bottomMargin=dp(4)}
        sourceButton.compoundDrawablesRelative[0]?.let{val n=(30*NativeUi.scale(context)).toInt();it.setBounds(0,0,n,n);sourceButton.compoundDrawablePadding=dp(5)}
        val railScroll=ScrollView(context).apply{isVerticalScrollBarEnabled=false;isFocusable=false;overScrollMode=View.OVER_SCROLL_NEVER;isFillViewport=true}
        railScroll.addView(rail,FrameLayout.LayoutParams(-1,-2))
        column.addView(railScroll,LinearLayout.LayoutParams(-1,0,1f))
        drawerBody.addView(column,LinearLayout.LayoutParams(dp(96),-1).apply{marginEnd=dp(8)})
        setupList(drawerList);drawerBody.addView(drawerList,LinearLayout.LayoutParams(0,-1,1f))
        drawer.addView(drawerBody,LinearLayout.LayoutParams(-1,0,1f))
        addView(fullTitle,LayoutParams(-1,-2,Gravity.TOP).apply{marginEnd=dp(120)})
        addView(overlay,LayoutParams(-1,-2,Gravity.BOTTOM))
        addView(drawer,LayoutParams(dp(368),-1,Gravity.START))
        if(touchDevice)playerView.setOnClickListener{touchVideo()}
        if(!castOnly){refresh();showEmptyCover()}
    }
    private fun bindPlayer(){
        val boundPlayer=player
        player.addListener(object:Player.Listener {
            override fun onEvents(player:Player,events:Player.Events){
                if(boundPlayer===nativePlayer)updateAwake()
            }
            override fun onPlaybackStateChanged(state:Int){
                if(boundPlayer!==nativePlayer||state!=player.playbackState||released)return
                ui.removeCallbacks(timeout)
                ui.removeCallbacks(rebufferCover)
                if(state!=Player.STATE_BUFFERING){
                    rebufferAt?.let{PlaybackDiagnostics.rebufferEnded(SystemClock.elapsedRealtime()-it)}
                    rebufferAt=null
                }
                PlaybackDiagnostics.update("state",state);PlaybackDiagnostics.update("bufferedMs",player.totalBufferedDuration);PlaybackDiagnostics.update("liveOffsetMs",player.currentLiveOffset)
                if(BuildConfig.DEBUG&&current!=null)android.util.Log.i("TVBridgeMetrics","channel=${current?.name} state=$state bufferedMs=${player.totalBufferedDuration} liveOffsetMs=${player.currentLiveOffset}")
                when(state){
                    Player.STATE_IDLE->readySince=0
                    Player.STATE_READY->{
                        lastFailure=""
                        if(player.currentTracks.containsType(C.TRACK_TYPE_VIDEO)&&!player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)){
                            lastFailure="视频轨道未能启用";PlaybackDiagnostics.update("missingVideoTrack",true)
                            finalPlaybackStage="missing_video_track";finalPlaybackCode=null;finalPlaybackHttp=null
                            if(attempts.softwareFallback(NativePlayback.softwareAvailable(),2))startLine()else failLine()
                            return
                        }
                        if(renderedEpoch==playbackEpoch||!player.currentTracks.containsType(C.TRACK_TYPE_VIDEO)){
                            playbackReady();hideCover();refreshTitle("正在播放")
                        }else{readySince=0;refreshTitle("等待视频首帧");if(!paused)ui.postDelayed(timeout,20000)}
                    }
                    Player.STATE_BUFFERING->{
                        readySince=0;bufferingAt=SystemClock.elapsedRealtime()
                        lastBufferedPosition=player.bufferedPosition
                        if(renderedEpoch==playbackEpoch&&!paused){
                            rebufferAt=bufferingAt
                            PlaybackDiagnostics.rebufferStarted()
                            ui.postDelayed(rebufferCover,750)
                        }else showCover("${current?.name.orEmpty()}\n正在缓冲",true)
                        refreshTitle("正在缓冲")
                        if(!paused)ui.postDelayed(timeout,20000)
                    }
                    Player.STATE_ENDED->{readySince=0;if(current?.id=="cast")refreshTitle("播放结束")else{lastFailure="直播连接结束";recover(lastFailure)}}
                }
            }
            override fun onPlayerError(error:PlaybackException){if(boundPlayer!==nativePlayer||error!==player.playerError)return;if(BuildConfig.DEBUG)android.util.Log.e("TVBridgePlayer",error.errorCodeName,error);if(!released&&!paused)handlePlaybackError(error)}
        })
        player.addAnalyticsListener(object:AnalyticsListener{
            override fun onRenderedFirstFrame(eventTime:AnalyticsListener.EventTime,output:Any,renderTimeMs:Long){if(boundPlayer===nativePlayer&&(eventTime.mediaPeriodId==null||eventTime.mediaPeriodId==eventTime.currentMediaPeriodId)){val firstFrame=renderedEpoch!=playbackEpoch;renderedEpoch=playbackEpoch;playbackReady();if(player.playbackState==Player.STATE_READY)ui.removeCallbacks(timeout);hideCover();refreshTitle("正在播放");if(firstFrame)routes.rendered(line,SystemClock.elapsedRealtime()-openedAt);PlaybackDiagnostics.update("firstFrameMs",SystemClock.elapsedRealtime()-openedAt);player.videoFormat?.let{PlaybackDiagnostics.update("width",it.width);PlaybackDiagnostics.update("height",it.height);it.sampleMimeType?.let{m->PlaybackDiagnostics.update("videoMime",m)};PlaybackDiagnostics.frameRate(it.frameRate,displayRefreshRate())}}}
            override fun onVideoInputFormatChanged(eventTime:AnalyticsListener.EventTime,format:Format,decoderReuseEvaluation:androidx.media3.exoplayer.DecoderReuseEvaluation?){if(boundPlayer===nativePlayer){format.sampleMimeType?.let{PlaybackDiagnostics.update("videoMime",it)};PlaybackDiagnostics.frameRate(format.frameRate,displayRefreshRate());PlaybackFrameRate.apply(playerView,afrEnabled,format.frameRate)}}
            override fun onAudioInputFormatChanged(eventTime:AnalyticsListener.EventTime,format:Format,decoderReuseEvaluation:androidx.media3.exoplayer.DecoderReuseEvaluation?){if(boundPlayer===nativePlayer){format.sampleMimeType?.let{PlaybackDiagnostics.update("audioMime",it)};if(format.channelCount>0)PlaybackDiagnostics.update("audioChannels",format.channelCount);if(format.sampleRate>0)PlaybackDiagnostics.update("audioSampleRate",format.sampleRate)}}
            override fun onAudioUnderrun(eventTime:AnalyticsListener.EventTime,bufferSize:Int,bufferSizeMs:Long,elapsedSinceLastFeedMs:Long){if(boundPlayer===nativePlayer)PlaybackDiagnostics.audioUnderrun(elapsedSinceLastFeedMs)}
            override fun onVideoDecoderInitialized(eventTime:AnalyticsListener.EventTime,decoderName:String,initializedTimestampMs:Long,initializationDurationMs:Long){if(boundPlayer===nativePlayer)PlaybackDiagnostics.update("decoder",decoderName)}
            override fun onAudioDecoderInitialized(eventTime:AnalyticsListener.EventTime,decoderName:String,initializedTimestampMs:Long,initializationDurationMs:Long){if(boundPlayer===nativePlayer)PlaybackDiagnostics.update("audioDecoder",decoderName)}
            override fun onDroppedVideoFrames(eventTime:AnalyticsListener.EventTime,droppedFrames:Int,elapsedMs:Long){if(boundPlayer===nativePlayer)PlaybackDiagnostics.droppedFrames(droppedFrames,elapsedMs)}
            override fun onLoadCompleted(eventTime:AnalyticsListener.EventTime,loadEventInfo:LoadEventInfo,mediaLoadData:MediaLoadData){if(boundPlayer===nativePlayer)recordLoad(loadEventInfo,mediaLoadData,null)}
            override fun onLoadError(eventTime:AnalyticsListener.EventTime,loadEventInfo:LoadEventInfo,mediaLoadData:MediaLoadData,error:IOException,wasCanceled:Boolean){if(boundPlayer===nativePlayer&&!wasCanceled)recordLoad(loadEventInfo,mediaLoadData,error)}
        })
    }
    private fun resetAttempt(){
        finalPlaybackCode=null;finalPlaybackHttp=null;finalPlaybackStage="playback"
        attempts.reset(current?.streams?.getOrNull(line).orEmpty())
        if(manualSoftwareDecode)attempts.softwareFallback(NativePlayback.softwareAvailable(),3)
    }
    private fun multicastFor(url:String?){
        multicast?.let{if(it.isHeld)it.release()};multicast=null
        if(url?.startsWith("udp:",true)!=true)return
        try{val wifi=context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager
            multicast=wifi?.createMulticastLock("One:live").also{it?.setReferenceCounted(false);it?.acquire()}
        }catch(_:RuntimeException){ }
    }
    private fun effectiveSoftwareTracks(): Int =
        if (manualSoftwareDecode && NativePlayback.softwareAvailable()) 3 else attempts.softwareTracks

    private fun displayRefreshRate(): Float {
        val display = if (Build.VERSION.SDK_INT >= 30) runCatching { context.display }.getOrNull() ?: this.display else this.display
        return display?.refreshRate ?: 0f
    }

    private fun configureDecoder(){
        val target = effectiveSoftwareTracks()
        if(softwarePlayer==target)return
        val previous=nativePlayer;playerView.player=null
        nativePlayer=null
        previous?.release()
        val next=NativePlayback.player(context,target,live=true,asyncCodecQueue=asyncCodecQueue)
        softwarePlayer=target;player=next
        bindPlayer();playerView.player=player
    }
    private fun aspectLabel(): String = when (aspectMode) {
        1 -> "16:9"
        2 -> "满屏"
        else -> "自适应"
    }
    private fun cycleAspectMode() {
        aspectMode = (aspectMode + 1) % 3
        livePrefs.edit().putInt("aspect_mode", aspectMode).apply()
        playerView.resizeMode = when (aspectMode) {
            1, 2 -> NativeVideoView.RESIZE_MODE_FILL
            else -> NativeVideoView.RESIZE_MODE_FIT
        }
        aspectAction?.text = "画面:${aspectLabel()}"
        requestLayout()
        NativeUi.notice(context, "画面比例：${aspectLabel()}")
    }
    private fun toggleManualDecoder() {
        if (!NativePlayback.softwareAvailable()) {
            NativeUi.notice(context, "当前设备不支持软解")
            return
        }
        manualSoftwareDecode = !manualSoftwareDecode
        livePrefs.edit().putBoolean("software_decode", manualSoftwareDecode).apply()
        decoderAction?.text = if (manualSoftwareDecode) "软解" else "硬解"
        NativeUi.notice(context, if (manualSoftwareDecode) "已切换为软解播放" else "已切换为硬解播放")
        if (current != null) startLine()
    }
    private fun dp(value:Int)=(value*2*NativeUi.scale(context)).toInt()
    override fun onMeasure(widthMeasureSpec:Int,heightMeasureSpec:Int){
        super.onMeasure(widthMeasureSpec,heightMeasureSpec)
        val w: Int
        val h: Int
        if (aspectMode == 1) {
            w = minOf(measuredWidth, (measuredHeight * 16f / 9).toInt()).coerceAtLeast(1)
            h = (w * 9f / 16).toInt().coerceAtLeast(1)
        } else {
            w = measuredWidth.coerceAtLeast(1)
            h = measuredHeight.coerceAtLeast(1)
        }
        videoSurface.measure(MeasureSpec.makeMeasureSpec(w,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(h,MeasureSpec.EXACTLY))
        val coverWidth=measuredWidth
        val coverHeight=measuredHeight
        title.measure(MeasureSpec.makeMeasureSpec(coverWidth,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(coverHeight,MeasureSpec.EXACTLY))
        drawer.measure(MeasureSpec.makeMeasureSpec(dp(368),MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(measuredHeight,MeasureSpec.EXACTLY))
        fullTitle.measure(MeasureSpec.makeMeasureSpec(measuredWidth,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED))
        overlay.measure(MeasureSpec.makeMeasureSpec(measuredWidth,MeasureSpec.EXACTLY),MeasureSpec.makeMeasureSpec(0,MeasureSpec.UNSPECIFIED))
        castSpeedList?.measure(MeasureSpec.makeMeasureSpec(measuredWidth,MeasureSpec.AT_MOST),MeasureSpec.makeMeasureSpec(measuredHeight,MeasureSpec.AT_MOST))
    }
    override fun onLayout(changed:Boolean,left:Int,top:Int,right:Int,bottom:Int){
        super.onLayout(changed,left,top,right,bottom)
        val w=videoSurface.measuredWidth;val h=videoSurface.measuredHeight
        val scale=minOf(width.toFloat()/w,height.toFloat()/h)
        videoSurface.layout(0,0,w,h);videoSurface.pivotX=0f;videoSurface.pivotY=0f;videoSurface.scaleX=scale;videoSurface.scaleY=scale
        (videoSurface.background as GradientDrawable).cornerRadius=0f
        videoSurface.translationX=(width-w*scale)/2;videoSurface.translationY=(height-h*scale)/2
        title.layout(0,0,width,height)
        val cx=width/2;val cy=height/2-dp(12);val half=dp(11)
        loading.layout(cx-half,cy-half,cx+half,cy+half)
        drawer.layout(0,0,drawer.measuredWidth,height);fullTitle.layout(0,0,width,fullTitle.measuredHeight);overlay.layout(0,height-overlay.measuredHeight,width,height)
        castSpeedList?.let { list ->
            val edge=width-dp(12)
            val base=overlay.top-dp(4)
            list.layout(edge-list.measuredWidth,base-list.measuredHeight,edge,base)
        }
    }
    private fun showCover(message:String,busy:Boolean){title.text=if(busy)"加载中"else message;title.setPadding(dp(16),if(busy)dp(25)else 0,dp(16),0);title.visibility=View.VISIBLE;loading.visibility=if(busy)View.VISIBLE else View.GONE}
    private fun showEmptyCover(){showCover(if(repo.allChannels().isEmpty())"暂无频道，请添加直播源"else "请选择频道",false)}
    private fun hideCover(){title.visibility=View.GONE;loading.visibility=View.GONE}
    private fun railGroups()=all.map{it.group}.distinct()
    private fun renderRail(){
        val focusedTag=rail.findFocus()?.tag as? String
        rail.removeAllViews()
        var railNeeded=dp(96)
        fun item(key:String,label:String,count:Int,selected:Boolean,run:()->Unit){
            val row=LinearLayout(context)
            row.orientation=LinearLayout.HORIZONTAL
            row.gravity=Gravity.CENTER_VERTICAL
            row.tag=key
            row.setPadding(dp(10),0,dp(8),0)
            val name=TextView(context)
            name.text=label
            name.includeFontPadding=false
            name.maxLines=1
            name.ellipsize=android.text.TextUtils.TruncateAt.END
            name.setDuplicateParentStateEnabled(true)
            NativeUi.textSize(name,26f)
            name.setTextColor(liveFocusColors())
            row.addView(name,LinearLayout.LayoutParams(0,-2,1f))
            val countTv=TextView(context)
            countTv.text=count.toString()
            countTv.includeFontPadding=false
            countTv.setDuplicateParentStateEnabled(true)
            NativeUi.textSize(countTv,19f)
            countTv.setTextColor(0xff8b98a5.toInt())
            row.addView(countTv,LinearLayout.LayoutParams(-2,-2).apply{marginStart=dp(8)})
            val nameW=name.paint.measureText(label)
            val countW=countTv.paint.measureText(count.toString())
            railNeeded=maxOf(railNeeded,nameW.toInt()+countW.toInt()+dp(26))
            row.isSelected=selected
            row.isFocusable=true
            row.background=PlaybackButtonStyle.listRowStateList(NativeUi.scale(context),GlassUi.CHIP_RADIUS)
            row.setOnClickListener{run();drawerList.requestFocus()}
            row.onFocusChangeListener=View.OnFocusChangeListener{_,hasFocus->if(hasFocus&&!row.isSelected)run()}
            NativeUi.touchClicks(row)
            row.isFocusableInTouchMode=true
            rail.addView(row,LinearLayout.LayoutParams(-1,dp(if(touchDevice)42 else 36)).apply{bottomMargin=dp(4)})
        }
        item("收藏频道","收藏",repo.favoriteChannels().size,favoritesOnly){if(!favoritesOnly){favoritesOnly=true;refresh(false)}}
        val counts=all.groupingBy{it.group}.eachCount()
        railGroups().filter{it.isNotEmpty()}.forEach{group->item(group,group,counts[group]?:0,!favoritesOnly&&category==group){if(favoritesOnly||category!=group){category=group;favoritesOnly=false;refresh(false)}}}
        if(counts.containsKey(""))item("","默认",counts[""]?:0,!favoritesOnly&&category==""){if(favoritesOnly||category!=""){category="";favoritesOnly=false;refresh(false)}}
        val railTarget=railNeeded.coerceIn(dp(96),dp(150));railColumn?.let{column->val lp=column.layoutParams as? LinearLayout.LayoutParams;if(lp!=null&&lp.width!=railTarget){lp.width=railTarget;column.layoutParams=lp}}
        if(focusedTag!=null)rail.findViewWithTag<View>(focusedTag)?.requestFocusFromTouch()
    }
    private var outsideDrawerGesture=false
    private var outsideDrawerX=0f
    private var outsideDrawerY=0f
    override fun dispatchTouchEvent(event:MotionEvent):Boolean {
        if(event.actionMasked==MotionEvent.ACTION_DOWN){
            outsideDrawerGesture=drawer.visibility==View.VISIBLE&&event.x>=drawer.right
            if(outsideDrawerGesture){outsideDrawerX=event.x;outsideDrawerY=event.y;return true}
        }else if(outsideDrawerGesture){
            if(event.actionMasked==MotionEvent.ACTION_UP){
                val slop=ViewConfiguration.get(context).scaledTouchSlop
                val tapped=kotlin.math.abs(event.x-outsideDrawerX)<=slop&&kotlin.math.abs(event.y-outsideDrawerY)<=slop
                outsideDrawerGesture=false
                if(tapped&&event.x>=drawer.right&&drawer.visibility==View.VISIBLE){drawer.visibility=View.GONE;hideControls()}
            }else if(event.actionMasked==MotionEvent.ACTION_CANCEL)outsideDrawerGesture=false
            return true
        }
        return super.dispatchTouchEvent(event)
    }
    private fun touchVideo(){if(!touchDevice)return;if(drawer.visibility==View.VISIBLE){drawer.visibility=View.GONE;hideControls()}else if(overlay.visibility==View.VISIBLE)hideControls()else showControls()}
    private fun buildControls(cast:Boolean){
        controls.removeAllViews();favoriteAction=null;lineAction=null;decoderAction=null;aspectAction=null;castToggleAction=null;castSpeedButton=null
        if(cast){
            val dlna=castOnly||externalPlayer
            fun add(label:String,key:String,run:()->Unit):Button =
                PlaybackChrome.button(context,label,run).apply{
                    tag=key
                    setOnFocusChangeListener{_,focus->if(focus&&this@LivePanel.overlay.visibility==View.VISIBLE)scheduleCastHide()}
                }.also{controls.addView(it)}
            add("快退","videoBack"){command("videoBack","")}
            castToggleAction=add(if(nativePlayer?.playWhenReady==false)"播放" else "暂停","videoToggle"){command("videoToggle","");updateCastToggleLabel()}
            add("快进","videoForward"){command("videoForward","")}
            if(dlna){
                controls.addView(castTrack,LinearLayout.LayoutParams(0,dp(40),1f).apply{marginEnd=dp(8)})
                controls.addView(castTime,LinearLayout.LayoutParams(-2,dp(40)).apply{marginEnd=dp(8)})
                add("退出投屏","back"){exit()}
                castSpeedButton=add("1×","speed"){toggleCastSpeedList()}
            }else{
                add("返回","back"){exit()}
            }
        }else{
            if(touchDevice)action(controls,"上一台",true){stepChannel(-1)}.also{it.tag="prev"}
            action(controls,"频道列表",true){showDrawer()}.also{it.tag="channels"}
            favoriteAction=action(controls,"收藏",true){current?.let{repo.toggleFavorite(it.id);refreshTitle();refresh()}}.also{it.tag="favorite"}
            lineAction=action(controls,"切换线路",true){nextLine()}.also{it.tag="line"}
            if(NativePlayback.softwareAvailable()){
                decoderAction=action(controls,if(manualSoftwareDecode)"软解" else "硬解",true){toggleManualDecoder()}.also{it.tag="decoder"}
            }
            aspectAction=action(controls,"画面:${aspectLabel()}",true){cycleAspectMode()}.also{it.tag="aspect"}
            if(touchDevice)action(controls,"下一台",true){stepChannel(1)}.also{it.tag="next"}
        }
        if(touchDevice&&!cast)action(controls,"返回",true){exit()}.also{it.tag="back"}
        val buttons = (0 until controls.childCount).mapNotNull { controls.getChildAt(it) as? Button }
        for (button in buttons) {
            button.setCompoundDrawablesRelative(null, null, null, null)
            button.maxLines = 1
            NativeUi.textSize(button, 28f)
        }
        var widest = 0
        for (button in buttons) {
            val label=if(button===castSpeedButton)"倍速" else button.text.toString()
            val textWidth = button.paint.measureText(label).toInt() + 1
            val natural = textWidth + button.paddingLeft + button.paddingRight
            if (natural > widest) {
                widest = natural
            }
        }
        for (i in buttons.indices) {
            val button = buttons[i]
            val last = i == buttons.size - 1
            button.layoutParams = LinearLayout.LayoutParams(widest, dp(40)).apply {
                marginEnd = if (last) 0 else dp(8)
            }
        }
    }
    private fun recordLoad(load:LoadEventInfo,data:MediaLoadData,error:IOException?){
        attempts.observeMime(load.responseHeaders.entries.firstOrNull{it.key.equals("Content-Type",true)}?.value?.firstOrNull())
        if(error==null&&data.dataType==C.DATA_TYPE_MEDIA&&load.bytesLoaded>0)mediaProgressAt=SystemClock.elapsedRealtime()
        val http=generateSequence<Throwable>(error){it.cause}.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()
        val phase=when(data.dataType){C.DATA_TYPE_MANIFEST->"manifest";C.DATA_TYPE_MEDIA->"segment";else->"other"}
        val detail=if(http!=null)http.responseBody.toString(Charsets.UTF_8).take(500)else error?.javaClass?.simpleName.orEmpty()
        PlaybackDiagnostics.load(phase,load.dataSpec.uri.toString(),load.uri.toString(),load.loadDurationMs,load.bytesLoaded,http?.responseCode,http?.headerFields?:load.responseHeaders,detail)
    }
    private fun liveFocusColors(normal:Int=Color.WHITE)=android.content.res.ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused),intArrayOf(android.R.attr.state_pressed),intArrayOf(android.R.attr.state_selected),intArrayOf()),intArrayOf(normal,normal,normal,normal))
    private fun liveFocusBackground(normal:Int=Color.TRANSPARENT)=StateListDrawable().apply{
        fun border(stroke:Float)=GradientDrawable().apply{setColor(normal);cornerRadius=dp(10).toFloat();setStroke(stroke.toInt(),0xf0ffffff.toInt())}
        addState(intArrayOf(android.R.attr.state_focused),border(2.0f*NativeUi.scale(context)))
        addState(intArrayOf(android.R.attr.state_pressed),border(2.0f*NativeUi.scale(context)))
        addState(intArrayOf(android.R.attr.state_selected),border(2.0f*NativeUi.scale(context)))
        addState(intArrayOf(),GradientDrawable().apply{setColor(normal);cornerRadius=dp(10).toFloat()})
    }
    private fun showLiveDialog(builder:AlertDialog.Builder)=NativeUi.show(builder)
    private fun action(parent:LinearLayout,label:String,dark:Boolean=false,run:()->Unit):Button {
        val b=Button(context);if(android.os.Build.VERSION.SDK_INT>=21)b.backgroundTintList=null;if(android.os.Build.VERSION.SDK_INT>=21)b.stateListAnimator=null;if(android.os.Build.VERSION.SDK_INT>=21)b.elevation=0f;if(android.os.Build.VERSION.SDK_INT>=26)b.defaultFocusHighlightEnabled=false;b.text=label;b.includeFontPadding=false;AppIcons.bind(b,size=25f)
        val longLabel=label.length>=5;NativeUi.textSize(b,if(longLabel)26f else 28f);b.isAllCaps=false;b.minWidth=0;b.minimumWidth=0;b.minHeight=0;b.minimumHeight=0;b.setPadding(dp(if(longLabel)10 else 14),0,dp(if(longLabel)10 else 14),0)
        b.background=PlaybackChrome.buttonBackground(b,24f)
        b.setTextColor(liveFocusColors(if(dark)Color.WHITE else 0xff292f32.toInt()))
        b.setOnFocusChangeListener{_,focus->if(focus){ui.removeCallbacks(hide);ui.postDelayed(hide,6000)}}
        b.setOnClickListener{run()};NativeUi.touchClicks(b);b.isFocusableInTouchMode=true;parent.addView(b,LinearLayout.LayoutParams(-2,dp(32)).apply{marginEnd=dp(8)});return b
    }
    private fun setupList(view:AbsListView,channelClicks:Boolean=true){if(android.os.Build.VERSION.SDK_INT>=26)view.defaultFocusHighlightEnabled=false;view.isVerticalScrollBarEnabled=false;view.setSelector(if(channelClicks)android.graphics.drawable.ColorDrawable(Color.TRANSPARENT) else liveFocusBackground());view.isFocusable=true;view.isFocusableInTouchMode=true
        view.setOnFocusChangeListener{_,focused->
            if(focused)for(i in 0 until view.childCount){val row=view.getChildAt(i);row.isSelected=view.firstVisiblePosition+i==view.selectedItemPosition}
        }
        view.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{
            override fun onNothingSelected(parent:AdapterView<*>?){}
            override fun onItemSelected(parent:AdapterView<*>?,child:View?,position:Int,id:Long){for(i in 0 until view.childCount)view.getChildAt(i).isSelected=view.firstVisiblePosition+i==position}
        }
        if(channelClicks){view.setOnItemClickListener{_,_,position,_->shown.getOrNull(position)?.let{play(it,true)}};view.setOnItemLongClickListener{_,_,position,_->shown.getOrNull(position)?.let{channel->val pos=view.firstVisiblePosition;val top=view.getChildAt(0)?.top?:0;repo.toggleFavorite(channel.id);refresh();(view as? ListView)?.setSelectionFromTop(pos,top)};true}}}
    fun refresh(rebuildFilters:Boolean=true){
        all=repo.allChannels()
        val empty=all.isEmpty()&&repo.favoriteChannels().isEmpty()&&current?.id!="cast"
        if(empty&&isAttachedToWindow){
            noSources?.invoke();return
        }
        val active=repo.activeSource()
        val groupsNow=all.map{it.group}.distinct()
        if(lastSource!=active){lastSource=active;val playingGroup=current?.id?.let{repo.findChannel(it)?.group};category=playingGroup?.takeIf{it in groupsNow}?:groupsNow.firstOrNull{it.isNotEmpty()}?:""}
        else if(category !in groupsNow)category=groupsNow.firstOrNull{it.isNotEmpty()}?:""
        if(current!=null&&current?.id!="cast"&&repo.findChannel(current!!.id)==null){cancelRecovery();nativePlayer?.stop();current=null;ui.removeCallbacks(timeout);showEmptyCover()}
        shown=if(favoritesOnly)repo.favoriteChannels()else all.filter{it.group==category}
        if(rebuildFilters)renderRail()else for(i in 0 until rail.childCount){val railItem=rail.getChildAt(i);railItem.isSelected=when(railItem.tag){"收藏频道"->favoritesOnly;else->!favoritesOnly&&railItem.tag==category}}
        shownItems.clear()
        shownItems.addAll(shown)
        if (drawerList.adapter !== channelAdapter) {
            drawerList.adapter = channelAdapter
        } else {
            channelAdapter.notifyDataSetChanged()
        }
        val playingIndex=shown.indexOfFirst{it.id==current?.id}
        if(playingIndex>=0)drawerList.setSelectionFromTop(playingIndex,dp(6))
        if(current!=null)refreshTitle()
        maybeAutoRefreshSubscription()
    }
    private fun maybeAutoRefreshSubscription(){
        if(android.os.Build.VERSION.SDK_INT<=23||NativePlayback.lowRam(context))return
        if(!autoRefreshTried.compareAndSet(false,true))return
        val source=repo.sourceList().firstOrNull{it.url==repo.activeSource()}?:return
        if(source.url=="local")return
        if(System.currentTimeMillis()-source.updated<12*3600_000L)return
        val before=source.channels
        AppThreads.onIo(onRejected={autoRefreshTried.set(false)}){
            if(repo.subscribe(source.url)&&!released){
                val after=repo.sourceList().firstOrNull{it.url==source.url}?.channels
                if(after!=null&&after!=before)ui.post{if(!released)refresh()}
            }
        }
    }
    fun playCast(player:androidx.media3.exoplayer.ExoPlayer,channel:LiveChannel){
        val old=nativePlayer
        if(old!=null&&old!==player){
            if(externalPlayer){playerView.player=null;detachCastListener(old)}
            else{runCatching{old.stop()};old.release()}
        }
        playerView.player=player
        nativePlayer=player
        externalPlayer=true
        castFirstFrame=false;pendingCastSeek.clear()
        if(old!==player){player.addListener(castPlayerListener);player.addAnalyticsListener(castPlayerListener)}
        current=channel
        line=0
        if(!castOnly||controls.childCount==0)buildControls(true)
        updateCastToggleLabel()
        refreshTitle()
        drawer.visibility=View.GONE
        playerView.visibility=View.VISIBLE
        showCover("${channel.name}\n正在加载",true)
        fullTitle.visibility=View.VISIBLE
        updateAwake()
    }

    private fun detachCastListener(p:androidx.media3.exoplayer.ExoPlayer){runCatching{p.removeListener(castPlayerListener)};runCatching{p.removeAnalyticsListener(castPlayerListener)}}
    fun releaseCastPlayer():androidx.media3.exoplayer.ExoPlayer?{
        if(!externalPlayer)return null
        val p=nativePlayer
        if(p!=null)detachCastListener(p)
        playerView.player=null
        nativePlayer=null
        externalPlayer=false
        current=null
        ui.removeCallbacks(castOsdTick);ui.removeCallbacks(rebufferCover)
        closeCastSpeedList(false);stopCastSeekEditing();castSeekDragging=false
        castFirstFrame=false;pendingCastSeek.clear()
        return p
    }

    fun play(channel:LiveChannel,full:Boolean=false){
        ui.removeCallbacks(commitChannel);pendingChannel=null
        if(externalPlayer&&(channel.id!="cast"||channel.streams!=current?.streams)){releaseCastPlayer();onCastInterrupted?.invoke()}
        if(current?.id==channel.id&&current?.streams==channel.streams){if(full)closePanels();if(player.playbackState==Player.STATE_IDLE||player.playerError!=null){routes.manual();recovery.reset();lastFailure="";resetAttempt();startLine()};return}
        if((current?.id=="cast")!=(channel.id=="cast"))buildControls(channel.id=="cast")
        cancelRecovery();repo.rememberChannel(channel.id);current=channel;line=routes.begin(channel);recovery.reset();lastFailure="";resetAttempt();paused=false;drawer.visibility=View.GONE
        if(!favoritesOnly&&channel.id!="cast"&&channel.group!=category&&all.any{it.group==channel.group}){category=channel.group;refresh(false)}
        if(full)closePanels()
        startLine();drawerList.invalidateViews()
    }
    private fun startLine(){
        val channel=current?:return;val url=channel.streams.getOrNull(line)?:return
        cancelRecovery();playbackEpoch++;liveEdgeRetryDelay=300L
        openedAt=SystemClock.elapsedRealtime()
        readySince=0
        ui.removeCallbacks(stablePlayback)
        bufferingAt=openedAt;mediaProgressAt=openedAt
        lastBufferedPosition=0
        rebufferAt=null;ui.removeCallbacks(rebufferCover)
        multicastFor(if(paused)null else url)
        PlaybackDiagnostics.start(channel.name,url.substringBefore('|'),line)
        if(BuildConfig.DEBUG)android.util.Log.i("TVBridgeMetrics","open channel=${channel.name} line=$line host=${android.net.Uri.parse(url).host}")
        ui.removeCallbacks(timeout);refreshTitle("连接中");showCover("${channel.name}\n正在连接",true)
        playerView.visibility=View.VISIBLE
        try{
            configureDecoder()
            PlaybackDiagnostics.update("formatAttempt",attempts.format.name)
            PlaybackDiagnostics.update("softwareFallback",attempts.software)
            PlaybackDiagnostics.update("softwareTracks",effectiveSoftwareTracks())
            PlaybackDiagnostics.update("extensionRenderers",NativePlayback.softwareAvailable())
            PlaybackDiagnostics.update("asyncCodecQueue",NativeDecoders.asyncQueueingActive(Build.VERSION.SDK_INT,asyncCodecQueue))
            PlaybackDiagnostics.update("afrEnabled",afrEnabled)
            PlaybackDiagnostics.update("sdkInt",Build.VERSION.SDK_INT)
            PlaybackDiagnostics.update("rtspTcp",attempts.rtspTcp)
            player.setMediaSource(NativePlayback.source(context,url,attempts,loadPolicy));player.prepare();if(current?.id=="cast"&&parkedPosition>0){player.seekTo(parkedPosition);parkedPosition=0};player.playWhenReady=true;ui.postDelayed(timeout,20000);fullTitle.visibility=View.VISIBLE;ui.removeCallbacks(hide);ui.postDelayed(hide,1800)
        }catch(t:Throwable){
            android.util.Log.w("TVBridgePlayer","startLine failed: ${t.javaClass.simpleName} ${t.message}")
            failLine()
        }
    }
    private fun recover(reason:String){
        if(released||paused||current==null)return
        if(BuildConfig.DEBUG)android.util.Log.i("TVBridgePlayer","Live recovery: $reason, line=$line, retries=${recovery.used}, bufferedMs=${nativePlayer?.totalBufferedDuration}")
        cancelRecovery()
        if(recovery.retry(SystemClock.elapsedRealtime(),readySince)){showCover("${current?.name.orEmpty()}\n正在重新连接",true);refreshTitle("重新连接 ${recovery.used}/2");ui.removeCallbacks(timeout);val epoch=playbackEpoch;pendingRetry=Runnable{pendingRetry=null;if(!released&&!paused&&epoch==playbackEpoch)startLine()}.also{ui.postDelayed(it,1200)}}else failLine()
    }
    private fun cancelRecovery(){pendingRetry?.let{ui.removeCallbacks(it)};pendingRetry=null}
    private fun resyncLiveEdge() {
        val target = nativePlayer ?: return
        cancelRecovery()
        ui.removeCallbacks(timeout)
        ui.removeCallbacks(stablePlayback)
        readySince = 0L
        refreshTitle("正在同步直播进度")
        val epoch = playbackEpoch
        pendingRetry = Runnable {
            pendingRetry = null
            if (released || paused || epoch != playbackEpoch || target !== nativePlayer) return@Runnable
            openedAt = SystemClock.elapsedRealtime()
            bufferingAt = openedAt
            mediaProgressAt = openedAt
            lastBufferedPosition = 0L
            target.seekToDefaultPosition()
            target.prepare()
            target.playWhenReady = true
            ui.removeCallbacks(timeout)
            ui.postDelayed(timeout, 20_000)
        }.also { ui.postDelayed(it, liveEdgeRetryDelay) }
        liveEdgeRetryDelay = (liveEdgeRetryDelay * 2).coerceAtMost(5_000L)
    }

    private fun handlePlaybackError(error:PlaybackException){
        if(current==null)return
        PlaybackDiagnostics.update("error",error.errorCodeName)
        val http=generateSequence<Throwable>(error){it.cause}.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        if(error.errorCode!=PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW){
            finalPlaybackCode=error.errorCode;finalPlaybackHttp=http
            finalPlaybackStage=if(renderedEpoch==playbackEpoch)"playback" else "before_first_frame"
        }
        when(error.errorCode){
            PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW->resyncLiveEdge()
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS->{lastFailure=if(http!=null)"源站返回 HTTP $http"else "源站拒绝请求";if(http in listOf(401,403,404,410))failLine()else recover(error.errorCodeName)}
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED->{lastFailure="无法连接直播源";if(attempts.tcpFallback())startLine()else recover(error.errorCodeName)}
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT->{lastFailure="直播源连接超时";if(attempts.tcpFallback())startLine()else recover(error.errorCodeName)}
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,PlaybackException.ERROR_CODE_DECODING_FAILED,PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED->{lastFailure="设备无法解码此线路";val mime=(error as? androidx.media3.exoplayer.ExoPlaybackException)?.rendererFormat?.sampleMimeType.orEmpty();val track=if(mime.startsWith("audio/"))1 else if(mime.startsWith("video/"))2 else 3;if(attempts.softwareFallback(NativePlayback.softwareAvailable(),track))startLine()else failLine()}
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED->{lastFailure="直播流格式异常";failLine(true)}
            else->{lastFailure="读取直播流失败";if(attempts.tcpFallback())startLine()else recover(error.errorCodeName)}
        }
    }
    private fun failLine(allowFormatFallback:Boolean=false){
        val channel=current?:return;ui.removeCallbacks(timeout)
        cancelRecovery()
        if(allowFormatFallback&&attempts.nextFormat()){startLine();return}
        val next=routes.next(line)
        if(next!=null){line=next;recovery.reset();resetAttempt();startLine()}else{
            CrashReporter.signal(context,CrashReporter.Signal.LIVE_PLAYBACK_ERROR,finalPlaybackCode,
                "stage=$finalPlaybackStage http=${finalPlaybackHttp ?: 0} line=${line + 1} tracks=${effectiveSoftwareTracks()} firstFrame=${renderedEpoch == playbackEpoch}")
            multicastFor(null);nativePlayer?.stop();updateAwake();val reason=lastFailure.ifBlank{"播放失败，请切换线路"};refreshTitle(reason);showCover(reason,false);fullTitle.visibility=View.VISIBLE}
    }
    private fun refreshTitle(state:String=""){favoriteAction?.text=if(current?.let{repo.favorite(it.id)}==true)"已收藏"else "收藏";lineAction?.text="切换线路";val channel=current;val text=channel?.let{it.name+(if(it.id=="cast")""else " · 线路 ${line+1}/${it.streams.size}")+(if(!castOnly&&repo.favorite(it.id))" · 已收藏" else "")+(if(state.isNotEmpty())" · $state" else "")}?:"直播";fullTitle.text=text}
    private fun nextLine(){val channel=current?:return;if(channel.streams.isEmpty())return;routes.manual(line);line=(line+1)%channel.streams.size;recovery.reset();lastFailure="";resetAttempt();startLine()}
    private var pendingChannel:LiveChannel?=null
    private val commitChannel=Runnable{val channel=pendingChannel;pendingChannel=null;if(channel!=null&&!released&&!paused)play(channel,true)}
    private fun stepChannel(step:Int,defer:Boolean=false){
        val now=SystemClock.uptimeMillis()
        if(now-lastChannelStep<180)return
        lastChannelStep=now
        val items=if(favoritesOnly)repo.favoriteChannels()else all
        if(items.isEmpty())return
        val index=items.indexOfFirst{it.id==(pendingChannel?:current)?.id}
        val base=if(index<0)if(step<0)0 else -1 else index
        val next=(base+step)%items.size
        val channel=items[if(next<0)next+items.size else next]
        ui.removeCallbacks(commitChannel)
        if(defer){pendingChannel=channel;fullTitle.text="选择频道 · ${channel.name}";fullTitle.visibility=View.VISIBLE;ui.postDelayed(commitChannel,350)}
        else{pendingChannel=null;play(channel,true)}
    }
    private var lastChannelStep=Long.MIN_VALUE/2
    private fun sources(){
        groupPopup?.dismiss();val entries=repo.sourceList()
        val activeNow=repo.activeSource();val manageable=activeNow!="local";val labels=entries.map{"${it.name} · ${it.channels.size} 台"}+(if(manageable)listOf("更新订阅","删除当前源")else emptyList());val rowH=if(touchDevice)42 else 36
        val popup=ListPopupWindow(context);groupPopup=popup;popup.anchorView=sourceButton;popup.isModal=true;popup.width=if(drawer.width>0)drawer.width-dp(24) else dp(368)-dp(24);popup.height=dp((labels.size*rowH+16).coerceAtMost(250));popup.verticalOffset=dp(4);popup.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        popup.setAdapter(object:ArrayAdapter<String>(context,android.R.layout.simple_list_item_1,labels){override fun getView(position:Int,convert:View?,parent:ViewGroup)=TextView(context).apply{text=labels[position];NativeUi.textSize(this,28f);val selPos=(parent as? AbsListView)?.selectedItemPosition;val selected=if(selPos!=null&&selPos>=0)selPos==position else entries.getOrNull(position)?.url==repo.activeSource();isSelected=selected;setTextColor(Color.WHITE);setTypeface(null,if(selected)Typeface.BOLD else Typeface.NORMAL);background=PlaybackButtonStyle.listRowStateListLegacy(NativeUi.scale(context),16f);gravity=Gravity.CENTER_VERTICAL;setPadding(dp(12),0,dp(12),0);minHeight=dp(rowH);maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END
            if(entries.getOrNull(position)?.url==repo.activeSource()){
                val mark=AppIcons.Vector("check"){currentTextColor}.apply{val size=(22*NativeUi.scale(context)).toInt();setBounds(0,0,size,size)}
                setCompoundDrawablesRelative(null,null,mark,null);compoundDrawablePadding=dp(8);contentDescription=labels[position]+"，已选择"
            }
        }})
        popup.setOnItemClickListener{_,_,index,_->popup.dismiss();when{
            index<entries.size->{repo.selectSource(entries[index].url);favoritesOnly=false;refresh();all.firstOrNull()?.let{play(it,true)}}
            index==entries.size->{val active=repo.activeSource();if(active!="local")AppThreads.onIo{repo.subscribe(active);ui.post{if(!released){refresh();NativeUi.notice(context,repo.lastMessage)}}}}
            else->showLiveDialog(AlertDialog.Builder(context).setMessage("删除当前直播源？").setPositiveButton("删除"){_,_->repo.removeSource(repo.activeSource());refresh();all.firstOrNull()?.let{play(it,true)}}.setNegativeButton("取消",null))
        }};popup.show();popup.listView?.let{it.background=PlaybackButtonStyle.panelBackgroundLegacy(NativeUi.scale(context),18f);it.setPadding(dp(8),dp(8),dp(8),dp(8));it.divider=null;it.dividerHeight=0;setupList(it,false);it.selector=android.graphics.drawable.ColorDrawable(Color.TRANSPARENT);it.onItemSelectedListener=object:AdapterView.OnItemSelectedListener{override fun onNothingSelected(parent:AdapterView<*>?){} override fun onItemSelected(parent:AdapterView<*>?,child:View?,position:Int,id:Long){for(i in 0 until it.childCount){val row=it.getChildAt(i) as? TextView ?: continue;val selected=it.firstVisiblePosition+i==position;row.isSelected=selected;row.setTypeface(null,if(selected)Typeface.BOLD else Typeface.NORMAL);row.setTextColor(Color.WHITE)}}};it.post{it.requestFocusFromTouch();it.setSelection(entries.indexOfFirst{it.url==repo.activeSource()}.coerceAtLeast(0))}}
    }
    private fun noteControlFocus(){val focused=controls.findFocus();if(focused?.tag is String)lastControlTag=focused.tag as String}
    private fun closePanels(){drawer.visibility=View.GONE;hideControls()}
    private fun showControls(focus:Boolean=true){
        fullTitle.visibility=View.VISIBLE;overlay.visibility=View.VISIBLE;ui.removeCallbacks(hide)
        if(isDlnaCastActive){
            updateCastOsd()
            ui.removeCallbacks(castOsdTick)
            ui.postDelayed(castOsdTick,500)
        }
        if(focus&&!controls.hasFocus()){
            val remembered=lastControlTag?.let{tag->(0 until controls.childCount).map{controls.getChildAt(it)}.firstOrNull{it.tag==tag&&it.visibility==View.VISIBLE&&it.isEnabled}}
            val target=remembered?:castToggleAction?:controls.getChildAt(0)
            target?.post{target.requestFocusFromTouch()}
        }
        if(isDlnaCastActive)scheduleCastHide()else if(!focus)ui.postDelayed(hide,5000)
    }
    private fun hideControls(){closeCastSpeedList(false);stopCastSeekEditing();noteControlFocus();ui.removeCallbacks(hide);overlay.visibility=View.GONE;fullTitle.visibility=View.GONE;isFocusableInTouchMode=true;requestFocus()}
    private fun showDrawer(){if(current?.id=="cast")return;noteControlFocus();ui.removeCallbacks(hide);overlay.visibility=View.GONE;fullTitle.visibility=View.GONE;current?.let{ch->if(all.any{it.group==ch.group}&&(favoritesOnly||category!=ch.group)){favoritesOnly=false;category=ch.group;refresh()}};drawer.visibility=View.VISIBLE;val playingIndex=shown.indexOfFirst{it.id==current?.id};drawerList.post{drawerList.requestFocusFromTouch();if(playingIndex>=0)drawerList.setSelectionFromTop(playingIndex,dp(6)) else drawerList.setSelection(0)}}
    fun back():Boolean{if(isDlnaCastActive){if(castSpeedList!=null){closeCastSpeedList();return true};if(castSeekEditing){stopCastSeekEditing();scheduleCastHide();return true};if(overlay.visibility==View.VISIBLE){hideControls();return true};(onCastInterrupted?:exit)();return true};if(groupPopup?.isShowing==true){groupPopup?.dismiss();return true};if(drawer.visibility==View.VISIBLE){drawer.visibility=View.GONE;hideControls();return true};if(overlay.visibility==View.VISIBLE){hideControls();return true};return false}
    private var channelDigits=""
    private val selectNumber=Runnable{
        val number=channelDigits.toIntOrNull();channelDigits=""
        val channels=shown.ifEmpty{all}
        if(number!=null&&number in 1..channels.size){drawer.visibility=View.GONE;hideControls();play(channels[number-1],true)}
        else if(number!=null)NativeUi.notice(context,"频道不存在")
    }
    val hasRemotePopup get()=groupPopup?.isShowing==true
    fun selectSourceChannel(){
        refresh()
        repo.allChannels().firstOrNull()?.let{play(it,true)}
    }
    fun handleKey(code:Int,repeatCount:Int=0):Boolean {
        if(isDlnaCastActive)return handleCastKey(code,repeatCount)
        val digit=when(code){in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9->code-KeyEvent.KEYCODE_0;in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9->code-KeyEvent.KEYCODE_NUMPAD_0;else->-1}
        if(digit>=0&&groupPopup?.isShowing!=true){
            if(current?.id=="cast")return true
            if(repeatCount>0)return true
            channelDigits=(channelDigits+digit).takeLast(4);ui.removeCallbacks(selectNumber)
            NativeUi.notice(context,"频道 "+channelDigits);ui.postDelayed(selectNumber,850);return true
        }
        if(channelDigits.isNotEmpty()){
            if(code==KeyEvent.KEYCODE_DPAD_CENTER||code==KeyEvent.KEYCODE_ENTER){ui.removeCallbacks(selectNumber);selectNumber.run();return true}
            ui.removeCallbacks(selectNumber);channelDigits=""
        }

        groupPopup?.takeIf{it.isShowing}?.let{popup->
            if(code==KeyEvent.KEYCODE_BACK){popup.dismiss();return true}
            if(code==KeyEvent.KEYCODE_DPAD_CENTER||code==KeyEvent.KEYCODE_ENTER){val index=popup.selectedItemPosition;if(index>=0)popup.performItemClick(index);return true}
            if(code==KeyEvent.KEYCODE_DPAD_UP||code==KeyEvent.KEYCODE_DPAD_DOWN){
                val list=popup.listView
                val count=list?.adapter?.count?:0
                if(count>0&&list!=null){
                    val selected=list.selectedItemPosition
                    val next=if(code==KeyEvent.KEYCODE_DPAD_UP){if(selected<=0)0 else selected-1}else{if(selected<0)0 else (selected+1).coerceAtMost(count-1)}
                    list.setSelection(next)
                }
                return true
            }
            popup.listView?.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,code));popup.listView?.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP,code));return true
        }
        if(code==KeyEvent.KEYCODE_MENU){if(current?.id=="cast")showControls(true)else if(drawer.visibility==View.VISIBLE){drawer.visibility=View.GONE;hideControls()}else showDrawer();return true}
        if(drawer.visibility==View.VISIBLE){
            val inRail=rail.findFocus()!=null||sourceButton.hasFocus()
            if(code==KeyEvent.KEYCODE_DPAD_LEFT){
                if(inRail)return true
                if(drawerList.hasFocus()){
                    var focused=false
                    for(i in 0 until rail.childCount){val railItem=rail.getChildAt(i);if(railItem.isSelected){focused=railItem.requestFocus();break}}
                    if(!focused)(rail.getChildAt(0)?:sourceButton).requestFocus()
                    return true
                }
                return false
            }
            if(code==KeyEvent.KEYCODE_DPAD_RIGHT){
                if(inRail){drawerList.requestFocus();return true}
                if(drawerList.hasFocus())return true
                return false
            }
            return false
        }
        val navigation=code in listOf(KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER)
        if(!navigation)return false
        if(overlay.visibility!=View.VISIBLE){
            if(current?.id=="cast"){showControls(true);return true}
            when(code){
                KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_LEFT->stepChannel(-1,repeatCount>0)
                KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_DPAD_RIGHT->stepChannel(1,repeatCount>0)
                else->showControls(true)
            }
            return true
        }
        if(!controls.hasFocus()){showControls(true);return true}
        ui.removeCallbacks(hide)
        val buttons=(0 until controls.childCount).map{controls.getChildAt(it)}.filter{it.visibility==View.VISIBLE}
        if(buttons.isEmpty())return true
        val index=buttons.indexOfFirst{it.hasFocus()}.coerceAtLeast(0)
        when(code){
            KeyEvent.KEYCODE_DPAD_LEFT->buttons[(index-1+buttons.size)%buttons.size].requestFocus()
            KeyEvent.KEYCODE_DPAD_RIGHT->buttons[(index+1)%buttons.size].requestFocus()
            KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER->buttons[index].performClick()
        }
        return true
    }
    private fun handleCastKey(code:Int,repeatCount:Int):Boolean{
        if(code in KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE..KeyEvent.KEYCODE_MEDIA_FAST_FORWARD||
            code==KeyEvent.KEYCODE_MEDIA_PLAY||code==KeyEvent.KEYCODE_MEDIA_PAUSE)return true
        val confirm=code==KeyEvent.KEYCODE_DPAD_CENTER||code==KeyEvent.KEYCODE_ENTER
        if(code==KeyEvent.KEYCODE_MENU){
            if(repeatCount==0)if(overlay.visibility==View.VISIBLE)hideControls()else showControls(true)
            return true
        }
        if(!confirm&&code !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT)return false
        if(overlay.visibility!=View.VISIBLE){
            showControls(true)
            return true
        }
        castSpeedList?.let{list->
            val index=list.indexOfChild(list.findFocus()).coerceAtLeast(0)
            when(code){
                KeyEvent.KEYCODE_DPAD_UP->list.getChildAt((index-1).coerceAtLeast(0)).requestFocus()
                KeyEvent.KEYCODE_DPAD_DOWN->list.getChildAt((index+1).coerceAtMost(list.childCount-1)).requestFocus()
                else->if(confirm&&repeatCount==0)list.getChildAt(index).performClick()
            }
            return true
        }
        if(!controls.hasFocus()){showControls(true);return true}
        scheduleCastHide()
        when(code){
            KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT->{
                val right=code==KeyEvent.KEYCODE_DPAD_RIGHT
                if(castSeekEditing)castSeekBy(if(right)10_000L else -10_000L)else moveCastControlFocus(right)
            }
            KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER->if(repeatCount==0){
                if(castTrack.hasFocus()){
                    castSeekEditing=!castSeekEditing
                    castTrack.isSelected=castSeekEditing
                    if(castSeekEditing)NativeUi.notice(context,"左右键调整进度，再按确认结束")
                    scheduleCastHide()
                }else controls.findFocus()?.performClick()
            }
        }
        return true
    }
    private fun moveCastControlFocus(right:Boolean){
        val buttons=(0 until controls.childCount).map{controls.getChildAt(it)}.filter{it.visibility==View.VISIBLE&&it.isFocusable&&it.isEnabled}
        if(buttons.isEmpty())return
        val index=buttons.indexOfFirst{it.hasFocus()}.coerceAtLeast(0)
        buttons[(if(right)index+1 else index-1+buttons.size)%buttons.size].requestFocus()
    }
    private fun scheduleCastHide(){
        ui.removeCallbacks(hide)
        if(castSpeedList!=null||castSeekEditing||castSeekDragging)return
        if(!isDlnaCastActive||CastReceiver.castSession()?.state!=TransportState.PAUSED_PLAYBACK){
            ui.postDelayed(hide,5000)
        }
    }
    private fun updateCastToggleLabel(){
        val pausedState=if(isDlnaCastActive)CastReceiver.castSession()?.state==TransportState.PAUSED_PLAYBACK||nativePlayer?.playWhenReady==false else nativePlayer?.playWhenReady==false
        val label=if(pausedState)"播放" else "暂停"
        castToggleAction?.let{if(it.text!=label)it.text=label}
    }
    private fun stopCastSeekEditing(){
        if(!castSeekEditing)return
        castSeekEditing=false
        castTrack.isSelected=false
    }
    private fun castSeekBy(deltaMs:Long){
        val p=nativePlayer?:return
        if(p.isCurrentMediaItemLive)return
        val base=if(isDlnaCastActive)pendingCastSeek.basePosition(p.currentPosition.coerceAtLeast(0L))else p.currentPosition
        if(isDlnaCastActive)seekCastTo(base+deltaMs)else p.seekTo((base+deltaMs).coerceAtLeast(0L))
    }
    private fun castDurationMs()=nativePlayer?.duration?.coerceAtLeast(0L)?:0L
    private fun seekCastTo(position:Long){
        val p=nativePlayer?:return
        val duration=castDurationMs()
        if(!p.isCurrentMediaItemSeekable||p.isCurrentMediaItemLive||duration<=0L)return
        val target=position.coerceIn(0L,duration)
        CastReceiver.castSession()?.seekTo(target)
        pendingCastSeek.recordSeek(target)
        updateCastOsd()
    }
    private fun toggleCastSpeedList(){
        if(castSpeedList!=null){closeCastSpeedList();return}
        val session=CastReceiver.castSession()?:return
        val rates=PlaybackSpeedPolicy.STEPS
        val list=PlaybackChrome.speedList(context,rates,session.playbackSpeed){rate->
            session.setPlaybackSpeed(rate)
            closeCastSpeedList()
            updateCastOsd()
        }
        castSpeedList=list
        addView(list,LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.END))
        list.getChildAt(rates.indexOf(session.playbackSpeed).coerceAtLeast(0)).requestFocus()
        ui.removeCallbacks(hide)
    }
    private fun closeCastSpeedList(restoreFocus:Boolean=true){
        val list=castSpeedList?:return
        castSpeedList=null
        removeView(list)
        if(restoreFocus){castSpeedButton?.requestFocus();scheduleCastHide()}
    }
    private fun updateCastTime(position:Long){
        val label=if(nativePlayer?.isCurrentMediaItemLive==true)"直播"
            else "${OsdFormatter.formatClock(position)} / ${castDurationMs().takeIf{it>0}?.let(OsdFormatter::formatClock)?:"--:--"}"
        if(castTime.text!=label)castTime.text=label
    }
    private fun updateCastOsd(){
        val p=nativePlayer?:return
        val session=CastReceiver.castSession()
        val duration=castDurationMs()
        val reported=p.currentPosition.coerceAtLeast(0L)
        val position=pendingCastSeek.resolveDisplayPosition(reported)
        castTrack.isEnabled=duration>0&&p.isCurrentMediaItemSeekable&&!p.isCurrentMediaItemLive
        castSpeedButton?.isEnabled=!p.isCurrentMediaItemLive
        val speed=PlaybackChrome.speedLabel(session?.playbackSpeed?:1f)
        castSpeedButton?.let{if(it.text!=speed)it.text=speed}
        if(!castSeekDragging){
            updateCastTime(position)
            setCastProgress(OsdFormatter.progressPermille(position,duration),OsdFormatter.progressPermille(p.bufferedPosition.coerceAtLeast(0L),duration))
        }
        updateCastToggleLabel()
        if(session?.state==TransportState.PAUSED_PLAYBACK)ui.removeCallbacks(hide)
    }
    private fun setCastProgress(played:Int,buffered:Int){
        castTrack.progress=played
        castTrack.secondaryProgress=buffered.coerceIn(played,1000)
    }
    fun command(cmd:String,value:String):Boolean{if(released)return false;if(externalPlayer&&cmd in listOf("liveNext","livePrev","liveLine","liveFull"))return false;return when(cmd){"videoToggle"->{if(isDlnaCastActive){val s=CastReceiver.castSession();when(s?.state){TransportState.PLAYING->s.pause();TransportState.PAUSED_PLAYBACK->s.resume();else->{}}}else{if(player.playWhenReady)player.pause()else player.play()};updateCastToggleLabel();true};"videoPause"->{if(isDlnaCastActive)CastReceiver.castSession()?.pause()else player.pause();updateCastToggleLabel();true};"videoBack"->{castSeekBy(-10000);true};"videoForward"->{castSeekBy(10000);true};"videoFull"->{showControls();true};"liveNext"->{stepChannel(1);true};"livePrev"->{stepChannel(-1);true};"liveLine"->{nextLine();true};"liveFull"->{showDrawer();true};"volumeUp","volumeDown"->{adjustVolume(cmd=="volumeUp");true};else->false}}
    private fun adjustVolume(up: Boolean) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
        }.onFailure {
            runCatching {
                val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, (current + if (up) 1 else -1).coerceIn(0, max), AudioManager.FLAG_SHOW_UI)
            }
        }
    }
    private fun updateAwake(){keepScreenOn=!released&&!paused&&nativePlayer?.let{it.isPlaying||(it.playWhenReady&&it.playbackState==Player.STATE_BUFFERING)}==true}
    fun pause(){readySince=0;rebufferAt=null;ui.removeCallbacks(rebufferCover);ui.removeCallbacks(stablePlayback);ui.removeCallbacks(commitChannel);pendingChannel=null;ui.removeCallbacks(selectNumber);channelDigits="";multicastFor(null);resumePlayback=nativePlayer?.playWhenReady==true;paused=true;cancelRecovery();if(isDlnaCastActive)CastReceiver.castSession()?.pause()else nativePlayer?.pause();updateAwake();ui.removeCallbacks(timeout);ui.removeCallbacks(hide)}
    fun releaseInBackground(){
        if(released||!paused||externalPlayer)return
        parkedPosition=if(current?.id=="cast")nativePlayer?.currentPosition?:parkedPosition else 0L
        playerView.player=null
        val previous=nativePlayer;nativePlayer=null;previous?.release()
        softwarePlayer=0;keepScreenOn=false
    }
    fun resume(){if(!released&&paused&&current!=null){paused=false;multicastFor(current?.streams?.getOrNull(line));if(nativePlayer==null){startLine();if(!resumePlayback)nativePlayer?.pause()}else if(resumePlayback){if(current?.id!="cast")player.seekToDefaultPosition();if(isDlnaCastActive)CastReceiver.castSession()?.resume()else{if(player.playerError!=null)player.prepare();player.play()};if(!externalPlayer)ui.postDelayed(timeout,20000)};updateAwake()}}
    fun stop(){ui.removeCallbacks(selectNumber);channelDigits="";multicastFor(null);groupPopup?.dismiss();released=true;keepScreenOn=false;loading.visibility=View.GONE;ui.removeCallbacksAndMessages(null);playerView.player=null;if(externalPlayer){nativePlayer?.let{detachCastListener(it)};nativePlayer=null;externalPlayer=false}else{nativePlayer?.release();nativePlayer=null}}
}
