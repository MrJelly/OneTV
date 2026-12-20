package com.tvbridge.app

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
                text=message;gravity=Gravity.CENTER;maxLines=3;setTextColor(if(inBrowser)Color.WHITE else GlassUi.ink(activity));NativeUi.textSize(this,30f)
                setPadding((24*unit).toInt(),(16*unit).toInt(),(24*unit).toInt(),(16*unit).toInt())
                background=if(inBrowser)GlassUi.surface(this,22f,video=true,dark=true,dense=true) else GlassUi.surface(this,22f,dense=true);isFocusable=false;isClickable=false
                accessibilityLiveRegion=View.ACCESSIBILITY_LIVE_REGION_POLITE
                alpha=0f;translationY=-24*unit
            }
            root.addView(label,android.widget.FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply{topMargin=(28*unit).toInt();leftMargin=(32*unit).toInt();rightMargin=(32*unit).toInt()})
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
        val width=(paint.measureText(value)+56*unit).toInt();val height=(32*unit).toInt()
        val arrow=AppIcons.Vector("chevron-right"){view.currentTextColor}
        return object:Drawable(){
            override fun draw(canvas:android.graphics.Canvas){
                paint.color=if(ink)view.currentTextColor else GlassUi.muted(view.context);canvas.drawText(value,bounds.left.toFloat(),bounds.centerY()-(paint.ascent()+paint.descent())/2,paint)
                arrow.setBounds(bounds.right-(32*unit).toInt(),bounds.centerY()-(16*unit).toInt(),bounds.right,bounds.centerY()+(16*unit).toInt());arrow.draw(canvas)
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
    fun textSize(view:android.widget.TextView,pixels:Float){view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,pixels.coerceAtLeast(BODY_TEXT_SIZE)*scale(view.context))}
    private var dialog=WeakReference<android.app.Dialog>(null)
    private val dialogStack=mutableListOf<WeakReference<android.app.Dialog>>()
    private var hiddenQrBox:WeakReference<android.view.View>?=null
    private fun hideQrBox(qrBox:android.view.View){qrBox.visibility=android.view.View.GONE;hiddenQrBox=WeakReference(qrBox)}
    private fun restoreQrBox(){hiddenQrBox?.get()?.let{it.visibility=android.view.View.VISIBLE};hiddenQrBox=null}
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
        button.background=GlassUi.surface(button,18f,null,video=video,dark=dark,faint=true,scene=!video&&detail==null,nested=false)
        button.setTextColor(GlassUi.colors(context,dark?:HomeAppearance.dark(context)))
        button.setTypeface(null,android.graphics.Typeface.NORMAL)
    }
    fun show(builder:AlertDialog.Builder,tallList:Boolean=false,compact:Boolean=false,widthDp:Int?=null,anchor:View?=null,maxListHeightDp:Int?=null,initialFocus:View?=null,listIcons:List<String> = emptyList(),fillDetailWith:View?=null,browserStyle:Boolean=false,listItems:List<String>?=null,listAdapter:android.widget.ListAdapter?=null,onListItem:((Int)->Unit)?=null):AlertDialog {
        val video=browserStyle||GlassUi.video(builder.context)
        val dark=if(browserStyle)true else null
        val detailEarly=GlassUi.activity(builder.context)?.window?.decorView?.findViewWithTag<View>(CONTROL_DETAIL)?.takeIf{it.isShown&&it.width>0&&it.height>0}
        val regionFrost=if(video)null else detailEarly?.let{GlassUi.detailFrost(it)}
        if(!video&&regionFrost==null&&detailEarly!=null)GlassUi.prepareDetailRegion(detailEarly,null)
        if(!video&&regionFrost==null&&detailEarly==null){
            val qrBox=GlassUi.activity(builder.context)?.window?.decorView?.findViewWithTag<View>(CONTROL_DETAIL)?.let{it as? ViewGroup}?.let{group->(0 until group.childCount).map{group.getChildAt(it)}.firstOrNull{it.tag==QR_BOX}}
            val qrWasVisible=qrBox!=null&&qrBox.visibility==View.VISIBLE
            if(qrWasVisible)qrBox!!.visibility=View.GONE
            try{GlassUi.invalidateScene();GlassUi.prepareScene(builder.context)}finally{if(qrWasVisible)qrBox!!.visibility=View.VISIBLE}
        }
        val value=builder.create()
        dialogStack.removeAll{it.get()?.isShowing!=true}
        if(dialogStack.isEmpty()){
            dialogRootFocus=WeakReference(GlassUi.activity(builder.context)?.currentFocus?.takeIf{it.isShown})
        }
        value.setOnDismissListener{handleExternalDismiss(value)}
        if(android.os.Build.VERSION.SDK_INT>=21)value.create()else {
            value.window?.let{it.attributes=it.attributes.apply{alpha=0f;windowAnimations=0}}
            value.show()
        }
        GlassUi.activity(value.context)?.let{activity->UiSounds.observe(activity,value.window!!.decorView);value.setOnKeyListener{_,_,event->UiSounds.key(activity,event);false}}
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
        val ownList=listItems!=null||listAdapter!=null
        val list=if(ownList)android.widget.ListView(context).apply{tag=LIST_TAG} else value.listView
        val detail=GlassUi.activity(context)?.window?.decorView?.findViewWithTag<View>(CONTROL_DETAIL)?.takeIf{it.isShown&&it.width>0&&it.height>0}
        var dialogWidth=minOf(dp(widthDp?:if(compact)300 else if(custom!=null)430 else if(list!=null)380 else 340),detail?.width?:(context.resources.displayMetrics.widthPixels*.76f).toInt())
        val buttons=listOf(AlertDialog.BUTTON_NEGATIVE,AlertDialog.BUTTON_NEUTRAL,AlertDialog.BUTTON_POSITIVE).mapNotNull{which->value.getButton(which)?.takeIf{it.visibility==View.VISIBLE}?.let{which to it}}
        val panel=android.widget.LinearLayout(context).apply{orientation=android.widget.LinearLayout.VERTICAL;setPadding(dp(16),dp(14),dp(16),dp(14));background=if(detail!=null&&!video)GlassUi.dockGlass(this,28f)else GlassUi.surface(this,28f,video=video,dark=dark,dense=true,scene=!video)}
        if(compact)panel.setPadding(dp(12),dp(8),dp(12),dp(8))
        if(title!=null&&title.text.isNotBlank()){
            detach(title);textSize(title,34f);title.setTextColor(GlassUi.colors(context,dark?:HomeAppearance.dark(context)).defaultColor);title.setTypeface(null,android.graphics.Typeface.BOLD);title.setPadding(0,0,0,0)
            panel.addView(title,android.widget.LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=dp(12)})
        }
        if(message!=null&&message.text.isNotBlank()){
            detach(message);textSize(message,30f);message.setTextColor(GlassUi.colors(context,dark?:HomeAppearance.dark(context)).defaultColor);message.setLineSpacing(dp(5).toFloat(),1f);message.setPadding(0,0,0,0)
            val scroll=android.widget.ScrollView(context).apply{isFillViewport=false;addView(message)}
            panel.addView(scroll,android.widget.LinearLayout.LayoutParams(-1,if(message.text.length>160)dp(150)else -2).apply{bottomMargin=dp(12)})
        }
        if(custom!=null){detach(custom);custom.setPadding(0,0,0,0);panel.addView(custom,android.widget.LinearLayout.LayoutParams(-1,-2).apply{bottomMargin=if(compact||buttons.isEmpty())0 else dp(12)})}
        if(list!=null){
            if(!ownList)detach(list);list.isSoundEffectsEnabled=false;list.divider=null;list.dividerHeight=dp(6);list.isVerticalScrollBarEnabled=false;list.setPadding(0,0,0,0)
            list.selector=android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            val original=if(ownList)listAdapter?:android.widget.ArrayAdapter(context,android.R.layout.simple_list_item_1,listItems.orEmpty()) else list.adapter
            val checked=if(original==null)emptyList() else (0 until original.count).filter{list.isItemChecked(it)}
            if(original!=null)list.adapter=object:android.widget.BaseAdapter(){
                override fun getCount()=original.count
                override fun getItem(position:Int)=original.getItem(position)
                override fun getItemId(position:Int)=original.getItemId(position)
                override fun getView(position:Int,convert:View?,parent:ViewGroup):View=original.getView(position,convert,parent).also{row->
                    row.layoutParams=android.widget.AbsListView.LayoutParams(-1,dp(44))
                    if(row is android.widget.TextView){row.setTextColor(GlassUi.colors(context,dark?:HomeAppearance.dark(context)));textSize(row,30f);row.gravity=android.view.Gravity.CENTER_VERTICAL;row.setPadding(dp(16),0,dp(16),0);row.minimumHeight=dp(38)
                        if(row.background==null)row.background=GlassUi.settingsRow(row,video=video,dark=dark,heightPx=dp(44))
                        val selPos=(parent as? android.widget.AbsListView)?.selectedItemPosition?:-1
                        row.isSelected=list.hasFocus()&&selPos==position
                        listIcons.getOrNull(position)?.let{key->
                            val size=dp(18)
                            val icon=AppIcons.Vector(key){row.currentTextColor}.apply{setBounds(0,0,size,size)}
                            row.setCompoundDrawablesRelative(icon,null,null,null)
                            row.compoundDrawablePadding=dp(12)
                        }
                    }
                }
            }
            fun syncListSelection(position:Int=list.selectedItemPosition){
                val active=list.hasFocus()
                for(i in 0 until list.childCount){
                    list.getChildAt(i).isSelected=active&&(list.firstVisiblePosition+i==position)
                }
            }
            list.setOnFocusChangeListener{_,_->syncListSelection()}
            list.onItemSelectedListener=object:android.widget.AdapterView.OnItemSelectedListener{
                override fun onNothingSelected(parent:android.widget.AdapterView<*>?){syncListSelection(-1)}
                override fun onItemSelected(parent:android.widget.AdapterView<*>?,view:View?,position:Int,id:Long){syncListSelection(position)}
            }
            if(ownList)list.setOnItemClickListener{_,_,position,_ -> value.dismiss();onListItem?.invoke(position)}
            checked.forEach{list.setItemChecked(it,true)}
            panel.addView(list,android.widget.LinearLayout.LayoutParams(-1,if(maxListHeightDp!=null)dp(maxListHeightDp)else if(tallList)minOf(dp(320),(context.resources.displayMetrics.heightPixels*.60f).toInt())else dp((((original?.count?:0)*44+6*((original?.count?:0)-1).coerceAtLeast(0))).coerceIn(44,300))).apply{bottomMargin=dp(12)})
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
        if(list!=null)list.requestFocus()else if(custom!=null){
            fun firstFocusable(view:android.view.View):android.view.View?{
                if(view.isFocusable&&view.visibility==android.view.View.VISIBLE)return view
                if(view is android.view.ViewGroup)for(i in 0 until view.childCount){firstFocusable(view.getChildAt(i))?.let{return it}}
                return null
            }
            (initialFocus?:firstFocusable(custom))?.requestFocusFromTouch() ?: buttons.lastOrNull()?.second?.requestFocus()
        }else buttons.lastOrNull()?.second?.requestFocus()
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
    fun listOf(dialog:android.app.Dialog):android.widget.ListView?=
        (dialog as? AlertDialog)?.window?.decorView?.findViewWithTag<android.widget.ListView>(LIST_TAG)?:(dialog as? AlertDialog)?.listView
    fun registerDialog(value:android.app.Dialog,previousFocus:View?=null){
        dialogStack.removeAll{it.get()?.isShowing!=true}
        if(dialogStack.isEmpty()){
            dialogRootFocus=WeakReference(previousFocus?:GlassUi.activity(value.context)?.currentFocus?.takeIf{it.isShown})
        }
        dialog=WeakReference(value)
        dialogStack.add(WeakReference(value))
        value.setOnDismissListener{handleExternalDismiss(value)}
    }
    fun handleExternalDismiss(value:android.app.Dialog){
        dialogStack.removeAll{it.get()==null||it.get()===value||it.get()?.isShowing!=true}
        if(dialogStack.isEmpty())restoreQrBox()
        if(dialog.get()===value)dialog=WeakReference(dialogStack.lastOrNull()?.get())
        if(dialogStack.isEmpty()){
            controlOrigin.get()?.isSelected=false
            val focus=dialogRootFocus.get()
            dialogRootFocus=WeakReference(null)
            focus?.takeIf{it.isAttachedToWindow&&it.isShown}?.let{view->view.post{view.requestFocus()}}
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
    fun dialogCommand(cmd:String):Boolean? {
        val value=dialog.get()?.takeIf{it.isShowing}?:return null
        if(cmd=="back"){value.dismiss();return true}
        if(cmd=="ok"){
            val alert=value as? AlertDialog
            val list=alert?.let{listOf(it)}
            if(list!=null&&list.hasFocus())return list.selectedItemPosition>=0&&list.performItemClick(list.selectedView,list.selectedItemPosition,list.selectedItemId)
            val focused=value.currentFocus
            if(focused!=null&&focused.performClick())return true
            return false
        }
        val code=when(cmd){"up"->19;"down"->20;"left"->21;"right"->22;"ok"->23;else->return null}
        val decor=value.window?.decorView
        val adjustingSlider=value.currentFocus is android.widget.SeekBar&&(cmd=="left"||cmd=="right")
        if(!adjustingSlider&&decor!=null&&pressKey(decor,cmd))return true
        value.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,code));value.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP,code));return true
    }
    fun pressKey(root:View,cmd:String):Boolean{
        if(cmd=="ok")return root.findFocus()?.performClick()==true
        val direction=when(cmd){"up"->View.FOCUS_UP;"down"->View.FOCUS_DOWN;"left"->View.FOCUS_LEFT;"right"->View.FOCUS_RIGHT;else->return false}
        val current=root.findFocus()?:return false
        var node:View?=current
        while(node!=null){
            val list=node as? android.widget.ListView
            if(list!=null){
                if(cmd!="up"&&cmd!="down")return false
                val count=list.adapter?.count?:0
                if(count<=0)return false
                if(!list.hasFocus())list.requestFocusFromTouch()
                val selected=list.selectedItemPosition
                if(cmd=="up"&&selected==0)return false
                if(cmd=="down"&&selected>=count-1)return false
                val next=when(cmd){"up"->if(selected<0)count-1 else selected-1;else->if(selected<0)0 else selected+1}
                list.setSelection(next)
                return true
            }
            node=node.parent as? View
        }
        val next=current.focusSearch(direction)?:return false
        return next.requestFocusFromTouch()==true
    }
    fun move(root:View,cmd:String):Boolean {
        if(pressKey(root,cmd))return true
        val next=root.getFocusables(View.FOCUS_FORWARD).firstOrNull{it.isShown}?:return false
        return next.requestFocusFromTouch()==true
    }
}

