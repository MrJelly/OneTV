package com.tvbridge.app

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings

internal object BootOpen {
    private const val NONE=0
    private const val PENDING=1
    private const val DONE=2
    private const val COLD_WINDOW=180_000L
    private const val WAKE_WINDOW=30_000L
    private var bootSignalSeen=false
    private var thisProcessFinished=false
    private fun prefs(context:Context)=context.getSharedPreferences("startup",0)

    @Synchronized fun armCold(context:Context){
        if(bootSignalSeen)return
        bootSignalSeen=true
        sync(context,bootSignal=true)
    }

    @Synchronized fun armWake(context:Context){
        if(sync(context)==PENDING)return
        if(DesktopRecovery.leftForAnApp)return
        val now=SystemClock.elapsedRealtime()
        val p=prefs(context)
        if(BootCycle.within(now,p.getLong("boot_open_wake_at",-1),15_000L))return
        val phase=if(LauncherApps(context).bootApp()!=null)PENDING else NONE
        p.edit().putLong("boot_open_wake_at",now).putLong("boot_open_until",now+WAKE_WINDOW)
            .putInt("boot_open_phase",phase).putInt("boot_open_attempts",0).apply()
    }

    private fun sync(context:Context,bootSignal:Boolean=false):Int{
        val p=prefs(context)
        val elapsed=SystemClock.elapsedRealtime()
        val id=DesktopRecovery.BOOT_ID
        val count=if(Build.VERSION.SDK_INT>=24)Settings.Global.getInt(context.contentResolver,Settings.Global.BOOT_COUNT,-1) else -1
        val previousElapsed=p.getLong("boot_open_elapsed",-1)
        val previousId=p.getString("boot_open_boot_id",null)?:p.getString("boot_open_mark_id",null)
        val previousCount=p.getInt("boot_open_boot_count",-1)
        val changed=BootCycle.changed(id,previousId,count,previousCount,elapsed,previousElapsed)
        val initialized=previousElapsed>=0||previousId!=null||previousCount>=0
        val editor=p.edit().putLong("boot_open_elapsed",elapsed)
        if(id!=null)editor.putString("boot_open_boot_id",id)
        if(count>=0)editor.putInt("boot_open_boot_count",count)
        val phase=p.getInt("boot_open_phase",NONE)
        val bootSignalWithoutIdentity=bootSignal&&id==null&&count<0&&!thisProcessFinished
        if(changed||!initialized||bootSignal&&phase==NONE||bootSignalWithoutIdentity){
            val cold=(bootSignal||(changed&&elapsed<COLD_WINDOW))&&!thisProcessFinished
            val updated=if(cold&&LauncherApps(context).bootApp()!=null)PENDING else NONE
            val deadline=if(cold)elapsed+COLD_WINDOW else -1
            editor.putInt("boot_open_phase",updated).putLong("boot_open_until",deadline)
                .putInt("boot_open_attempts",0).remove("boot_open_wake_at").apply()
            return updated
        }
        if(phase==PENDING&&(elapsed>p.getLong("boot_open_until",-1)||LauncherApps(context).bootApp()==null)){
            editor.putInt("boot_open_phase",DONE).apply()
            return DONE
        }
        editor.apply()
        return phase
    }

    fun mayLaunch(context:Context):Boolean =
        (prefs(context).getBoolean("boot",false) || ticket(context)!=null) &&
            !DesktopRecovery.leftForAnApp && !DesktopPolicy.startsOnSignalSource(context)

    @Synchronized fun ticket(context:Context):Long? =
        if(sync(context)==PENDING)prefs(context).getLong("boot_open_until",-1) else null
    @Synchronized fun attempt(context:Context,ticket:Long):Boolean {
        if(ticket(context)!=ticket)return false
        val p=prefs(context)
        val attempts=p.getInt("boot_open_attempts",0)
        if(attempts>=3){done(context);return false}
        p.edit().putInt("boot_open_attempts",attempts+1).apply()
        return true
    }
    @Synchronized fun failedAttempt(context: Context, ticket: Long): Boolean {
        val p = prefs(context)
        if (p.getLong("boot_open_until", -1L) != ticket) return false
        if (p.getInt("boot_open_attempts", 0) < 3 && SystemClock.elapsedRealtime() + 2_000L <= ticket) return false
        done(context)
        return true
    }
    @Synchronized fun done(context:Context){
        sync(context)
        thisProcessFinished=true
        prefs(context).edit().putInt("boot_open_phase",DONE).apply()
    }
}
