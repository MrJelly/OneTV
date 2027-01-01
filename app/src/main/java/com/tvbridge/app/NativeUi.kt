package com.tvbridge.app

import com.tvbridge.browserui.roundedRectPath

import android.app.Activity

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.*
import android.view.*
import java.lang.ref.WeakReference

object NativeUi {
    internal const val CONTROL_DETAIL="one.control.detail";internal const val QR_BOX="one.qr.box";private const val LIST_TAG="one.native.list"
    private var controlOrigin=WeakReference<View>(null)
    private var dialogRootFocus=WeakReference<View>(null)
    private var dialogRestoreEditText=false
    private val listHandlers=java.util.WeakHashMap<com.tvbridge.browserui.UnifiedList,(Int)->Unit>()
    private val listCaps=java.util.WeakHashMap<com.tvbridge.browserui.UnifiedList,Int>()
    internal fun selectControl(view:View){
        controlOrigin.get()?.isSelected=false
        controlOrigin=WeakReference(view);view.isSelected=true
    }
    private var noticeView=WeakReference<android.widget.TextView>(null)
    private val notices=android.os.Handler(android.os.Looper.getMainLooper())
    private var dismissNotice:Runnable?=null
    fun notice(context:Context,message:String){
        val activity=GlassUi.activity(context)?:return
        activity.runOnUiThread{
            if(activity.isFinishing)return@runOnUiThread
            dismissNotice?.let{notices.removeCallbacks(it)}
            noticeView.get()?.let{old->old.animate().cancel();(old.parent as? ViewGroup)?.removeView(old)}
            val root=activity.findViewById<android.widget.FrameLayout>(android.R.id.content)?:return@runOnUiThread
            val unit=scale(activity)
            val inBrowser=activity.javaClass.name=="com.tvbridge.app.BrowserActivity"
            val label=android.widget.TextView(activity).apply{
                text=message;gravity=Gravity.CENTER;maxLines=3;if(inBrowser)maxWidth=((root.width.takeIf{it>0}?:(1920*unit).toInt())-(64*unit).toInt()).coerceAtMost((1280*unit).toInt()).coerceAtLeast((320*unit).toInt());setTextColor(if(inBrowser)Color.WHITE else GlassUi.ink(activity));NativeUi.textSize(this,30f)
                setPadding((24*unit).toInt(),(16*unit).toInt(),(24*unit).toInt(),(16*unit).toInt())
                background=if(inBrowser)com.tvbridge.browserui.PlaybackButtonStyle.panelBackground(unit,18f) else GlassUi.surface(this,22f,dense=true);isFocusable=false;isClickable=false
                accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
                alpha=0f;translationY=-24*unit
            }
            root.addView(label,android.widget.FrameLayout.LayoutParams(-2,-2,if(inBrowser)Gravity.CENTER else Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply{if(!inBrowser)topMargin=(28*unit).toInt();leftMargin=(32*unit).toInt();rightMargin=(32*unit).toInt()})
            noticeView=WeakReference(label);label.animate().alpha(1f).translationY(0f).setDuration(160).start()
            dismissNotice=Runnable{
                dismissNotice=null
                label.animate().alpha(0f).translationY(-20*unit).setDuration(160).withEndAction{(label.parent as? ViewGroup)?.removeView(label)}.start()
            }
            notices.postDelayed(dismissNotice!!,1840)
        }
    }
    fun trailing(view:android.widget.TextView,value:String,ink:Boolean=false):Drawable {
        val unit=scale(view.context);val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply{textSize=BODY_TEXT_SIZE*unit}
        val shift=view.compoundDrawablePadding
        val width=(paint.measureText(value)+56*unit).toInt();val height=(32*unit).toInt()
        val arrow=AppIcons.Vector("chevron-right"){view.currentTextColor}
        return object:Drawable(){
            override fun draw(canvas:android.graphics.Canvas){
                paint.color=if(ink)view.currentTextColor else GlassUi.muted(view.context);canvas.drawText(value,bounds.left.toFloat()+shift,bounds.centerY()-(paint.ascent()+paint.descent())/2,paint)
                arrow.setBounds(bounds.right-(32*unit).toInt()+shift,bounds.centerY()-(16*unit).toInt(),bounds.right+shift,bounds.centerY()+(16*unit).toInt());arrow.draw(canvas)
            }
            override fun setAlpha(alpha:Int){};override fun setColorFilter(filter:android.graphics.ColorFilter?){}
            @Deprecated("Legacy Drawable") override fun getOpacity()=android.graphics.PixelFormat.TRANSLUCENT
        }.apply{setBounds(0,0,width,height)}
    }
    fun touchClicks(view:View){
        view.isSoundEffectsEnabled=false
        view.isFocusableInTouchMode=false
        var longClicked=false
        val longPress=Runnable{if(view.isPressed&&view.isLongClickable)longClicked=view.performLongClick()}
        view.addOnAttachStateChangeListener(object:View.OnAttachStateChangeListener{
            override fun onViewAttachedToWindow(v:View){}
            override fun onViewDetachedFromWindow(v:View){v.removeCallbacks(longPress);v.isPressed=false}
        })
        view.setOnTouchListener{target,event->
            if(!target.isEnabled)return@setOnTouchListener false
            when(event.actionMasked){
                MotionEvent.ACTION_DOWN->{longClicked=false;target.isPressed=true;target.postDelayed(longPress,ViewConfiguration.getLongPressTimeout().toLong());true}
                MotionEvent.ACTION_MOVE->{if(event.x<0||event.y<0||event.x>=target.width||event.y>=target.height){target.isPressed=false;target.removeCallbacks(longPress)};true}
                MotionEvent.ACTION_UP->{val click=target.isPressed&&!longClicked;target.isPressed=false;target.removeCallbacks(longPress);if(click){UiSounds.click(target.context);target.performClick()};true}
                MotionEvent.ACTION_CANCEL->{target.isPressed=false;target.removeCallbacks(longPress);true}
                else->false
            }
        }
    }
    fun scale(context:Context):Float {val metrics=context.resources.displayMetrics;return minOf(metrics.widthPixels/1920f,metrics.heightPixels/1080f)}
    const val BODY_TEXT_SIZE = 30f
    fun textSize(view:android.widget.TextView,pixels:Float){view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,pixels*scale(view.context))}
    private var dialog=WeakReference<android.app.Dialog>(null)
    private val dialogStack=mutableListOf<WeakReference<android.app.Dialog>>()
    private val backgroundDialogs=mutableListOf<WeakReference<android.app.Dialog>>()
    fun registerBackgroundDialog(value:android.app.Dialog){
        backgroundDialogs.removeAll{it.get()?.isShowing!=true}
        backgroundDialogs.add(WeakReference(value))
    }
    fun dismissBackgroundDialogs(){
        val targets=backgroundDialogs.mapNotNull{it.get()}.filter{it.isShowing}
        backgroundDialogs.clear()
        targets.asReversed().forEach{it.dismiss()}
    }
    private var hiddenQrBox:WeakReference<android.view.View>?=null
    private fun hideQrBox(qrBox:android.view.View){qrBox.visibility=android.view.View.GONE;hiddenQrBox=WeakReference(qrBox)}
    private fun restoreQrBox(){hiddenQrBox?.get()?.let{it.visibility=android.view.View.VISIBLE};hiddenQrBox=null}
    fun focusedDialogView()=dialog.get()?.takeIf{it.isShowing}?.currentFocus
    fun inputDialogText(text:String):Boolean?=dialog.get()?.takeIf{it.isShowing}?.let{RemoteText.insert(it.currentFocus,text)}
    fun settingsRowHeight(context:Context)=(104*scale(context)).toInt()
    fun settingsRowGap(context:Context)=(12*scale(context)).toInt()

