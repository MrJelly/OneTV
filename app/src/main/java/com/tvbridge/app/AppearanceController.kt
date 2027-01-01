package com.tvbridge.app

import com.tvbridge.browserui.roundedRectPath

import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.net.Uri
import android.view.*
import android.widget.*
import java.io.File

class AppearanceController(private val activity:Activity,private val changed:(keepDialog:Boolean)->Unit){
    private var importing=false
    private var wallpaperDialog:AlertDialog?=null
    private var wallpaperRefresh:(()->Unit)?=null
    private var uploadDialog:AlertDialog?=null
    private var wallpaperDraft:WallpaperDraft?=null
    private fun dp(value:Int)=(value*2*NativeUi.scale(activity)).toInt()
    fun homeColumns() {
        val wheel = HomeColumnWheel(activity, HomeAppearance.homeColumns(activity))
        val row = FrameLayout(activity).apply {
            addView(wheel, FrameLayout.LayoutParams(-1, dp(64)))
        }
        val dialog = NativeUi.show(
            AlertDialog.Builder(activity).setTitle("每行应用数").setView(row),
            widthDp = 360, initialFocus = wheel
        )
        if (android.os.Build.VERSION.SDK_INT >= 31 && runCatching { activity.windowManager.isCrossWindowBlurEnabled }.getOrDefault(false)) {
            dialog.window?.apply {
                addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                setBackgroundBlurRadius(dp(18))
            }
        }
        wheel.setOnClickListener {
            if (dialog.isShowing) {
                val value = wheel.columns
                dialog.dismiss()
                if (HomeAppearance.homeColumns(activity) != value) {
                    HomeAppearance.setHomeColumns(activity, value)
                    changed(true)
                }
            }
        }
    }

    private fun message(text:String)=NativeUi.notice(activity,text)
    private var openingDraft=false
    fun wallpaper(){
        if(openingDraft)return
        wallpaperDialog?.dismiss()
        openingDraft=true
        AppThreads.onPersist{
            val draft=WallpaperDraft.create(activity)
            activity.runOnUiThread{
                openingDraft=false
                if(activity.isFinishing||activity.isDestroyed||activity is MainActivity&&!activity.visible){
                    draft?.dispose()
                }else if(draft==null){
                    message("无法创建背景缓存，请检查存储空间后重试")
                }else showWallpaper(draft)
            }
        }
    }

