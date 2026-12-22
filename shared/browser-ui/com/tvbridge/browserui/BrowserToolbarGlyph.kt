package com.tvbridge.browserui

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

internal class BrowserToolbarGlyph(private val key: String, private val tint: () -> Int) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.7f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val work = Path()
    private val arc = RectF()

    override fun getIntrinsicWidth() = 24
    override fun getIntrinsicHeight() = 24
    override fun isStateful() = true
    override fun onStateChange(state: IntArray): Boolean {
        invalidateSelf()
        return true
    }

    override fun draw(c: Canvas) {
        c.save()
        c.translate(bounds.left.toFloat(), bounds.top.toFloat())
        c.scale(bounds.width() / 24f, bounds.height() / 24f)
        paint.color = tint()
        fun line(vararg xy: Float) {
            work.reset()
            work.moveTo(xy[0], xy[1])
            for (i in 2 until xy.size step 2) work.lineTo(xy[i], xy[i + 1])
            c.drawPath(work, paint)
        }
        when (key) {
            "star"->{work.reset();for(i in 0..9){val angle=Math.toRadians((i*36-90).toDouble());val radius=if(i%2==0)9.0 else 4.3;val x=(12+radius*kotlin.math.cos(angle)).toFloat();val y=(12+radius*kotlin.math.sin(angle)).toFloat();if(i==0)work.moveTo(x,y)else work.lineTo(x,y)};work.close();c.drawPath(work,paint)}
            "history-back"->{line(10f,5f,3f,12f,10f,19f);line(3f,12f,21f,12f)}
            "history-forward"->{line(14f,5f,21f,12f,14f,19f);line(3f,12f,21f,12f)}
            "history"->{c.drawCircle(12f,12f,8.5f,paint);line(12f,7.5f,12f,12.5f,15.5f,14.5f)}
            "search"->{c.drawCircle(10.5f,10.5f,6.5f,paint);line(15.5f,15.5f,21f,21f)}
            "collapse"->line(5f,15f,12f,8f,19f,15f)
            "exit"->{line(14f,4f,21f,4f,21f,20f,14f,20f);line(3f,12f,15f,12f);line(8f,7f,3f,12f,8f,17f)}
            "refresh"->{arc.set(4f, 4f, 20f, 20f);c.drawArc(arc,45f,275f,false,paint);line(20f,4f,20f,10f,14f,10f)}
            "plus"->{line(12f,5f,12f,19f);line(5f,12f,19f,12f)}
            "minus"->line(5f,12f,19f,12f)
            "home"->{line(3f,11f,12f,3f,21f,11f);line(5f,10f,5f,21f,19f,21f,19f,10f);line(10f,21f,10f,15f,14f,15f,14f,21f)}
            "list"->{for(y in 6..18 step 6){val yf=y.toFloat();line(9f,yf,21f,yf);c.drawCircle(4f,yf,.7f,paint)}}
            "play"->line(8f,5f,19f,12f,8f,19f,8f,5f)
            "check"->line(5f,12f,10f,17f,20f,7f)
            "layers"->{line(3f,7f,12f,2f,21f,7f,12f,12f,3f,7f);line(3f,12f,12f,17f,21f,12f);line(3f,17f,12f,22f,21f,17f)}
            "trash"->{line(4f,7f,20f,7f);line(9f,7f,9f,4f,15f,4f,15f,7f);line(6f,8f,7f,20f,17f,20f,18f,8f);line(10f,11f,10.5f,17f);line(14f,11f,13.5f,17f)}
        }
        c.restore()
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}
