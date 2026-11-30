package com.tvbridge.app

internal object BootCycle {
    fun changed(id:String?,previousId:String?,stamp:Long,previousStamp:Long,initialized:Boolean):Boolean =
        !initialized || when{
            id!=null&&previousId!=null->id!=previousId
            else->kotlin.math.abs(stamp-previousStamp)>=120_000L
        }
}
