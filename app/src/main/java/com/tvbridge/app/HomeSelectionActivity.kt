package com.tvbridge.app

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.FrameLayout

class HomeSelectionActivity:Activity() {
    private var nextRoute=0
    private var waiting=false
    private var left=false
    private var resumed=false
    private val handler=Handler(Looper.getMainLooper())
    private val verify=Runnable {
        if(isFinishing||isDestroyed||!resumed)return@Runnable
        waiting=false
        left=false
        if(isDefault())finishWith(RESULT_OK)
        else if(restoring)finishRestoreFailed()
        else if(nextRoute==1)advance() // Some TV role controllers reject without showing a picker.
        else finishWith(RESULT_FIRST_USER)
    }
    private val timeout=Runnable {
        if(isFinishing||isDestroyed||!waiting)return@Runnable
        waiting=false
        left=false
        if(isDefault())finishWith(RESULT_OK)
        else if(restoring)finishRestoreFailed()
        else finishWith(RESULT_FIRST_USER)
    }

    override fun onCreate(state:Bundle?){
        super.onCreate(state)
        setContentView(FrameLayout(this))
        nextRoute=state?.getInt("route")?:0
        waiting=state?.getBoolean("waiting")?:false
        left=state?.getBoolean("left")?:false
        if(isDefault())finishWith(RESULT_OK)
        else if(waiting)handler.postDelayed(timeout,TIMEOUT_MS)
        else advance()
    }

    private val restoring get()=intent.getBooleanExtra(DesktopTakeover.RESTORE_HOME,false)
    private val target get()=intent.getStringExtra(DesktopTakeover.RESTORE_TARGET)?.let{ComponentName.unflattenFromString(it)}

    private fun isDefault():Boolean {
        DesktopTakeover.invalidateHomeCaches()
        val current=DesktopTakeover.defaultHome(this)?.packageName
        val wanted=target?.packageName
        return if(wanted!=null)current==wanted
            else if(restoring)current!=null&&current!=packageName&&current!="android"
            else current==packageName
    }

    private fun route(index:Int):Intent? = when(index){
        0->if(!restoring&&Build.VERSION.SDK_INT>=29)runCatching{
            getSystemService(android.app.role.RoleManager::class.java)?.let { roles ->
                if(roles.isRoleAvailable(android.app.role.RoleManager.ROLE_HOME))
                    roles.createRequestRoleIntent(android.app.role.RoleManager.ROLE_HOME)else null
            }
        }.getOrNull()else null
        1->Intent(Settings.ACTION_HOME_SETTINGS)
        2->resolver("android","com.android.internal.app.ResolverActivity")
        3->resolver("com.huawei.android.internal.app","com.huawei.android.internal.app.HwResolverActivity")
        else->null
    }

    private fun resolver(pkg:String,name:String):Intent? = runCatching{
        val component=ComponentName(pkg,name)
        val info=packageManager.getActivityInfo(component,0)
        if(!info.enabled||!info.exported||!info.applicationInfo.enabled ||
            (!info.permission.isNullOrEmpty()&&checkCallingOrSelfPermission(info.permission)!=PackageManager.PERMISSION_GRANTED))null
        else Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            .addCategory(Intent.CATEGORY_DEFAULT).setComponent(component)
    }.getOrNull()

    private fun advance(){
        while(nextRoute<4){
            val intent=route(nextRoute++)?:continue
            try{
                waiting=true;left=false
                startActivityForResult(intent,1)
                handler.removeCallbacks(timeout)
                handler.postDelayed(timeout,TIMEOUT_MS)
                return
            }catch(_:RuntimeException){waiting=false}
        }
        if(restoring)finishRestoreFailed()else finishWith(RESULT_FIRST_USER)
    }

    private fun finishRestoreFailed(){
        finishWith(RESULT_FIRST_USER)
    }

    private fun finishWith(result:Int){
        handler.removeCallbacks(timeout)
        setResult(result)
        finish()
        DesktopTakeover.advance(this,true)
    }
    override fun onPause(){resumed=false;handler.removeCallbacks(verify);if(waiting)left=true;super.onPause()}
    override fun onResume(){super.onResume();resumed=true;if(waiting&&left){handler.removeCallbacks(verify);handler.postDelayed(verify,300)}}
    override fun onActivityResult(request:Int,result:Int,data:Intent?){
        super.onActivityResult(request,result,data)
        // HOME may start a new task and deliver RESULT_CANCELED before the chooser closes.
        // Only verify once this activity has actually returned to the foreground.
        if(request==1&&waiting&&resumed){handler.removeCallbacks(verify);handler.postDelayed(verify,300)}
    }
    override fun onSaveInstanceState(state:Bundle){
        super.onSaveInstanceState(state);state.putInt("route",nextRoute);state.putBoolean("waiting",waiting);state.putBoolean("left",left)
    }
    override fun onBackPressed(){finishWith(RESULT_FIRST_USER)}
    override fun onDestroy(){handler.removeCallbacksAndMessages(null);super.onDestroy()}
    private companion object{const val TIMEOUT_MS=120_000L}
}