class SettingsSwitch(context:Context):android.widget.Switch(context){
    init{isSoundEffectsEnabled=false}
    override fun performClick():Boolean{UiSounds.click(context);return super.performClick()}
    private val ink=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas:android.graphics.Canvas){
        val unit=NativeUi.scale(context);ink.color=currentTextColor;ink.textSize=textSize;ink.typeface=typeface
        canvas.drawText(text.toString(),paddingLeft.toFloat(),height/2f-(ink.ascent()+ink.descent())/2,ink)
        val right=width-paddingRight.toFloat();val left=right-116*unit;val center=height/2f
        val track=android.graphics.RectF(left,center-30*unit,right,center+30*unit)
        ink.style=android.graphics.Paint.Style.FILL
        ink.color=if(isChecked)0x9934c759.toInt()else if(HomeAppearance.dark(context))0x55ffffff else 0x558a8a8a.toInt()
        canvas.drawRoundRect(track,30*unit,30*unit,ink)
        ink.style=android.graphics.Paint.Style.STROKE;ink.strokeWidth=unit
        ink.color=if(isChecked)0x99ffffff.toInt() else 0x66ffffff.toInt()
        canvas.drawRoundRect(track,30*unit,30*unit,ink)
        ink.style=android.graphics.Paint.Style.FILL
        ink.color=Color.WHITE;canvas.drawCircle(if(isChecked)right-30*unit else left+30*unit,center,24*unit,ink)
        ink.style=android.graphics.Paint.Style.STROKE;ink.strokeWidth=unit;ink.color=0x33000000
        canvas.drawCircle(if(isChecked)right-30*unit else left+30*unit,center,24*unit,ink)
        ink.style=android.graphics.Paint.Style.FILL
    }
}