    fun optionButton(context:Context,label:String,value:String="",selected:Boolean=false,center:Boolean=false):android.widget.Button{
        val scale=scale(context)
        return android.widget.Button(context).apply{
            text=label
            isAllCaps=false;isSingleLine=true
            ellipsize=android.text.TextUtils.TruncateAt.END
            gravity=(if(center)Gravity.CENTER_HORIZONTAL else Gravity.START) or Gravity.CENTER_VERTICAL
            minWidth=0;minimumWidth=0;minHeight=0;minimumHeight=0
            val padding=(20*scale).toInt()
            setPadding(padding,0,padding,0)
            textSize(this,30f)
            setTextColor(GlassUi.colors(context))
            if(android.os.Build.VERSION.SDK_INT>=21){backgroundTintList=null;stateListAnimator=null}
            if(android.os.Build.VERSION.SDK_INT>=26)defaultFocusHighlightEnabled=false
            background=GlassUi.settingsRow(this)
            if(value.isNotEmpty())setCompoundDrawablesRelative(null,null,trailing(this,value,ink=true),null)
            isSelected=selected
            NativeUi.touchClicks(this)
        }
    }
    internal fun styleDialogAction(button:android.widget.Button,video:Boolean,dark:Boolean?=null,detail:View?=null){
        val context=button.context
        fun dp(value:Int)=(value*2*scale(context)).toInt()
        button.isSoundEffectsEnabled=false;textSize(button,30f);button.isAllCaps=false;button.maxLines=1;button.ellipsize=android.text.TextUtils.TruncateAt.END
        button.minWidth=0;button.minimumWidth=0;button.minHeight=0;button.minimumHeight=0
        if(android.os.Build.VERSION.SDK_INT>=21){button.backgroundTintList=null;button.stateListAnimator=null;button.elevation=0f}
        button.setPadding(dp(8),0,dp(8),0)
        button.background=if(video)com.tvbridge.browserui.PlaybackButtonStyle.listRowStateList(scale(context),16f)else GlassUi.surface(button,18f,video=video,dark=dark,scene=!video&&detail==null,nested=false)
        if(video)button.setTextColor(Color.WHITE)else button.setTextColor(GlassUi.colors(context,dark?:HomeAppearance.dark(context)))
        button.setTypeface(null,android.graphics.Typeface.NORMAL)
    }
    fun show(builder:AlertDialog.Builder,compact:Boolean=false,widthDp:Int?=null,anchor:View?=null,maxListHeightDp:Int?=null,initialFocus:View?=null,listIcons:List<String> = emptyList(),fillDetailWith:View?=null,browserStyle:Boolean=false,listItems:List<String>?=null,onListItem:((Int)->Unit)?=null,listCurrentIndex:Int=-1):AlertDialog {
        val video=browserStyle||GlassUi.video(builder.context)
        val dark=if(browserStyle)true else null
        val detail=GlassUi.activity(builder.context)?.window?.decorView?.findViewWithTag<View>(CONTROL_DETAIL)?.takeIf{it.isShown&&it.width>0&&it.height>0}
        if(!video&&detail==null){
            val qrBox=GlassUi.activity(builder.context)?.window?.decorView?.findViewWithTag<View>(CONTROL_DETAIL)?.let{it as? ViewGroup}?.let{group->(0 until group.childCount).map{group.getChildAt(it)}.firstOrNull{it.tag==QR_BOX}}
            val qrWasVisible=qrBox!=null&&qrBox.visibility==View.VISIBLE
            if(qrWasVisible)qrBox!!.visibility=View.GONE
            try{GlassUi.invalidateScene();GlassUi.prepareScene(builder.context)}finally{if(qrWasVisible)qrBox!!.visibility=View.VISIBLE}
        }
        val value=builder.create()
        dialogStack.removeAll{it.get()?.isShowing!=true}
        if(dialogStack.isEmpty()){
            dialogRootFocus=WeakReference(GlassUi.activity(builder.context)?.currentFocus?.takeIf{it.isShown})
            dialogRestoreEditText=anchor is android.widget.EditText
        }
        value.setOnDismissListener{handleExternalDismiss(value)}
        if(android.os.Build.VERSION.SDK_INT>=21)value.create()else {
            value.window?.let{it.attributes=it.attributes.apply{alpha=0f;windowAnimations=0}}
            value.show()
        }
        GlassUi.activity(value.context)?.let{activity->
            val decor=value.window!!.decorView
            val focusRecovery=DpadFocusRecovery(decor)
            UiSounds.observe(activity,decor)
            value.setOnKeyListener{_,_,event->
                if(com.tvbridge.browserui.RemotePress.shared.consume(event,DesktopGuardService::checkKeyDelivery))true
                else {UiSounds.key(activity,event);focusRecovery.recover(event)}
            }
        }
        val context=value.context;val density=2*scale(context)
        fun dp(n:Int)=(n*density).toInt()
        fun detach(view:View){(view.parent as? ViewGroup)?.removeView(view)}
        val window=value.window?:return value
        GlassUi.activity(context)?.let{activity->
            window.decorView.systemUiVisibility=activity.window.decorView.systemUiVisibility
            if(android.os.Build.VERSION.SDK_INT>=28){
                window.attributes=window.attributes.apply{
                    layoutInDisplayCutoutMode=activity.window.attributes.layoutInDisplayCutoutMode
                }
            }
        }
        val old=window.decorView
        val titleId=context.resources.getIdentifier("alertTitle","id","android")
        val title=old.findViewById<android.widget.TextView>(titleId)
        val message=old.findViewById<android.widget.TextView>(android.R.id.message)
        val custom=old.findViewById<ViewGroup>(android.R.id.custom)?.takeIf{it.childCount>0}
        val ownList=listItems!=null
        val list=if(ownList)com.tvbridge.browserui.UnifiedList(context,scale(context),com.tvbridge.browserui.UnifiedList.Style(
            paddingDp=0,panelBackground=false,requireFocus=true,
            textColor=if(video)Color.WHITE else GlassUi.colors(context,dark?:HomeAppearance.dark(context)).defaultColor,
            rowBackground={rowView,unit,current->
                if(video)com.tvbridge.browserui.PlaybackButtonStyle.listRowStateList(unit,current=current)
                else GlassUi.settingsRow(rowView,video=false,dark=dark,heightPx=dp(40))
            },
            iconDrawable={key,color->AppIcons.Vector(key){color}}
        )).apply{tag=LIST_TAG} else null
        fun hasEditText(view:View?):Boolean=view is android.widget.EditText||(view is ViewGroup&&(0 until view.childCount).any{hasEditText(view.getChildAt(it))})
        if(anchor !is android.widget.EditText&&!hasEditText(custom)){
            GlassUi.activity(context)?.let{it.currentFocus?:it.window?.decorView?.findFocus()}?.takeIf{it is android.widget.EditText}?.let{editing->
                editing.clearFocus()
                (context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.hideSoftInputFromWindow(editing.windowToken,0)
            }
        }
        var dialogWidth=minOf(dp(widthDp?:if(compact)300 else if(custom!=null)430 else if(list!=null)380 else 340),detail?.width?:(context.resources.displayMetrics.widthPixels*.76f).toInt())
        val buttons=listOf(AlertDialog.BUTTON_NEGATIVE,AlertDialog.BUTTON_NEUTRAL,AlertDialog.BUTTON_POSITIVE).mapNotNull{which->value.getButton(which)?.takeIf{it.visibility==View.VISIBLE}?.let{which to it}}
        val panel=android.widget.LinearLayout(context).apply{orientation=android.widget.LinearLayout.VERTICAL;setPadding(dp(16),dp(14),dp(16),dp(14));background=if(video)com.tvbridge.browserui.PlaybackButtonStyle.panelBackground(scale(context),18f)else if(detail!=null)GlassUi.dockGlass(this,28f)else GlassUi.surface(this,28f,video=video,dark=dark,dense=true,scene=!video)}
        if(compact)panel.setPadding(dp(12),dp(8),dp(12),dp(8))
        if(title!=null&&title.text.isNotBlank()){
            detach(title);textSize(title,34f);title.setTextColor(if(video)Color.WHITE else GlassUi.colors(context,dark?:HomeAppearance.dark(context)).defaultColor);title.setTypeface(null,android.graphics.Typeface.BOLD);title.setPadding(0,0,0,0)
            panel.addView(title,android.widget.LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(12)})
        }
        if(message!=null&&message.text.isNotBlank()){
            detach(message);textSize(message,30f);message.setTextColor(if(video)Color.WHITE else GlassUi.colors(context,dark?:HomeAppearance.dark(context)).defaultColor);message.setLineSpacing(dp(5).toFloat(),1f);message.setPadding(0,0,0,0)
            val scroll=android.widget.ScrollView(context).apply{isFillViewport=false;addView(message)}
            panel.addView(scroll,android.widget.LinearLayout.LayoutParams(-1,if(message.text.length>160)dp(150)else -2).apply{bottomMargin=dp(12)})
        }
        if(custom!=null){
            detach(custom);custom.setPadding(0,0,0,0)
            var customHeight=-2
            if(custom is android.widget.ScrollView){
                val widthSpec=View.MeasureSpec.makeMeasureSpec((dialogWidth-panel.paddingLeft-panel.paddingRight).coerceAtLeast(1),View.MeasureSpec.EXACTLY)
                custom.measure(widthSpec,View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
                if(custom.measuredHeight>dp(300))customHeight=dp(300)
            }
            panel.addView(custom,android.widget.LinearLayout.LayoutParams(-1,customHeight).apply{bottomMargin=if(compact||buttons.isEmpty())0 else dp(12)})
        }
        if(list!=null){
            val labels=listItems.orEmpty()
            val capDp=maxListHeightDp?:((labels.size*46-6).coerceIn(44,300))
            val maxVisible=((capDp+6)/46).coerceAtLeast(1)
            list.onBeforeActivate={value.dismiss()};onListItem?.let{listHandlers[list]=it};listCaps[list]=maxVisible
            list.setRows(labels.mapIndexed{index,label->com.tvbridge.browserui.UnifiedList.Row(label,checked=index==listCurrentIndex,icon=listIcons.getOrNull(index)){onListItem?.invoke(index)}},maxVisible,initialPosition=listCurrentIndex)
            panel.addView(list,android.widget.LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(12)})
        }
        if(buttons.isNotEmpty()){
            val row=android.widget.LinearLayout(context).apply{gravity=android.view.Gravity.CENTER;orientation=android.widget.LinearLayout.HORIZONTAL}
            buttons.forEach{(_,button)->detach(button);styleDialogAction(button,video,dark,detail)}
            val maxButtonWidth=buttons.maxOf{(_,button)->(button.paint.measureText(button.text.toString())+dp(16)).toInt()}.coerceIn(dp(80),dp(200))
            var totalWidth=0
            buttons.forEach{(_,button)->
                totalWidth+=maxButtonWidth
                row.addView(button,android.widget.LinearLayout.LayoutParams(maxButtonWidth,dp(40)).apply{if(row.childCount>0)leftMargin=dp(10)})
            }
            totalWidth+=dp(10)*(buttons.size-1)
            val available=dialogWidth-panel.paddingLeft-panel.paddingRight
            if(totalWidth>available){
                if(detail!=null){
                    val capped=detail.width-panel.paddingLeft-panel.paddingRight
                    if(capped>0&&totalWidth>capped){
                        val perButton=((capped-dp(10)*(buttons.size-1))/buttons.size).coerceAtLeast(dp(48))
                        buttons.forEachIndexed{index,(_,button)->
                            button.layoutParams=android.widget.LinearLayout.LayoutParams(perButton,dp(40)).apply{if(index>0)leftMargin=dp(10)}
                        }
                    }
                }else{
                    dialogWidth=minOf(dialogWidth+(totalWidth-available),context.resources.displayMetrics.widthPixels-dp(32))
                }
            }
            panel.addView(row,android.widget.LinearLayout.LayoutParams(-1,dp(40)))
        }
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        window.setContentView(panel)
        fun clearDefaultHighlight(view:View){if(android.os.Build.VERSION.SDK_INT>=26)view.defaultFocusHighlightEnabled=false;if(view is ViewGroup)for(i in 0 until view.childCount)clearDefaultHighlight(view.getChildAt(i))}
        clearDefaultHighlight(panel)
        if(detail!=null)dialogWidth=detail.width
        if(detail!=null&&fillDetailWith!=null){
            val widthSpec=View.MeasureSpec.makeMeasureSpec(dialogWidth,View.MeasureSpec.EXACTLY)
            panel.measure(widthSpec,View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED))
            fillDetailWith.layoutParams=fillDetailWith.layoutParams.apply{
                height=(detail.height-panel.measuredHeight).coerceAtLeast(0)
            }
        }
        window.setLayout(dialogWidth,ViewGroup.LayoutParams.WRAP_CONTENT)
        if(detail!=null){
            window.attributes=window.attributes.apply{windowAnimations=0}
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val location=IntArray(2);detail.getLocationOnScreen(location)
            panel.measure(View.MeasureSpec.makeMeasureSpec(dialogWidth,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(detail.height,View.MeasureSpec.AT_MOST))
            val origin=controlOrigin.get()?.takeIf{it.isShown&&GlassUi.activity(it.context)===GlassUi.activity(context)}
            origin?.isSelected=true
            val originPosition=IntArray(2);origin?.getLocationOnScreen(originPosition)
            val top=(if(origin!=null)originPosition[1] else location[1]).coerceIn(location[1],(location[1]+detail.height-panel.measuredHeight).coerceAtLeast(location[1]))
            window.setGravity(Gravity.TOP or Gravity.LEFT)
            window.attributes=window.attributes.apply{x=location[0];y=top}
        }else if(anchor==null){window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);window.setDimAmount(.28f)}else{
            window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            val location=IntArray(2);anchor.getLocationOnScreen(location)
            val width=window.attributes.width
            val frame=android.graphics.Rect().also{anchor.getWindowVisibleDisplayFrame(it)}
            panel.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),View.MeasureSpec.makeMeasureSpec(frame.height(),View.MeasureSpec.AT_MOST))
            val below=location[1]+anchor.height+dp(8)
            val above=location[1]-panel.measuredHeight-dp(8)
            val top=(if(below+panel.measuredHeight<=frame.bottom)below else above)
                .coerceIn(frame.top,(frame.bottom-panel.measuredHeight).coerceAtLeast(frame.top))
            window.setGravity(Gravity.TOP or Gravity.LEFT)
            window.attributes=window.attributes.apply{x=(location[0]+anchor.width-width).coerceIn(dp(16),(context.resources.displayMetrics.widthPixels-width-dp(16)).coerceAtLeast(dp(16)));y=top}
        }
        var qrToHide:View?=null
        if(detail!=null){
            val qrBox=(detail as? ViewGroup)?.let{group->(0 until group.childCount).map{group.getChildAt(it)}.firstOrNull{it.tag==QR_BOX}}
            if(qrBox!=null&&qrBox.visibility==android.view.View.VISIBLE)qrToHide=qrBox
        }
        if(list!=null)list.post{list.focusInitial()}else if(custom!=null){
            fun firstFocusable(view:android.view.View):android.view.View?{
                if(view.isFocusable&&view.visibility==android.view.View.VISIBLE)return view
                if(view is android.view.ViewGroup)for(i in 0 until view.childCount){firstFocusable(view.getChildAt(i))?.let{return it}}
                return null
            }
            (initialFocus?:firstFocusable(custom))?.requestFocusFromTouch() ?: buttons.lastOrNull()?.second?.let{it.post{it.requestFocusFromTouch()}}
        }else buttons.lastOrNull()?.second?.let{it.post{it.requestFocusFromTouch()}}
        window.attributes=window.attributes.apply{alpha=0f}
        panel.viewTreeObserver.addOnPreDrawListener(object:android.view.ViewTreeObserver.OnPreDrawListener{
            override fun onPreDraw():Boolean {
                panel.viewTreeObserver.removeOnPreDrawListener(this)
                panel.postOnAnimation{
                    if(value.isShowing){
                        window.attributes=window.attributes.apply{alpha=1f}
                        panel.postOnAnimation{if(value.isShowing)qrToHide?.takeIf{it.isAttachedToWindow}?.let{hideQrBox(it)}}
                    }
                }
                return true
            }
        })
        value.show();dialog=WeakReference(value);dialogStack.add(WeakReference(value))
        return value
    }
    fun unifiedOf(dialog:android.app.Dialog):com.tvbridge.browserui.UnifiedList?=
        (dialog as? AlertDialog)?.window?.decorView?.findViewWithTag<com.tvbridge.browserui.UnifiedList>(LIST_TAG)
    fun listOf(dialog:android.app.Dialog):android.widget.ListView?=unifiedOf(dialog)?.listView
    fun refreshListItems(dialog:android.app.Dialog,labels:List<String>){
        val unified=unifiedOf(dialog)?:return
        val selected=unified.focusedPosition
        val handler=listHandlers[unified]
        unified.setRows(labels.mapIndexed{index,label->com.tvbridge.browserui.UnifiedList.Row(label){handler?.invoke(index)}},listCaps[unified]?:Int.MAX_VALUE,initialPosition=selected.coerceIn(0,(labels.size-1).coerceAtLeast(0)))
        if(labels.isNotEmpty())unified.post{unified.focusInitial()}
    }
    fun registerDialog(value:android.app.Dialog,previousFocus:View?=null){
        dialogStack.removeAll{it.get()?.isShowing!=true}
        if(dialogStack.isEmpty()){
            dialogRootFocus=WeakReference(previousFocus?:GlassUi.activity(value.context)?.currentFocus?.takeIf{it.isShown})
            dialogRestoreEditText=false
        }
        dialog=WeakReference(value)
        dialogStack.add(WeakReference(value))
        value.setOnDismissListener{handleExternalDismiss(value)}
    }
    fun handleExternalDismiss(value:android.app.Dialog){
        unifiedOf(value)?.let{list->listHandlers.remove(list);listCaps.remove(list)}
        dialogStack.removeAll{it.get()==null||it.get()===value||it.get()?.isShowing!=true}
        if(dialogStack.isEmpty())restoreQrBox()
        if(dialog.get()===value)dialog=WeakReference(dialogStack.lastOrNull()?.get())
        if(dialogStack.isEmpty()){
            controlOrigin.get()?.isSelected=false
            val focus=dialogRootFocus.get()
            val restoreEditText=dialogRestoreEditText
            dialogRootFocus=WeakReference(null)
            dialogRestoreEditText=false
            if(focus is android.widget.EditText&&!restoreEditText){
                focus.clearFocus()
                (focus.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)?.hideSoftInputFromWindow(focus.windowToken,0)
            }else focus?.takeIf{it.isAttachedToWindow&&it.isShown}?.let{view->view.post{view.requestFocus()}}
        }
    }
    fun registerQrBox(qrBox:android.view.View){
        if(dialogStack.mapNotNull{it.get()}.any{it.isShowing})hideQrBox(qrBox)
    }
    fun dismissDialogs(owner:Activity?=null){dialogStack.mapNotNull{it.get()}.asReversed().filter{
        if(owner==null)true else {
            var context:android.content.Context=it.context
            while(context is android.content.ContextWrapper&&context !is Activity){val base=context.baseContext;if(base===context)break;context=base}
            context===owner
        }
    }.forEach{it.dismiss()}
    }
    fun isDialogShowing():Boolean=dialog.get()?.isShowing==true||dialogStack.any{it.get()?.isShowing==true}
    private fun findUnified(view:View?):com.tvbridge.browserui.UnifiedList?{
        if(view is com.tvbridge.browserui.UnifiedList)return view
        if(view is ViewGroup)for(i in 0 until view.childCount)findUnified(view.getChildAt(i))?.let{return it}
        return null
    }
    fun dispatchTap(screenX:Float,screenY:Float):Boolean{
        val value=dialogStack.asReversed().mapNotNull{it.get()}.firstOrNull{it.isShowing}?:dialog.get()?.takeIf{it.isShowing}?:return false
        val decor=value.window?.decorView?:return true
        val location=IntArray(2)
        decor.getLocationOnScreen(location)
        val x=screenX-location[0]
        val y=screenY-location[1]
        if(x<0||y<0||x>=decor.width||y>=decor.height){
            value.dismiss()
            return true
        }
        val time=android.os.SystemClock.uptimeMillis()
        for(action in intArrayOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)){
            val event=MotionEvent.obtain(time,time+if(action==MotionEvent.ACTION_UP)40 else 0,action,x,y,0)
            try{decor.dispatchTouchEvent(event)}finally{event.recycle()}
        }
        return true
    }
    fun dialogCommand(cmd:String):Boolean? {
        val value=dialog.get()?.takeIf{it.isShowing}?:return null
        if(cmd=="back"||cmd=="menu"){value.dismiss();return true}
        if(cmd=="ok"){
            val unified=findUnified(value.window?.decorView)
            var node:View?=value.currentFocus
            var insideUnified=false
            while(node!=null){if(node===unified){insideUnified=true;break};node=node.parent as? View}
            if(unified!=null&&insideUnified){unified.activate();return true}
            val focused=value.currentFocus
            if(focused!=null&&focused.performClick())return true
            return false
        }
        val code=RemoteNavigation.keyCode(cmd)
        if(code !in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT)return null
        val decor=value.window?.decorView
        val adjustingSlider=value.currentFocus is android.widget.SeekBar&&(cmd=="left"||cmd=="right")
        if(!adjustingSlider&&decor!=null&&pressKey(decor,cmd))return true
        return RemoteNavigation.press(code,send=value::dispatchKeyEvent)
    }
    fun pressKey(root:View,cmd:String):Boolean{
        if(cmd=="ok")return root.findFocus()?.performClick()==true
        val direction=when(cmd){"up"->View.FOCUS_UP;"down"->View.FOCUS_DOWN;"left"->View.FOCUS_LEFT;"right"->View.FOCUS_RIGHT;else->return false}
        val current=root.findFocus()?:return false
        var node:View?=current
        while(node!=null){
            val unified=node as? com.tvbridge.browserui.UnifiedList
            if(unified!=null){
                return unified.moveFocus(RemoteNavigation.keyCode(cmd))
            }
            node=node.parent as? View
        }
        val next=current.focusSearch(direction)?.takeIf{it!==current&&it.isShown&&it.isEnabled}?:return false
        return next.requestFocusFromTouch()==true
    }
    fun move(root:View,cmd:String):Boolean {
        if(root.findFocus()!=null)return pressKey(root,cmd)
        if(cmd=="ok")return false
        val next=root.getFocusables(View.FOCUS_FORWARD).firstOrNull{it.isShown}?:return false
        return next.requestFocusFromTouch()==true
    }
}

