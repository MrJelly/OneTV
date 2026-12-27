package com.tvbridge.app

import android.app.*
import android.content.*
import android.os.*

class RemoteHostService:Service(){
    private val health=Handler(Looper.getMainLooper())
    @Volatile private var screenOff=false
    @Volatile private var started=false
    private val check=object:Runnable{
        override fun run(){
            if(!started||screenOff)return
            AppThreads.onState{if(started&&!screenOff)DesktopTakeover.recover(this@RemoteHostService)}
            health.postDelayed(this,60000)
        }
    }
    private var screenReceiver:BroadcastReceiver?=null
    companion object{
        private const val EXTRA_SOURCE="source"
        private const val START_DEBOUNCE_MS=5000L
        @Volatile var running=false;private set
        private var pendingUntil=0L

        fun ensureStarted(context:Context,source:String){
            if(Looper.myLooper()!=Looper.getMainLooper()){
                val app=context.applicationContext
                AppThreads.main.post{ensureStarted(app,source)}
                return
            }
            val now=SystemClock.elapsedRealtime()
            if(running||now<pendingUntil||!canStartForeground(context))return
            val app=context.applicationContext
            pendingUntil=now+START_DEBOUNCE_MS
            try{
                val intent=Intent(app,RemoteHostService::class.java).putExtra(EXTRA_SOURCE,source)
                checkNotNull(androidx.core.content.ContextCompat.startForegroundService(app,intent))
            }catch(e:RuntimeException){
                pendingUntil=0L
                reportRejected(app,"start",source,e)
            }
        }

        private fun canStartForeground(context:Context):Boolean{
            if(Build.VERSION.SDK_INT<31)return true
            if(context is Activity&&(context.isFinishing||context.isDestroyed))return false
            val mainVisible=Hub.activity?.let{it.visible&&!it.isFinishing&&!it.isDestroyed}==true
            val browserVisible=BrowserActivity.active?.let{!it.isFinishing&&!it.isDestroyed}==true
            return mainVisible||browserVisible
        }

        private fun reportRejected(context:Context,stage:String,source:String,error:Throwable){
            android.util.Log.w("RemoteHostService","Foreground service rejected ($stage/$source)",error)
            val safeSource=sanitizeToken(source,"unknown")
            val safeReason=sanitizeToken(error.javaClass.simpleName,"RuntimeException")
            CrashReporter.signal(context,CrashReporter.Signal.REMOTE_FOREGROUND_REJECTED,detail="stage=$stage source=$safeSource reason=$safeReason")
        }

        private fun sanitizeToken(raw:String,fallback:String)=raw.filter{it in 'A'..'Z'||it in 'a'..'z'||it in '0'..'9'||it=='_'||it=='-'}.take(48).ifEmpty{fallback}
    }
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int{
        if(running)return START_STICKY
        pendingUntil=0L
        try{
            promoteForeground()
        }catch(e:RuntimeException){
            stopSelf(startId)
            reportRejected(this,"promote",intent?.getStringExtra(EXTRA_SOURCE)?:"restart",e)
            return START_NOT_STICKY
        }
        running=true
        health.post(::startWhenReady)
        return START_STICKY
    }
    private fun promoteForeground(){
        val manager=getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if(Build.VERSION.SDK_INT>=26)manager.createNotificationChannel(NotificationChannel("remote","手机遥控与文件传输",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java),PendingIntent.FLAG_UPDATE_CURRENT or if(Build.VERSION.SDK_INT>=23)PendingIntent.FLAG_IMMUTABLE else 0)
        val builder=if(Build.VERSION.SDK_INT>=26)Notification.Builder(this,"remote")else Notification.Builder(this)
        val notification=builder.setSmallIcon(R.drawable.notification_icon).setContentTitle("One手机连接服务运行中").setContentText("用于局域网遥控与传文件，可在One遥控设置中停止").setContentIntent(open).setOngoing(true).build()
        if(Build.VERSION.SDK_INT>=29)startForeground(1,notification,android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)else startForeground(1,notification)
    }
    private fun startWhenReady(){
        if(!running)return
        if(!DesktopTakeover.unlocked(this)){health.postDelayed(::startWhenReady,2000);return}
        Hub.start(this)
        screenOff=runCatching{val power=getSystemService(POWER_SERVICE) as PowerManager;!(if(Build.VERSION.SDK_INT>=21)power.isInteractive else power.isScreenOn)}.getOrDefault(false)
        screenReceiver=object:BroadcastReceiver(){override fun onReceive(context:Context,intent:Intent){
            when(intent.action){
                Intent.ACTION_SCREEN_OFF->{screenOff=true;health.removeCallbacks(check)}
                Intent.ACTION_SCREEN_ON->{screenOff=false;health.removeCallbacks(check);health.post(check)}
            }
        }}.also{Receivers.register(this,it,IntentFilter(Intent.ACTION_SCREEN_OFF).apply{addAction(Intent.ACTION_SCREEN_ON)},androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)}
        started=true
        if(screenOff)AppThreads.onState{if(started)DesktopTakeover.recover(this@RemoteHostService)}
        else health.post(check)
        if(Hub.adb.enabled())AppThreads.onIo{Hub.adb.restore()}
    }
    override fun onBind(intent:Intent?)=null
    override fun onDestroy(){started=false;pendingUntil=0L;screenReceiver?.let{try{unregisterReceiver(it)}catch(_:Throwable){}};screenReceiver=null;health.removeCallbacksAndMessages(null);GlobalPointer.hide();running=false;if(Hub.activity==null&&BrowserActivity.active==null)Hub.stop();super.onDestroy()}
}
