package com.tvbridge.app

internal object DreamState {
    fun current():Boolean? = runCatching{
        val manager=Class.forName("android.os.ServiceManager")
        val binder=manager.getMethod("getService",String::class.java).invoke(null,"dreams") as? android.os.IBinder ?: return null
        val stub=Class.forName("android.service.dreams.IDreamManager\$Stub")
        val service=stub.getMethod("asInterface",android.os.IBinder::class.java).invoke(null,binder)
        Class.forName("android.service.dreams.IDreamManager").getMethod("isDreaming").invoke(service) as Boolean
    }.getOrNull()
}
