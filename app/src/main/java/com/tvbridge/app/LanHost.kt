package com.tvbridge.app

import java.io.IOException
import java.net.BindException
import java.util.concurrent.TimeUnit

/** Only the boot executor owns the listener. Delayed retries and fatal callbacks re-enter that queue. */
internal class LanHost(
    private val schedule:(Long,()->Unit)->Unit = { delay,action ->
        AppThreads.main.postDelayed({ AppThreads.onBoot(action) },delay)
    }
) {
    data class State(val server:LanServer?=null,val notice:String="")
    @Volatile var state=State(notice="手机连接服务未启动")
        private set
    private var generation=0L
    private val delays=longArrayOf(1_000,3_000,10_000,30_000)

    fun start(open:((LanServer)->Unit)->LanServer) {
        if(state.server!=null)return
        connect(++generation,0,open)
    }

    fun stop() {
        generation++
        val old=state.server
        state=State(notice="手机连接服务未启动")
        old?.close()
    }

    private fun connect(id:Long,attempt:Int,open:((LanServer)->Unit)->LanServer){
        if(generation!=id)return
        state=State(notice="手机连接服务启动中")
        var candidate:LanServer?=null
        fun failed(reason:String,count:Int){
            val delay=delays.getOrNull(count)
            if(delay==null){state=State(notice="$reason，请重试");return}
            state=State(notice="$reason，${delay/1000} 秒后重试")
            schedule(delay){connect(id,count+1,open)}
        }
        try{
            val since=System.nanoTime()
            candidate=open { dead ->
                schedule(0){
                    if(generation==id && state.server===dead){
                        val stable=System.nanoTime()-since >= TimeUnit.MINUTES.toNanos(1)
                        failed("手机连接已中断",if(stable)0 else attempt)
                    }
                }
            }
            candidate.start()
            state=State(server=candidate)
        }catch(e:Exception){
            candidate?.close()
            val reason=when(e){
                is BindException -> "遥控端口不可用"
                is IOException -> "遥控服务启动失败"
                is IllegalStateException -> "接收目录不可用"
                else -> "遥控服务未启动"
            }
            failed(reason,attempt)
        }
    }
}