    private fun showWallpaper(draft:WallpaperDraft){
        wallpaperDraft=draft
        val row=LinearLayout(activity).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER}
        var dialog:AlertDialog?=null
        val tiles=mutableMapOf<String,View>()
        val previews=mutableMapOf<String,FrameLayout>()
        fun confirm(mode:String=draft.selection){
            if(draft.busy){message("正在处理图片，请稍候");return}
            if(!draft.available(mode))return
            draft.selection=mode;draft.busy=true
            AppThreads.onIo(onRejected={draft.busy=false;message("任务繁忙，请稍后重试")}){val error=try{draft.commit();null}catch(e:Throwable){e.message?:"壁纸切换失败"}
                activity.runOnUiThread{
                    draft.busy=false
                    if(error==null){
                        val wasDismissed=draft.dismissed
                        if(wasDismissed)draft.dispose()else dialog?.dismiss()
                        if(!activity.isFinishing&&!activity.isDestroyed)changed(wasDismissed)
                    }else if(draft.dismissed)draft.dispose()else message(error)
                }
            }
        }
        fun refreshTiles(){
            val gen=System.nanoTime()
            for((mode,tile) in tiles){
                tile.isSelected=mode==draft.selection
                tile.isEnabled=draft.available(mode);tile.isFocusable=tile.isEnabled
                val preview=previews.getValue(mode)
                preview.tag=gen
                AppThreads.onIo{
                    val bitmap=runCatching{draft.thumbnail(mode)}.getOrNull()
                    activity.runOnUiThread{
                        if(draft.dismissed||activity.isFinishing||activity.isDestroyed||preview.tag!=gen){bitmap?.recycle();return@runOnUiThread}
                        preview.removeAllViews()
                        if(bitmap!=null)preview.addView(ImageView(activity).apply{scaleType=ImageView.ScaleType.CENTER_CROP;setImageBitmap(bitmap)},FrameLayout.LayoutParams(-1,-1))
                        else preview.addView(TextView(activity).apply{text="暂无";gravity=Gravity.CENTER;NativeUi.textSize(this,30f);setTextColor(GlassUi.muted(activity))},FrameLayout.LayoutParams(-1,-1))
                        preview.invalidate()
                    }
                }
            }
        }
        for(mode in listOf("gradient","bing","custom")){
            val tile=LinearLayout(activity).apply{
                orientation=LinearLayout.VERTICAL;gravity=Gravity.CENTER;id=View.generateViewId();tag=mode
                setOnClickListener{confirm(mode)}
            }
            tiles[mode]=tile
            tile.setOnFocusChangeListener{_,_->previews[mode]?.invalidate()}
            val preview=object:FrameLayout(activity){
                private val shape=android.graphics.Path()
                private val arc=android.graphics.RectF()
                private val edge=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                override fun dispatchDraw(canvas:android.graphics.Canvas){
                    val corner=24*NativeUi.scale(activity)
                    roundedRectPath(0f,0f,width.toFloat(),height.toFloat(),corner,shape,arc)
                    val save=canvas.save();canvas.clipPath(shape);super.dispatchDraw(canvas);canvas.restoreToCount(save)
                    edge.style=android.graphics.Paint.Style.STROKE;edge.strokeWidth=(if(tile.hasFocus())2.2f else if(tile.isSelected)2f else 1f)*NativeUi.scale(activity);edge.color=if(tile.hasFocus())0xf0ffffff.toInt() else if(tile.isSelected)0xff81c4d6.toInt() else 0x55ffffff
                    val inset=edge.strokeWidth/2
                    canvas.drawPath(roundedRectPath(inset,inset,width-inset,height-inset,corner,shape,arc),edge)
                }
            }.apply{background=GlassUi.surface(this,24f)}
            previews[mode]=preview
            tile.addView(preview,LinearLayout.LayoutParams(-1,dp(88)))
            NativeUi.touchClicks(tile);row.addView(tile,LinearLayout.LayoutParams(0,dp(88),1f).apply{if(row.childCount>0)leftMargin=dp(8)})
        }
        refreshTiles()
        val buttons=LinearLayout(activity).apply{orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER}
        val wallpaperButtonWidth=listOf("确认","刷新壁纸","上传图片").maxOf{Button(activity).apply{NativeUi.textSize(this,30f)}.paint.measureText(it)+dp(16)}.toInt().coerceIn(dp(80),dp(200))
        fun makeButton(text:String,action:()->Unit){
            val button=Button(activity).apply{setText(text);NativeUi.textSize(this,30f);setTextColor(GlassUi.colors(activity));isAllCaps=false;maxLines=1;minWidth=0;minimumWidth=0;minHeight=0;minimumHeight=0;if(android.os.Build.VERSION.SDK_INT>=21){backgroundTintList=null;stateListAnimator=null;elevation=0f};setPadding(dp(8),0,dp(8),0);background=GlassUi.surface(this,18f);setOnClickListener{if(draft.busy)message("正在处理图片，请稍候")else action()};NativeUi.touchClicks(this)}
            buttons.addView(button,LinearLayout.LayoutParams(wallpaperButtonWidth,dp(40)).apply{if(buttons.childCount>0)leftMargin=dp(10)})
        }
        makeButton("确认"){confirm()}
        makeButton("刷新壁纸"){
            draft.busy=true
            AppThreads.onIo(onRejected={draft.busy=false;message("任务繁忙，请稍后重试")}){val error=draft.refresh();activity.runOnUiThread{draft.busy=false;if(!draft.dismissed){if(error==null){draft.selection="bing";refreshTiles()}else message(error)}else draft.dispose()}}
        }
        makeButton("上传图片"){received()}
        val body=LinearLayout(activity).apply{orientation=LinearLayout.VERTICAL;addView(row);addView(buttons,LinearLayout.LayoutParams(-1,-2).apply{topMargin=dp(10)})}
        dialog=NativeUi.show(AlertDialog.Builder(activity).setTitle("桌面背景").setView(body))
        wallpaperDialog=dialog;wallpaperRefresh={refreshTiles()};NativeUi.registerBackgroundDialog(dialog)
        val shownDialog=dialog
        dialog.setOnDismissListener{
            NativeUi.handleExternalDismiss(shownDialog);draft.dismissed=true
            if(wallpaperDraft===draft){wallpaperDraft=null;wallpaperDialog=null;wallpaperRefresh=null}
            uploadDialog?.dismiss();uploadDialog=null
            if(!draft.busy)draft.dispose()
        }
        tiles.values.firstOrNull{it.isSelected&&it.isEnabled}?.requestFocusFromTouch()
    }
    private fun received(){
        val files=File(activity.filesDir,"received").listFiles()?.filter{it.isFile&&it.extension.lowercase() in listOf("jpg","jpeg","png","webp","bmp","gif")}?.sortedByDescending{it.lastModified()}.orEmpty()
        if(files.isEmpty()){

            message("暂无可上传的图片，请在设置页手机连接扫码上传");return}
        uploadDialog=NativeUi.show(AlertDialog.Builder(activity).setTitle("选择背景")
            .setNegativeButton("取消",null),listIcons=List(files.size){"folder"},listItems=files.map{it.name},onListItem={which->importWallpaper(Uri.fromFile(files[which]))})
        uploadDialog?.let{NativeUi.registerBackgroundDialog(it)}
    }
    private fun importWallpaper(uri:Uri){
        val draft=wallpaperDraft?:return
        if(importing||draft.busy)return
        importing=true;draft.busy=true
        AppThreads.onIo(onRejected={importing=false;draft.busy=false;message("任务繁忙，请稍后重试")}){val error=try{activity.contentResolver.openInputStream(uri)?.let{draft.importImage(it)}?:error("无法读取图片");null}catch(_:OutOfMemoryError){"图片尺寸过大"}catch(e:Throwable){e.message?:"图片导入失败"}
            activity.runOnUiThread{
                importing=false;draft.busy=false
                if(draft.dismissed){draft.dispose();return@runOnUiThread}
                if(!activity.isFinishing&&!activity.isDestroyed){if(error==null){
                    uploadDialog?.dismiss();uploadDialog=null
                    draft.selection="custom";wallpaperRefresh?.invoke();message("图片已就绪，点击确认应用")
                }else message(error)}
            }
        }
    }
}

