package com.tvbridge.app

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

internal object BootRemotePromptState {
    private val session=BootRemotePromptPolicy()
    @Synchronized fun start(){session.start(SystemClock.elapsedRealtime())}
    @Synchronized fun state(now:Long)=session.state(now)
    @Synchronized fun remaining(now:Long)=session.remaining(now)
    @Synchronized fun input(){session.input()}
    @Synchronized fun shown(now:Long)=session.shown(now)
}

internal class BootRemotePrompt(
    private val activity:Activity,
    private val root:FrameLayout,
    private val available:()->Boolean,
    private val qr:()->Bitmap?,
    private val menuBounds:()->Rect?
) {
    private val ui=Handler(Looper.getMainLooper())
    private var resumed=false
    private var monitoring=false
    private var card:LinearLayout?=null
    private var image:ImageView?=null
    private var displayedBitmap:Bitmap?=null
    private var previewCheck:Runnable?=null
    private fun dp(value:Int)=(value*2*NativeUi.scale(activity)).toInt()
    private val verticalPadding get()=dp(12)
    private val check=object:Runnable{
        override fun run(){
            if(!resumed||activity.isFinishing||activity.isDestroyed){monitoring=false;return}
            val elapsed=SystemClock.elapsedRealtime()
            when(BootRemotePromptState.state(elapsed)){
                BootRemotePromptPolicy.State.FINISHED->{monitoring=false;return}
                BootRemotePromptPolicy.State.WAITING->{ui.postDelayed(this,BootRemotePromptState.remaining(elapsed));return}
                BootRemotePromptPolicy.State.READY->Unit
            }
            val bitmap=qr()?.takeUnless{it.isRecycled}
            val menu=menuBounds()
            if(available()&&root.isAttachedToWindow&&bitmap!=null&&menu!=null){monitoring=false;show(bitmap,elapsed,menu)}
            else ui.postDelayed(this,1000)
        }
    }
    fun resume(){resumed=true;ui.removeCallbacks(check);monitoring=true;ui.post(check)}
    fun pause(){resumed=false;if(monitoring)ui.removeCallbacks(check);monitoring=false;dismiss()}
    fun preview(){
        var remaining=10
        val task=object:Runnable{override fun run(){
            if(!resumed)return
            val bitmap=qr()?.takeUnless{it.isRecycled}
            val menu=menuBounds()
            if(available()&&bitmap!=null&&menu!=null){previewCheck=null;show(bitmap,SystemClock.elapsedRealtime(),menu,true)}
            else if(--remaining>0)ui.postDelayed(this,1000)
        }}
        previewCheck?.let{ui.removeCallbacks(it)};previewCheck=task;ui.post(task)
    }
    private fun recordInput(){
        BootRemotePromptState.input()
        if(monitoring)ui.removeCallbacks(check)
        monitoring=false
    }
    fun interaction(){
        recordInput()
        val view=card?:return
        ui.post{if(card===view)dismiss()}
    }
    fun input():Boolean{
        recordInput()
        return dismiss()
    }
    fun refresh(){
        val panel=card?:return
        menuBounds()?.let{menu->
            val next=cardLayout(menu)
            val old=panel.layoutParams as FrameLayout.LayoutParams
            if(old.width!=next.width||old.height!=next.height||old.bottomMargin!=next.bottomMargin||old.rightMargin!=next.rightMargin){
                panel.layoutParams=next
                image?.layoutParams=LinearLayout.LayoutParams(qrSize(menu),qrSize(menu))
            }
        }
        val bitmap=qr()?.takeUnless{it.isRecycled}?:return
        if(bitmap!==displayedBitmap){image?.setImageBitmap(bitmap);displayedBitmap=bitmap}
    }
    fun dismiss():Boolean{
        previewCheck?.let{ui.removeCallbacks(it)};previewCheck=null
        val view=card?:return false
        card=null;image?.setImageDrawable(null);image=null;displayedBitmap=null
        view.animate().cancel();root.removeView(view)
        return true
    }
    private fun label(text:String,size:Float,color:Int=Color.WHITE)=TextView(activity).apply{
        this.text=text;setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,size*NativeUi.scale(activity));setTextColor(color);isFocusable=false
    }
    private fun qrSize(menu:Rect)=minOf(menu.height()-2*verticalPadding,dp(108)).coerceAtLeast(1)
    private fun cardLayout(menu:Rect):FrameLayout.LayoutParams{
        val bounds=Rect();root.getGlobalVisibleRect(bounds)
        val inset=dp(12)
        val width=minOf(dp(300),(root.width-2*inset).coerceAtLeast(1))
        return FrameLayout.LayoutParams(width,menu.height(),Gravity.BOTTOM or Gravity.RIGHT).apply{
            rightMargin=inset;bottomMargin=(bounds.bottom-menu.bottom).coerceAtLeast(0)
        }
    }
    private fun show(bitmap:Bitmap,elapsed:Long,menu:Rect,preview:Boolean=false){
        if(card!=null)return
        val panel=LinearLayout(activity).apply{
            tag="boot-remote-prompt"
            orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL
            setPadding(dp(18),verticalPadding,dp(18),verticalPadding)
            isFocusable=false;isClickable=true
            background=GlassUi.dockGlass(this,24f)
        }
        val size=qrSize(menu)
        image=ImageView(activity).apply{
            tag="boot-remote-qr";contentDescription="手机扫码连接 One"
            scaleType=ImageView.ScaleType.FIT_CENTER
            background=GradientDrawable().apply{setColor(Color.WHITE);cornerRadius=size*0.08f}
            setImageBitmap(bitmap)
        }
        panel.addView(image,LinearLayout.LayoutParams(size,size))
        val words=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER_VERTICAL}
        val header=LinearLayout(activity).apply{gravity=Gravity.CENTER_VERTICAL}
        header.addView(label("找不到遥控器？",28f).apply{setTypeface(null,Typeface.BOLD)},LinearLayout.LayoutParams(0,-2,1f))
        header.addView(label("×",40f,0xffd6e4f5.toInt()).apply{
            gravity=Gravity.CENTER;contentDescription="关闭连接提示"
            includeFontPadding=false
            background=android.graphics.drawable.StateListDrawable().apply{
                fun circle(fill:Int,stroke:Int)=GradientDrawable().apply{
                    shape=GradientDrawable.OVAL;setColor(fill);setStroke(dp(1).coerceAtLeast(1),stroke)
                }
                addState(intArrayOf(android.R.attr.state_pressed),circle(0x42ffffff,0x80ffffff.toInt()))
                addState(intArrayOf(android.R.attr.state_focused),circle(0x33ffffff,0x70ffffff))
                addState(intArrayOf(),circle(0x20ffffff,0x36ffffff))
            }
            setOnClickListener{input()};NativeUi.touchClicks(this)
        },LinearLayout.LayoutParams(dp(32),dp(32)).apply{marginStart=dp(6)})
        words.addView(header,LinearLayout.LayoutParams(-1,-2))
        words.addView(label("手机扫码连接",28f).apply{setTypeface(null,Typeface.BOLD)},LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(3)})
        words.addView(label("连接同一网络即可",23f,0xffc6d4e2.toInt()),LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(5)})
        words.addView(label("按返回键关闭",21f,0xff9eafc0.toInt()),LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(9)})
        panel.addView(words,LinearLayout.LayoutParams(0,-2,1f).apply{marginStart=dp(16)})
        if(!preview&&!BootRemotePromptState.shown(elapsed)){image?.setImageDrawable(null);image=null;return}
        card=panel;displayedBitmap=bitmap
        root.addView(panel,cardLayout(menu))
        panel.alpha=0f;panel.translationY=dp(8).toFloat()
        panel.animate().alpha(1f).translationY(0f).setDuration(180).start()
        panel.announceForAccessibility("找不到遥控器？手机扫码连接，按返回键关闭")
    }
}
