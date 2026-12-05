package com.tvbridge.app

internal object BootCycle {
    fun changed(id:String?,previousId:String?,count:Int,previousCount:Int,elapsed:Long,previousElapsed:Long):Boolean =
        when {
            id!=null&&previousId!=null -> id!=previousId
            count>=0&&previousCount>=0 -> count!=previousCount
            else -> previousElapsed>=0&&elapsed<previousElapsed
        }

    fun within(elapsed:Long,start:Long,duration:Long)=start>=0&&elapsed-start in 0L..duration
}