private class HomeColumnWheel(context: Context, current: Int) : SeekBar(context) {
    private companion object {
        val BALL_COLORS = intArrayOf(0xffffffff.toInt(),0xffeee7f1.toInt(),0xffd8d8e6.toInt())
        val BALL_STOPS = floatArrayOf(0f,.33f,1f)
    }
    private val values = HomeAppearance.columnRange
    private val centerValue = (values.first + values.last) / 2
    private val offset = if (Build.VERSION.SDK_INT >= 26) 0 else values.first
    private val scale = NativeUi.scale(context)
    private val dark = HomeAppearance.dark(context)
    private val activeColor = if (dark) 0xffffffff.toInt() else 0xff292929.toInt()
    private val labelColor = if (dark) 0xfff5f5f5.toInt() else 0xff404040.toInt()
    private val highlightFill = if (dark) 0x2effffff else 0x33000000
    private val highlightPath = android.graphics.Path()
    private val highlightArc = android.graphics.RectF()
    private val valueLabels = values.map { it.toString() }
    private var ballShader: android.graphics.RadialGradient? = null
    private var gleamShader: android.graphics.RadialGradient? = null
    private var badgeShader: android.graphics.LinearGradient? = null
    private var shaderX = Float.NaN
    private var shaderY = Float.NaN
    private var shaderLabelY = Float.NaN
    private var downX = 0f
    private var dragAnchorX = 0f
    private var dragging = false
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        textAlign = Paint.Align.CENTER
        textSize = NativeUi.BODY_TEXT_SIZE * scale
    }
    val columns: Int get() = progress + offset

    init {
        max = values.last - offset
        if (Build.VERSION.SDK_INT >= 26) min = values.first
        progress = current - offset
        keyProgressIncrement = 1
        layoutDirection = View.LAYOUT_DIRECTION_LTR
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        background = null
        contentDescription = "每行 $current 个应用"
        setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                contentDescription = "每行 $columns 个应用"
                invalidate()
            }
            override fun onStartTrackingTouch(bar: SeekBar) = Unit
            override fun onStopTrackingTouch(bar: SeekBar) = Unit
        })
    }

    private fun slot() = (width * .84f / (values.last - values.first)).coerceAtLeast(1f)

    private fun nearestValue(x: Float): Int {
        val cx = width * .5f
        val slot = slot()
        return values.minByOrNull { kotlin.math.abs(cx + (it - centerValue) * slot - x) } ?: columns
    }

    override fun onDraw(canvas: Canvas) {
        val step = slot()
        val start = width / 2f + (values.first - centerValue) * step
        val end = start + (values.last - values.first) * step
        val x = start + (columns - values.first) * step
        val y = height * .31f
        val r = 9f * scale
        pen.style = Paint.Style.FILL
        pen.color = highlightFill
        canvas.drawPath(roundedRectPath(start-r,y-r,end+r,y+r,r,highlightPath,highlightArc),pen)
        pen.color = 0x55ffffff
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = scale
        canvas.drawPath(roundedRectPath(start-r,y-r,end+r,y+r,r,highlightPath,highlightArc),pen)
        pen.style = Paint.Style.FILL
        pen.alpha = 255
        pen.color = 0x66f5f1e8.toInt()
        canvas.drawPath(roundedRectPath(start-r,y-r,x+r,y+r,r,highlightPath,highlightArc),pen)
        val ball = 22f * scale
        val gleamX = x - ball * .25f
        val gleamY = y - ball * .38f
        val gleamRadius = ball * .38f
        val labelY = height * .76f
        val badge = 21f * scale
        if (shaderX != x || shaderY != y || shaderLabelY != labelY) {
            shaderX = x
            shaderY = y
            shaderLabelY = labelY
            ballShader = android.graphics.RadialGradient(x-ball*.28f,y-ball*.44f,ball*1.55f,
                BALL_COLORS,
                BALL_STOPS,android.graphics.Shader.TileMode.CLAMP)
            gleamShader = android.graphics.RadialGradient(gleamX, gleamY, gleamRadius,
                0xffffffff.toInt(), 0x00ffffff, android.graphics.Shader.TileMode.CLAMP)
            badgeShader = android.graphics.LinearGradient(x,labelY-badge,x,labelY+badge,
                0x66ffffff,highlightFill,android.graphics.Shader.TileMode.CLAMP)
        }
        pen.color = 0xffffffff.toInt()
        pen.shader = ballShader
        canvas.drawCircle(x,y,ball,pen)
        pen.shader = gleamShader
        canvas.drawCircle(gleamX, gleamY, gleamRadius, pen)
        pen.shader = null
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = 2f * scale
        pen.color = 0xffffffff.toInt()
        canvas.drawCircle(x,y,ball-scale,pen)
        pen.style = Paint.Style.FILL

        pen.alpha = 255
        pen.shader = badgeShader
        canvas.drawPath(roundedRectPath(x-badge,labelY-badge,x+badge,labelY+badge,r,highlightPath,highlightArc),pen)
        pen.shader = null
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = scale
        pen.color = 0x55ffffff
        canvas.drawPath(roundedRectPath(x-badge,labelY-badge,x+badge,labelY+badge,r,highlightPath,highlightArc),pen)
        pen.style = Paint.Style.FILL
        var labelIndex = 0
        for (value in values) {
            val selected = value == columns
            pen.color = if (selected) activeColor else labelColor
            pen.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            val baseline = labelY - (pen.ascent() + pen.descent()) / 2f
            canvas.drawText(valueLabels[labelIndex++],start+(value-values.first)*step,baseline,pen)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                dragAnchorX = event.x
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val slot = slot()
                val dx = event.x - dragAnchorX
                if (kotlin.math.abs(dx) >= slot / 2f) {
                    val step = if (dx > 0) 1 else -1
                    val next = (columns + step).coerceIn(values.first, values.last)
                    if (next != columns) progress = next - offset
                    dragAnchorX += step * slot
                }
                if (kotlin.math.abs(event.x - downX) >= slot / 4f) dragging = true
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                    val target = nearestValue(event.x)
                    if (target != columns) progress = target - offset
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
