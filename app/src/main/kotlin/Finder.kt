package io.howardtechworks.rx10

import android.content.Context
import android.graphics.*
import android.view.*
import android.widget.ImageView
import kotlin.math.*

class Finder(context: Context) : ImageView(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
    private val d = resources.displayMetrics.density
    var grid = false
    var review = false
    var focus: ((Float, Float) -> Unit)? = null
    private var zoom = 1f
    private var dx = 0f
    private var dy = 0f
    private var target: PointF? = null
    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom = (zoom * detector.scaleFactor).coerceIn(1f, 6f)
            move(0f, 0f)
            return true
        }
    })
    private fun move(x: Float, y: Float) {
        val w = width * (zoom - 1) / 2
        val h = height * (zoom - 1) / 2
        dx = (dx + x).coerceIn(-w, w)
        dy = (dy + y).coerceIn(-h, h)
        invalidate()
    }
    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (review) {
                zoom = if (zoom > 1) 1f else 2.5f
                dx = 0f
                dy = 0f
                move((width/2 - e.x)*zoom, (height/2 - e.y)*zoom)
            }
            return true
        }
        override fun onScroll(e: MotionEvent?, now: MotionEvent, x: Float, y: Float): Boolean {
            if (review && !scale.isInProgress) move(-x,-y)
            return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val box = area()
            if (!review && box.contains(e.x,e.y) && focus != null) {
                target = PointF(e.x,e.y)
                invalidate()
                postDelayed({ target = null; invalidate() }, 900)
                focus?.invoke(100*(e.x-box.left)/box.width(),100*(e.y-box.top)/box.height())
            }
            return true
        }
    })
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (review) scale.onTouchEvent(event)
        taps.onTouchEvent(event)
        return true
    }
    private fun area(): RectF {
        val box = RectF(drawable?.bounds ?: Rect())
        imageMatrix.mapRect(box)
        return box
    }
    override fun onDraw(c: Canvas) {
        val cx = width/2f
        val cy = height/2f
        if (drawable == null) {
            // A machined lens barrel while waiting for the first frame.
            val r = min(cx,cy)*0.78f
            if (r <= 0) return
            pen.shader = RadialGradient(cx,cy,r,intArrayOf(0xff193740.toInt(),0xff0b101a.toInt(),0xff253440.toInt(),0xff0b0e14.toInt()),floatArrayOf(0f,.54f,.77f,1f),Shader.TileMode.CLAMP)
            pen.style = Paint.Style.FILL
            c.drawCircle(cx,cy,r,pen)
            pen.shader = null
            pen.style = Paint.Style.STROKE
            pen.strokeWidth = d
            repeat(120) {
                pen.color = if (it in 7..23) 0xffff8040.toInt() else 0xff3b444d.toInt()
                c.drawLine(cx,cy-r,cx,cy-r*(if (it%5==0) .91f else .96f),pen)
                c.rotate(3f,cx,cy)
            }
            pen.color = 0x885d8292.toInt()
            c.drawCircle(cx,cy,.55f*r,pen)
            repeat(7) {
                c.drawLine(cx,cy-.55f*r,cx+.27f*r,cy+.06f*r,pen)
                c.rotate(360f/7,cx,cy)
            }
            return
        }
        c.save()
        c.translate(dx,dy)
        c.scale(zoom,zoom,cx,cy)
        super.onDraw(c)
        c.restore()
        if (review) return
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = d
        pen.color = 0x70ffffff
        val b = area()
        if (grid) for (i in 1..2) {
            val x = b.left+b.width()*i/3
            val y = b.top+b.height()*i/3
            c.drawLine(x,b.top,x,b.bottom,pen)
            c.drawLine(b.left,y,b.right,y,pen)
        }
        target?.let {
            pen.color = 0xffff8545.toInt()
            pen.strokeWidth = 2*d
            c.drawRect(it.x-22*d,it.y-22*d,it.x+22*d,it.y+22*d,pen)
        }
    }
}