class SettingsSwitch(context:Context):android.widget.Switch(context){
    init{isSoundEffectsEnabled=false}
    override fun performClick():Boolean{UiSounds.click(context);return super.performClick()}
    private val ink=android.text.TextPaint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val track=android.graphics.Path()
    private val arc=android.graphics.RectF()
    private val darkTrack=HomeAppearance.dark(context)
    override fun onDraw(canvas:android.graphics.Canvas){
        val unit=NativeUi.scale(context);ink.color=currentTextColor;ink.textSize=textSize;ink.typeface=typeface
        val right=width-paddingRight.toFloat();val left=right-116*unit;val center=height/2f
        val maxTextW=(left-paddingLeft-12*unit).coerceAtLeast(0f)
        val label=android.text.TextUtils.ellipsize(text,ink,maxTextW,android.text.TextUtils.TruncateAt.END)
        canvas.drawText(label,0,label.length,paddingLeft.toFloat(),height/2f-(ink.ascent()+ink.descent())/2,ink)
        roundedRectPath(left,center-30*unit,right,center+30*unit,30*unit,track,arc)
        ink.style=android.graphics.Paint.Style.FILL
        ink.color=if(isChecked)0x9934c759.toInt()else if(darkTrack)0x55ffffff else 0x558a8a8a.toInt()
        canvas.drawPath(track,ink)
        ink.style=android.graphics.Paint.Style.STROKE;ink.strokeWidth=unit
        ink.color=if(isChecked)0x99ffffff.toInt() else 0x66ffffff.toInt()
        canvas.drawPath(track,ink)
        ink.style=android.graphics.Paint.Style.FILL
        ink.color=Color.WHITE;canvas.drawCircle(if(isChecked)right-30*unit else left+30*unit,center,24*unit,ink)
        ink.style=android.graphics.Paint.Style.STROKE;ink.strokeWidth=unit;ink.color=0x33000000
        canvas.drawCircle(if(isChecked)right-30*unit else left+30*unit,center,24*unit,ink)
        ink.style=android.graphics.Paint.Style.FILL
    }
}
