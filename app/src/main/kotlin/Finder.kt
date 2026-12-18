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
    var histogram = false
    var locking = false
    private val bins=IntArray(48)
    private var sampled=0L
    var review = false
    var focus: ((Float, Float) -> Unit)? = null
    var onPage: ((Int) -> Unit)? = null
    private var zoom = 1f
    private var dx = 0f
    private var dy = 0f
    private var downX = 0f
    private var downY = 0f
    private var swiping = false
    private var target: PointF? = null
    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom = (zoom * detector.scaleFactor).coerceIn(1f, 6f)
            move(0f, 0f)
            return true
        }
    })
    private fun move(x: Float, y: Float) {
        val w = max(0f,(area().width()*zoom-width)/2)
        val h = max(0f,(area().height()*zoom-height)/2)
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
        if (review) {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x; downY = event.y
                    swiping = zoom <= 1.001f
                }
                MotionEvent.ACTION_POINTER_DOWN -> swiping = false
                MotionEvent.ACTION_UP -> if (swiping && zoom <= 1.001f) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (abs(dx) > 60 * d && abs(dx) > abs(dy) * 1.5f) onPage?.invoke(if (dx < 0) 1 else -1)
                }
            }
            scale.onTouchEvent(event)
        }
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
        if (locking) {
            pen.color=0xffffa142.toInt()
            pen.strokeWidth=2*d
            val r=28*d
            for (i in listOf(-1,1)) for(j in listOf(-1,1)) {
                c.drawLine(cx+i*r,cy+j*r,cx+i*r*.56f,cy+j*r,pen)
                c.drawLine(cx+i*r,cy+j*r,cx+i*r,cy+j*r*.56f,pen)
            }
        }
        if (histogram) {
            val bmp=(drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
            val now=android.os.SystemClock.elapsedRealtime()
            if (bmp!=null && bmp.config!=Bitmap.Config.HARDWARE && now-sampled>250) {
                sampled=now
                bins.fill(0)
                for (x in 0 until bmp.width step 10) for (y in 0 until bmp.height step 10) {
                    val rgb=bmp.getPixel(x,y)
                    val l=(Color.red(rgb)*54+Color.green(rgb)*183+Color.blue(rgb)*19) shr 8
                    bins[l*bins.size/256]++
                }
            }
            val peak=bins.maxOrNull()?.coerceAtLeast(1) ?: 1
            val bottom=b.bottom-9*d
            val left=b.left+10*d
            pen.style=Paint.Style.FILL
            pen.color=0x99000000.toInt()
            c.drawRect(left-3*d,bottom-39*d,left+99*d,bottom+3*d,pen)
            pen.color=0xddffffff.toInt()
            bins.forEachIndexed { i,n -> c.drawRect(left+i*2*d,bottom-36*d*n/peak,left+(i+1)*2*d,bottom,pen) }
            pen.style=Paint.Style.STROKE
        }
        target?.let {
            pen.color = 0xffff8545.toInt()
            pen.strokeWidth = 2*d
            c.drawRect(it.x-22*d,it.y-22*d,it.x+22*d,it.y+22*d,pen)
        }
    }
}
