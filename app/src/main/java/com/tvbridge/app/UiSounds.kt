package com.tvbridge.app

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.media.SoundPool
import android.os.SystemClock
import android.view.KeyEvent
import java.util.WeakHashMap

object UiSounds {
    private data class State(var keyAt:Long=-1000,var playedAt:Long=-1000)
    private val states=WeakHashMap<Activity,State>()
    fun enabled(context:Context)=context.getSharedPreferences("appearance",0).getBoolean("ui_sounds",false)
    fun setEnabled(context:Context,value:Boolean){context.getSharedPreferences("appearance",0).edit().putBoolean("ui_sounds",value).apply();if(value)play(context)else release()}
    private val roots=WeakHashMap<android.view.View,Boolean>()
    private var clickedAt=-1000L
    fun attach(activity:Activity)=observe(activity,activity.window.decorView)
    fun observe(activity:Activity,root:android.view.View){
        if(roots.put(root,true)==true)return
        val state=states.getOrPut(activity){State()}
        val app=activity.applicationContext
        root.viewTreeObserver.addOnGlobalFocusChangeListener{old,new->
            if(old!==new&&new!=null&&state.keyAt!=state.playedAt&&SystemClock.uptimeMillis()-state.keyAt in 0..250){state.playedAt=state.keyAt;play(app)}
        }
    }
    fun key(activity:Activity,event:KeyEvent){
        val state=states[activity]?:return
        if(event.action==KeyEvent.ACTION_DOWN){
            if(event.keyCode !in listOf(KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT)){
                state.keyAt=-1000;if(event.repeatCount==0&&event.keyCode==KeyEvent.KEYCODE_BACK)play(activity);return
            };state.keyAt=SystemClock.uptimeMillis()
        }else if(event.action==KeyEvent.ACTION_UP&&!event.isCanceled&&event.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER))click(activity)
    }
    fun click(context:Context){GlassUi.activity(context)?.let{states[it]?.keyAt=-1000};val now=SystemClock.uptimeMillis();if(now-clickedAt<80)return;clickedAt=now;play(context)}
    private var pool:SoundPool?=null
    private var sound=0
    private var ready=false
    private var pending=false
    private var loading=false
    private var loadGen=0
    @Synchronized fun release(){
        loadGen++
        val active=pool
        pool=null;sound=0;ready=false;pending=false;loading=false
        runCatching{active?.release()}
    }
    @Synchronized private fun play(context:Context){
        if(!enabled(context))return
        val app=context.applicationContext
        if(ready){runCatching{pool?.play(sound,.6f,.6f,1,0,1f)};return}
        pending=true
        if(loading||pool!=null)return
        loading=true
        val gen=loadGen
        AppThreads.onIo(onRejected={synchronized(this){if(gen==loadGen){loading=false;pending=false}}}){
            val path=runCatching{
                val file=java.io.File(app.cacheDir,"one-ui-click.wav")
                if(!file.isFile||file.length()!=44L+882L*2L){
                    val samples=882;val data=java.nio.ByteBuffer.allocate(44+samples*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    data.put("RIFF".toByteArray()).putInt(36+samples*2).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(22050).putInt(44100).putShort(2).putShort(16).put("data".toByteArray()).putInt(samples*2)
                    repeat(samples){i->val t=i/22050.0;val envelope=kotlin.math.sin(Math.PI*i/samples)*kotlin.math.exp(-t*80);val wave=kotlin.math.sin(2*Math.PI*1050*t)+.35*kotlin.math.sin(2*Math.PI*1550*t);data.putShort((wave*envelope*6500).toInt().toShort())}
                    file.writeBytes(data.array())
                }
                file.path
            }.getOrNull()
            synchronized(this){
                if(gen!=loadGen||pool!=null)return@synchronized
                loading=false
                if(path==null||!enabled(app)){pending=false;return@synchronized}
                runCatching{
                    val created=if(android.os.Build.VERSION.SDK_INT>=21){
                        SoundPool.Builder().setMaxStreams(2).setAudioAttributes(
                            android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                        ).build()
                    }else @Suppress("DEPRECATION") SoundPool(2,AudioManager.STREAM_MUSIC,0)
                    pool=created
                    created.setOnLoadCompleteListener { loaded, id, status ->
                        synchronized(this) {
                            if (gen == loadGen && loaded === pool) {
                                if (status != 0) release() else {
                                    sound=id
                                    ready=true
                                    val playNow=pending
                                    pending=false
                                    if(playNow && enabled(app)) runCatching { loaded.play(id,.6f,.6f,1,0,1f) }
                                }
                            }
                        }
                    }
                    if(created.load(path,1)==0) release()
                }.onFailure{release()}
            }
        }
    }
}
