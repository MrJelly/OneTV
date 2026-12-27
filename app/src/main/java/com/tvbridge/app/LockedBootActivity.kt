package com.tvbridge.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.widget.TextView

internal fun Activity.showBootWait(){
    setContentView(TextView(this).apply{
        setBackgroundColor(android.graphics.Color.BLACK)
        setTextColor(0xFFD0D8E4.toInt())
        textSize=22f
        gravity=Gravity.CENTER
        text="正在启动系统…"
    })
}

class LockedBootActivity : Activity() {
    private val handler=Handler(Looper.getMainLooper())
    private val waitForUnlock=object:Runnable {
        override fun run(){
            when {
                DesktopTakeover.unlocked(this@LockedBootActivity) -> {
                    if(DesktopTakeover.wanted(this@LockedBootActivity)){
                        runCatching{startActivity(Intent(this@LockedBootActivity,MainActivity::class.java).putExtra("from_boot",true))}
                    }
                    finish()
                }
                SystemClock.elapsedRealtime()>=600_000 -> finish()
                else -> handler.postDelayed(this,2000)
            }
        }
    }

    override fun onCreate(savedInstanceState:Bundle?){
        super.onCreate(savedInstanceState)
        showBootWait()
    }

    override fun onStart(){
        super.onStart()
        handler.removeCallbacks(waitForUnlock)
        handler.post(waitForUnlock)
    }

    override fun onStop(){
        handler.removeCallbacks(waitForUnlock)
        super.onStop()
    }

    override fun onDestroy(){
        handler.removeCallbacks(waitForUnlock)
        super.onDestroy()
    }
}
