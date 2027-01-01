package com.tvbridge.browserui

import android.graphics.Path
import android.graphics.RectF

internal fun roundedRectPath(l:Float,t:Float,r:Float,b:Float,radius:Float,p:Path=Path(),arc:RectF=RectF()):Path{
    val rr=minOf(radius,(r-l)/2f,(b-t)/2f).coerceAtLeast(0f)
    p.reset()
    p.moveTo(l+rr,t)
    p.lineTo(r-rr,t)
    arc.set(r-2*rr,t,r,t+2*rr);p.arcTo(arc,-90f,90f)
    p.lineTo(r,b-rr)
    arc.set(r-2*rr,b-2*rr,r,b);p.arcTo(arc,0f,90f)
    p.lineTo(l+rr,b)
    arc.set(l,b-2*rr,l+2*rr,b);p.arcTo(arc,90f,90f)
    p.lineTo(l,t+rr)
    arc.set(l,t,l+2*rr,t+2*rr);p.arcTo(arc,180f,90f)
    p.close()
    return p
}
