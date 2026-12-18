package io.howardtechworks.rx10

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.provider.Settings
import android.util.LruCache
import android.view.*
import android.widget.*
import java.io.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val commands = Executors.newSingleThreadExecutor()
    private val video = Executors.newSingleThreadExecutor()
    private val disk = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getPreferences(0) }
    private val version by lazy {
        runCatching { packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName }.getOrNull().orEmpty()
    }
    private val photos by lazy { Photos(applicationContext) }
    private var camera: Sony? = null
    @Volatile private var generation = 0
    @Volatile private var reviewing = false
    private var busy = false
    private var running = false
    private var retry = false
    private var status = "Camera offline"
    private var methods = emptySet<String>()
    private var action = ""
    private var zoomHold = ""
    private var zoomTween = false
    private var zoomPos = -1
    private var zoomBar: View? = null
    private var lastFailed: String? = null
    @Volatile private var remaining = 0
    private var seconds = 5
    private var reviewFile: File? = null
    private var reviewFiles: List<File> = emptyList()
    private var pageToken = 0
    private val previews = object : LruCache<File, Bitmap>(64 * 1024 * 1024) {
        override fun sizeOf(key: File, value: Bitmap) = value.byteCount
    }
    private var dimensions = ""
    private var preview: Bitmap? = null
    private var live: Bitmap? = null
    private var thumb: Bitmap? = null
    private lateinit var finder: Finder
    private lateinit var note: TextView
    private val orange = 0xffff894d.toInt()
    private val dark = 0xff0a0d11.toInt()
    private val slate = 0xff1d242c.toInt()
    private val muted = 0xffadb9c5.toInt()
    private val white = 0xfff6f8fb.toInt()
    private val fill = -1
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun panel(horizontal: Boolean = false) = LinearLayout(this).apply {
        orientation = if (horizontal) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }
    private fun LinearLayout.slot(v: View, h: Int, w: Int = fill, weight: Float = 0f, gap: Int = 0) {
        addView(v, LinearLayout.LayoutParams(if (w < 0) w else dp(w), if (h < 0) h else dp(h), weight).apply {
            setMargins(dp(gap),dp(gap),dp(gap),dp(gap))
        })
    }
    private fun label(s: String, size: Int = 14, color: Int = white) = TextView(this).apply {
        text = s
        textSize = size.toFloat()
        setTextColor(color)
        gravity = Gravity.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private fun shape(color: Int, radius: Int = 16) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
    private fun button(s: String, primary: Boolean = false, enabled: Boolean = true, click: () -> Unit) =
        label(s, 14, if (primary) dark else white).apply {
            background = shape(if (primary) orange else slate)
            isEnabled = enabled
            alpha = if (enabled) 1f else .4f
            setOnClickListener { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); click() }
        }
    private fun message(s: String) { status = s; note.text = s }
    private fun toast(s: String) = Toast.makeText(this,s,Toast.LENGTH_LONG).show()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.setDecorFitsSystemWindows(false)
        window.decorView.setBackgroundColor(dark)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(0) {
            if (reviewing) closeReview() else moveTaskToBack(true)
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
        retry = prefs.getBoolean("autoConnect", false)
        render()
        updateThumb()
    }
    override fun onStart() {
        super.onStart()
        running = true
        if (retry && camera == null && !busy) connect()
    }
    override fun onStop() {
        running = false
        remaining = 0
        if (camera != null || busy) disconnect()
        super.onStop()
    }
    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        commands.shutdown()
        disk.shutdown()
        video.shutdownNow()
        super.onDestroy()
    }
    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        render()
    }

    private var telemetry=emptyMap<String,String>()
    private var transfer="Camera JPEG"
    private var focusing=false
    private fun glyph(kind: String, title:String, active:Boolean=false, enabledNow:Boolean=true, click:()->Unit): View =
        object:View(this@MainActivity) {
            val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color=if(active) orange else white
                style=Paint.Style.STROKE
                strokeWidth=1.8f
                strokeCap=Paint.Cap.ROUND
                strokeJoin=Paint.Join.ROUND
            }
            init {
                contentDescription=title
                isEnabled=enabledNow
                alpha=if(enabledNow) 1f else .32f
                isFocusable=true
                setOnClickListener { performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY); click() }
            }
            override fun onDraw(canvas:Canvas) {
                canvas.translate(width/2f,height/2f)
                val scale=resources.displayMetrics.density
                canvas.scale(scale,scale)
                fun line(x:Int,y:Int,u:Int,v:Int)=canvas.drawLine(x.toFloat(),y.toFloat(),u.toFloat(),v.toFloat(),paint)
                when(kind) {
                    "menu" -> for(i in -1..1) {
                        val k=if(i==0) 4 else -4
                        line(-10,i*7,k-3,i*7);line(k+3,i*7,10,i*7)
                        canvas.drawCircle(k.toFloat(),i*7f,2.5f,paint)
                    }
                    "grid" -> for(i in listOf(-4,4)) { line(-10,i,10,i);line(i,-10,i,10) }
                    "timer" -> {canvas.drawCircle(0f,1f,8.5f,paint);line(-2,-11,2,-11);line(0,1,4,-4);line(7,-6,9,-8)}
                    "flash" -> {line(3,-11,-7,1);line(-7,1,0,1);line(0,1,-3,11);line(-3,11,7,-1);line(7,-1,0,-1);line(0,-1,3,-11)}
                    "hist" -> for(i in -3..3) line(i*3,8,i*3,8-listOf(3,7,13,17,8,12,4)[i+3])
                    "roll" -> {canvas.drawRoundRect(-11f,-9f,11f,9f,2f,2f,paint);line(-10,6,-3,-1);line(-3,-1,1,3);line(1,3,5,0);line(5,0,10,5);canvas.drawCircle(4f,-4f,1.4f,paint)}
                    "video" -> {paint.color=0xffff534c.toInt();paint.style=Paint.Style.FILL;canvas.drawCircle(0f,0f,10f,paint)}
                    "back" -> {line(-9,0,9,0);line(-9,0,-1,-8);line(-9,0,-1,8)}
                }
            }
        }

    private fun render() {
        if (zoomHold.isEmpty() && !zoomTween) zoomPos = -1
        val wide=resources.configuration.orientation==Configuration.ORIENTATION_LANDSCAPE
        val root=panel(wide)
        root.setBackgroundColor(Color.BLACK)
        root.setOnApplyWindowInsetsListener { v,ins ->
            val b=ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left,b.top,b.right,b.bottom)
            ins
        }
        val stage=panel()
        val controls=panel()
        val connected=camera!=null
        val idle=connected && !busy && action.isEmpty() && remaining==0
        val bar=panel(true)
        val auto=prefs.getBoolean("af",true)
        fun toggle(key:String) {
            prefs.edit().putBoolean(key,!prefs.getBoolean(key,false)).apply()
            render()
        }
        fun compact(name:String, enabledNow:Boolean=true, selected:Boolean=false, click:()->Unit) =
            button(name,false,enabledNow,click).apply {
                textSize=12f
                setTextColor(if(selected) orange else white)
                background=null
            }
        val mode=telemetry["ExposureMode"]?.replace("Intelligent Auto","AUTO")?.uppercase() ?: "RX10 IV"
        bar.slot(label(if(reviewing && version.isNotEmpty()) "REVIEW · v$version" else if(reviewing) "REVIEW" else mode,12,orange).apply { maxLines=1 },44,0,1f)
        if (!reviewing) {
            bar.slot(glyph("flash","Flash",telemetry["FlashMode"]?.let{it!="off"}==true,idle && "setFlashMode" in methods){ setting("FlashMode") },44,48)
            bar.slot(glyph("timer","Self-timer",telemetry["SelfTimer"]?.let{it!="0"}==true,idle && "setSelfTimer" in methods){setting("SelfTimer")},44,48)
            bar.slot(glyph("grid","Grid",prefs.getBoolean("grid",false)){toggle("grid")},44,48)
            bar.slot(glyph("hist","Histogram",prefs.getBoolean("hist",false)){toggle("hist")},44,48)
        }
        bar.slot(glyph("menu","Settings"){options()},44,50)
        stage.slot(bar,46)
        val frame=FrameLayout(this)
        finder=Finder(this).apply {
            review=reviewing
            grid=prefs.getBoolean("grid",false)
            histogram=prefs.getBoolean("hist",false)
            locking=focusing
            setBackgroundColor(Color.BLACK)
            setImageBitmap(if(review) preview else live)
            if (review) onPage={ delta->page(delta) }
            if ("setTouchAFPosition" in methods && idle) focus={x,y->command("setTouchAFPosition",x,y)}
        }
        frame.addView(finder,FrameLayout.LayoutParams(fill,fill))
        if(!reviewing && connected) {
            val hud=listOfNotNull(telemetry["ShutterSpeed"],telemetry["FNumber"]?.let{"F$it"},
                telemetry["IsoSpeedRate"]?.let{"ISO $it"},telemetry["SelfTimer"]?.takeIf{it!="0"}?.let{"${it}s"},
                telemetry["ContShootingMode"]?.uppercase()).joinToString("   ")
            if (hud.isNotBlank()) frame.addView(label(hud,11).apply {
                setShadowLayer(5f,0f,1f,Color.BLACK)
                background=shape(0x88000000.toInt(),5)
                setPadding(dp(7),dp(3),dp(7),dp(3))
            },FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM or Gravity.START).apply{leftMargin=dp(10);bottomMargin=dp(6)})
        }
        stage.slot(frame,0,fill,1f)
        note=label(status,12,if(busy || action.isNotBlank()) orange else muted).apply { maxLines=2 }
        stage.slot(note,if(wide)32 else 40)
        val file=reviewFile
        if(reviewing && file!=null) {
            val saved=photos.stored(file)
            val position=reviewFiles.indexOf(file)
            val caption=if(position>=0) "${position+1} / ${reviewFiles.size}    ·    JPEG  $dimensions" else "JPEG    $dimensions"
            controls.slot(label(if(reviewFiles.size>1) "$caption    ·    Swipe" else caption,13),32)
            controls.slot(button(if(saved==null) "Save to phone" else "Open saved photo",true){
                if(saved==null) save(file) else runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(saved,"image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                }.onFailure { toast("Check Pictures/RX10 IV") }
            },48,gap=8)
            controls.slot(compact("Back to camera"){closeReview()},46)
        } else if (!connected) {
            controls.slot(label("RX10 IV    /    Ctrl w/ Smartphone" + if(version.isEmpty()) "" else "    ·    v$version",13),36)
            controls.slot(button(if(busy) "Connecting…" else "Connect camera",true,!busy){retry=true; prefs.edit().putBoolean("autoConnect",true).apply(); connect()},52,gap=8)
            val links=panel(true)
            links.slot(compact("Wi-Fi settings"){startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))},46,0,1f)
            links.slot(compact("Recent shots"){gallery()},46,0,1f)
            controls.slot(links,48)
        } else {
            val zoom=panel(true)
            val canZoom=idle && "actZoom" in methods
            fun zoomButton(label:String, dir:String): View {
                val b=compact(label,canZoom){ command("actZoom",dir,"1shot") }
                var holdRunnable: Runnable? = null
                b.setOnTouchListener { v, ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            v.isPressed = true
                            val r = Runnable { if (b.isAttachedToWindow) beginZoomHold(dir) }
                            holdRunnable = r
                            mainHandler.postDelayed(r, 200)
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            v.isPressed = false
                            holdRunnable?.let { mainHandler.removeCallbacks(it) }
                            holdRunnable = null
                            if (zoomHold == dir) endZoomHold(dir)
                            else if (ev.actionMasked == MotionEvent.ACTION_UP) v.performClick()
                            true
                        }
                        else -> false
                    }
                }
                return b
            }
            zoom.slot(zoomButton("W −","out"),46,54)
            val zebra=object: View(this@MainActivity){
                val paint=Paint(Paint.ANTI_ALIAS_FLAG)
                override fun onDraw(c:Canvas) {
                    val cy=height/2f
                    for (i in 0..20) {
                        val x=dp(4)+(width-dp(8))*i/20f
                        paint.color=if(i%5==0) white else 0xff777c81.toInt()
                        paint.strokeWidth=dp(1).toFloat()
                        val h=dp(if(i%5==0)5 else 2)
                        c.drawLine(x,cy-h,x,cy+h,paint)
                    }
                    val pos=if(zoomPos>=0) zoomPos else telemetry["ZoomInformation"]?.toIntOrNull()
                    if(pos!=null){
                        paint.color=orange;paint.strokeWidth=dp(3).toFloat()
                        val x=dp(4)+(width-dp(8))*pos.coerceIn(0,100)/100f
                        c.drawLine(x,cy-dp(9),x,cy+dp(9),paint)
                    }
                }
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> return true
                        MotionEvent.ACTION_UP -> {
                            performClick()
                            val w=(width-dp(8)).coerceAtLeast(1)
                            val target=(((event.x-dp(4))/w)*100).let { kotlin.math.round(it).toInt() }.coerceIn(0,100)
                            zoomTo(target)
                            return true
                        }
                    }
                    return super.onTouchEvent(event)
                }
                override fun performClick(): Boolean { super.performClick(); return true }
            }.apply { contentDescription="Zoom"; isClickable=true }
            zoomBar=zebra
            zoom.slot(zebra,40,0,1f)
            zoom.slot(zoomButton("T +","in"),46,54)
            controls.slot(zoom,46)
            val strip=panel(true)
            val af="actHalfPressShutter" in methods && "cancelHalfPressShutter" in methods
            strip.slot(compact(if(auto && af)"AF" else "Direct",idle && af,auto && af){
                menu("Shutter",listOf("AF · Wait for focus lock","Direct · Manual focus")){i->
                    prefs.edit().putBoolean("af",i==0).apply();render()
                }
            },44,0,1f)
            strip.slot(compact(if(action=="MovieRec") "VIDEO" else "DRIVE",idle && "setContShootingMode" in methods,true){setting("ContShootingMode")},44,0,1f)
            strip.slot(compact("Fn",idle){tools()},44,0,1f)
            controls.slot(strip,46)
            val dock=panel(true)
            val recent=thumb
            val roll=if(recent==null) glyph("roll","Recent shots",false,idle){gallery()} else ImageView(this).apply {
                setImageBitmap(recent);contentDescription="Recent shots";isEnabled=idle
                scaleType=ImageView.ScaleType.CENTER_CROP;background=shape(slate,12);clipToOutline=true
                setOnClickListener { gallery() }
            }
            dock.slot(roll,48,48)
            val stopping=action.isNotEmpty() || remaining>0
            val shutter=FrameLayout(this).apply {
                contentDescription=if(stopping) "Stop" else "Take photo"
                background=shape(Color.TRANSPARENT,55).apply{setStroke(dp(3),if(focusing) orange else white)}
                val side=dp(if(stopping) 32 else 64)
                addView(View(this@MainActivity).apply {
                    background=shape(if(stopping) 0xffff504a.toInt() else white,if(stopping) 6 else 48)
                },FrameLayout.LayoutParams(side,side,Gravity.CENTER))
                isEnabled=remaining>0 || (!busy && (stopping || "actTakePicture" in methods))
                alpha=if(isEnabled || focusing) 1f else .38f
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    when {
                        remaining>0 -> {remaining=0;message("Interval stopped");render()}
                        action.isNotEmpty() -> stopAction()
                        else -> shoot()
                    }
                }
            }
            dock.slot(FrameLayout(this).apply{addView(shutter,FrameLayout.LayoutParams(dp(78),dp(78),Gravity.CENTER))},88,0,1f)
            dock.slot(glyph("video","Record video",false,idle && "startMovieRec" in methods){startAction("MovieRec")}.apply{background=shape(slate,32)},48,48)
            controls.slot(dock,96,gap=if(wide)6 else 12)
        }
        if(wide) {root.slot(stage,fill,0,1f);root.slot(controls,fill,204)}
        else {root.slot(stage,0,fill,1f);root.slot(controls,-2)}
        setContentView(root)
        root.requestApplyInsets()
        window.decorView.keepScreenOn=connected
    }

    private fun disconnect() {
        focusing=false
        telemetry=emptyMap()
        generation++
        val old = camera
        val stop = action
        if (old != null) commands.execute {
            if (stop.isNotEmpty()) runCatching { old.call("stop$stop") }
            if ("stopLiveview" in old.available) runCatching { old.call("stopLiveview") }
        }
        busy = false
        remaining = 0
        lastFailed = null
        camera = null
        live = null
        action = ""
        methods = emptySet()
        if (!reviewing) message("Camera offline")
        render()
    }

    private fun connect() {
        if (busy || !running || camera != null) return
        val token = ++generation
        busy = true
        message("Looking for DSC-RX10M4…")
        render()
        commands.execute {
            try {
                val c = Sony.find(applicationContext)
                c.connect()
                val size=runCatching { c.configureTransfer() }.getOrDefault("Camera JPEG")
                c.baseline()
                val data=runCatching { c.readings() }.getOrDefault(emptyMap())
                val stream = if ("startLiveview" in c.available) runCatching { c.call("startLiveview").getString(0) }.getOrNull() else null
                val apis = c.refresh()
                mainHandler.post {
                    if (generation != token) return@post
                    camera = c
                    telemetry=data
                    transfer=size
                    methods = apis
                    busy = false
                    retry = true
                    if (!reviewing) message(if (stream == null) "Connected · Live view unavailable" else "●  RX10 IV     /     Live" + if(version.isEmpty()) "" else "   ·  v$version")
                    render()
                    if (stream != null) stream(c,stream,token)
                    heartbeat(c,token)
                    watchShutter(c,token)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    if (token != generation) return@post
                    busy = false
                    message(e.message ?: "Connection failed")
                    render()
                    reconnect(token)
                }
            }
        }
    }

    private fun reconnect(token: Int) {
        mainHandler.postDelayed({ if (generation == token && retry && running && !reviewing) connect() },4000)
    }

    private fun watchShutter(c: Sony, token: Int) {
        mainHandler.postDelayed({
            if (token != generation) return@postDelayed
            if (!prefs.getBoolean("watch",false) || "getEvent" !in methods || busy ||
                remaining > 0 || action.isNotEmpty()) {
                watchShutter(c,token)
                return@postDelayed
            }
            commands.execute {
                val url = runCatching { c.nextPhoto() }.getOrNull()
                mainHandler.post {
                    if (generation != token) return@post
                    if (url != null && !busy) shoot(remoteUrl = url)
                    watchShutter(c,token)
                }
            }
        },900)
    }

    private fun heartbeat(c: Sony, token: Int) {
        mainHandler.postDelayed({
            if (token != generation) return@postDelayed
            if (!busy) commands.execute {
                try {
                    val next = c.refresh()
                    val readings=runCatching { c.readings() }.getOrNull()
                    mainHandler.post {
                        if (token == generation && !busy && (next != methods || (readings!=null && readings!=telemetry))) {
                            if (readings != null) {
                                telemetry = readings
                                if (zoomHold.isNotEmpty() || zoomTween) {
                                    readings["ZoomInformation"]?.toIntOrNull()?.let { zoomPos = it }
                                    zoomBar?.invalidate()
                                }
                            }
                            methods = next
                            // Mirror a movie started/stopped with the camera's own MOVIE button.
                            val cs = readings?.get("CameraStatus").orEmpty()
                            if ((cs == "MovieWaitRecStart" || cs == "MovieRecording") && action.isEmpty()) {
                                action = "MovieRec"
                                message("●  Recording video   ·   Tap STOP to finish")
                            } else if (action == "MovieRec" && (cs == "IDLE" || cs == "MovieSaving")) {
                                action = ""
                                message("Stopped")
                            }
                            if (!reviewing && zoomHold.isEmpty() && !zoomTween) render()
                        }
                    }
                } catch (_: Exception) {
                    mainHandler.post {
                        if (token == generation) {
                            disconnect()
                            if (!reviewing) message("Link lost · Reconnecting")
                            reconnect(generation)
                        }
                    }
                }
            }
            heartbeat(c,token)
        },4000)
    }

    private fun stream(c: Sony, url: String, token: Int) {
        video.execute {
            val pending = AtomicBoolean()
            try {
                val link = c.open(url)
                try {
                    DataInputStream(link.inputStream.buffered()).use { input ->
                        while (token == generation) {
                            val data = input.frame()
                            if (reviewing || !pending.compareAndSet(false,true)) continue
                            val bitmap = BitmapFactory.decodeByteArray(data,0,data.size)
                            mainHandler.post {
                                if (token == generation && !reviewing && bitmap != null) {
                                    live = bitmap
                                    finder.setImageBitmap(bitmap)
                                }
                                pending.set(false)
                            }
                        }
                    }
                } finally { link.disconnect() }
            } catch (_: Exception) {
                mainHandler.post {
                    if (generation == token) {
                        live = null
                        if (!reviewing) message("Live view interrupted · Reconnect in Options")
                        render()
                    }
                }
            }
        }
    }

    private fun runCamera(job: (Sony) -> (() -> Unit)) {
        val c = camera ?: return
        if (busy) return
        val token = generation
        busy = true
        render()
        commands.execute {
            val result = runCatching { job(c) }
            mainHandler.post {
                if (token != generation) return@post
                busy = false
                focusing=false
                result.onSuccess { it() }.onFailure {
                    android.util.Log.w("RX10","Camera operation failed",it)
                    remaining = 0
                    message(if (lastFailed != null) "Transfer failed · Tools → Retry JPEG download" else it.message ?: "Check the camera")
                }
                render()
            }
        }
    }

    private fun command(name: String, vararg args: Any) {
        if (name !in methods) return
        runCamera { c ->
            c.call(name,*args)
            val apis = c.refresh()
            val data=c.readings()
            return@runCamera { methods = apis; telemetry=data; message("Ready") }
        }
    }

    // Taps are a single 1shot step; holding drives the zoom motor until release.
    private fun beginZoomHold(dir: String) {
        val c = camera ?: return
        if (busy || action.isNotEmpty() || remaining > 0 || zoomTween || zoomHold.isNotEmpty() || "actZoom" !in methods) return
        zoomHold = dir
        zoomPos = telemetry["ZoomInformation"]?.toIntOrNull() ?: zoomPos
        commands.execute { runCatching { c.call("actZoom", dir, "start") } }
    }
    private fun endZoomHold(dir: String) {
        if (zoomHold != dir) return
        val c = camera ?: return
        zoomHold = ""
        commands.execute {
            runCatching { c.call("actZoom", dir, "stop") }
            val data = runCatching { c.readings() }.getOrNull()
            val apis = runCatching { c.refresh() }.getOrNull()
            mainHandler.post {
                zoomPos = -1
                if (isDestroyed) return@post
                if (data != null) telemetry = data
                if (apis != null) methods = apis
                if (!reviewing) render()
            }
        }
    }
    // Tapping the zoom scale steps the lens to the nearest reachable position.
    private fun zoomTo(target: Int) {
        val c = camera ?: return
        if (busy || action.isNotEmpty() || remaining > 0 || zoomTween || zoomHold.isNotEmpty() || "actZoom" !in methods) return
        zoomTween = true
        busy = true
        zoomPos = telemetry["ZoomInformation"]?.toIntOrNull() ?: zoomPos
        message("Zooming…")
        render()
        commands.execute {
            try {
                val end = System.currentTimeMillis() + 10000
                fun position(): Int? = runCatching { c.readings() }.getOrNull()?.get("ZoomInformation")?.toIntOrNull()
                fun step(dir: String): Int? {
                    runCatching { c.call("actZoom", dir, "1shot") }
                    Thread.sleep(350)
                    return position()
                }
                var pos = position() ?: zoomPos
                var bestDiff = kotlin.math.abs(target - pos)
                while (System.currentTimeMillis() < end && bestDiff > 4) {
                    zoomPos = pos
                    mainHandler.post { zoomBar?.invalidate() }
                    val diff = target - pos
                    val dir = if (diff > 0) "in" else "out"
                    val after = step(dir) ?: break
                    zoomPos = after
                    mainHandler.post { zoomBar?.invalidate() }
                    val afterDiff = kotlin.math.abs(target - after)
                    if (afterDiff <= 4) break
                    if ((target - after > 0) != (diff > 0)) {
                        // Passed the target: keep the step only if it landed closer, else step back.
                        if (afterDiff > bestDiff) step(if (dir == "in") "out" else "in")
                        break
                    }
                    bestDiff = afterDiff
                    pos = after
                }
            } finally { }
            val data = runCatching { c.readings() }.getOrNull()
            val apis = runCatching { c.refresh() }.getOrNull()
            mainHandler.post {
                zoomTween = false
                busy = false
                zoomPos = -1
                if (isDestroyed) return@post
                if (data != null) telemetry = data
                if (apis != null) methods = apis
                if (!reviewing) { message("Ready"); render() }
            }
        }
    }
    private fun startAction(kind: String) {
        if ("start$kind" !in methods || action.isNotEmpty()) return
        runCamera { c ->
            if (kind == "MovieRec") {
                // RX10 IV only offers "movie" shoot mode when the physical mode dial is on MOVIE.
                val res = runCatching { c.call("getAvailableShootMode") }.getOrNull()
                val current = res?.optString(0).orEmpty()
                val candidates = res?.optJSONArray(1)?.items()?.map { it.toString() }.orEmpty()
                if (current != "movie") {
                    if ("movie" !in candidates) throw IOException("Turn the camera mode dial to MOVIE")
                    c.call("setShootMode", "movie")
                    if (!c.await({ it["ShootMode"] == "movie" && it["CameraStatus"] == "IDLE" }))
                        throw IOException("Camera did not switch to movie mode")
                }
            }
            c.call("start$kind")
            if (kind == "MovieRec") runCatching { c.await({ it["CameraStatus"] == "MovieRecording" }, 6000) }
            val apis = runCatching { c.refresh() }.getOrNull() ?: methods
            val data = runCatching { c.readings() }.getOrNull() ?: telemetry
            return@runCamera {
                action = kind
                methods = apis
                telemetry = data
                message(if (kind == "MovieRec") "●  Recording video   ·   Tap STOP to finish" else "●  $kind active   ·   Tap STOP to finish")
            }
        }
    }
    private fun stopAction() {
        val kind = action
        if (kind == "BulbShooting") shoot(true)
        else runCamera { c ->
            c.call("stop$kind")
            if (kind == "MovieRec") runCatching { c.await({ it["CameraStatus"] == "IDLE" }, 12000) }
            val apis = runCatching { c.refresh() }.getOrNull() ?: methods
            val data = runCatching { c.readings() }.getOrNull() ?: telemetry
            return@runCamera { action = ""; methods = apis; telemetry = data; message("Stopped") }
        }
    }

    private fun shoot(bulb: Boolean = false, remoteUrl: String? = null) {
        if (busy || camera == null) return
        val interval = remaining > 0
        val useAF=remoteUrl==null && !bulb && prefs.getBoolean("af",true) && "actHalfPressShutter" in methods
        focusing=useAF
        if (remoteUrl==null) lastFailed=null
        val token = generation
        message(when {
            remoteUrl != null -> "Receiving JPEG…"
            useAF -> "Focusing…"
            interval -> "Interval · $remaining left"
            else -> "Capturing…"
        })
        runCamera { c ->
            val url = remoteUrl ?: c.withFocus(useAF,{token==generation && (!interval || remaining>0)}) {
                if(token!=generation) throw IOException("Capture cancelled")
                mainHandler.post { if(token==generation){ focusing=false;finder.locking=false;finder.invalidate();message("Capturing…") } }
                c.capture(if (bulb) "stopBulbShooting" else "actTakePicture")
            }
            mainHandler.post {
                if (token == generation) {
                    action = ""
                    lastFailed = url
                    message(if (url == null) "No new JPEG returned · Check camera card" else "Receiving JPEG…")
                }
            }
            val file = url?.let {
                photos.fetch(c,it) { percent ->
                    mainHandler.post { if (token == generation) message("Receiving JPEG   $percent%") }
                }
            }
            if (file != null) {
                mainHandler.post { if (token == generation) lastFailed = null }
                if (prefs.getBoolean("auto",false)) {
                    // Saving and decoding run independently so MediaStore cannot delay review.
                    mainHandler.post { if (!isDestroyed) save(file) }
                }
            }
            val bitmap = file?.let { photos.decode(it, if (interval) 256 else 3072) }
            return@runCamera {
                action = ""
                if (file != null && bitmap != null) {
                    updateThumb()
                    if (!interval) showPhoto(file,bitmap)
                }
                if (interval && remaining > 0) {
                    remaining--
                    if (remaining == 0) message("Interval finished")
                    else {
                        message("Next in $seconds s   ·   $remaining left")
                        mainHandler.postDelayed({ if (token == generation && remaining > 0) shoot() },seconds*1000L)
                    }
                }
            }
        }
    }

    private fun updateThumb() {
        disk.execute {
            val small = runCatching { photos.list().firstOrNull()?.let { photos.decode(it,192) } }.getOrNull()
            mainHandler.post { if (!isDestroyed) { thumb = small; if (!reviewing) render() } }
        }
    }
    private fun showPhoto(file: File, bitmap: Bitmap) {
        reviewing = true
        reviewFile = file
        reviewFiles = photos.list().let { if (file in it) it else listOf(file) + it }
        val info = photos.bounds(file)
        dimensions = "${info.outWidth} × ${info.outHeight}"
        preview = bitmap
        previews.put(file, bitmap)
        message(if (photos.stored(file) != null) "Saved  ·  Pictures/RX10 IV" else "Swipe for more  ·  Pinch to zoom")
        render()
        val index = reviewFiles.indexOf(file)
        preload(index - 1)
        preload(index + 1)
    }
    private fun preload(index: Int) {
        val file = reviewFiles.getOrNull(index) ?: return
        if (previews.get(file) != null) return
        disk.execute {
            val bitmap = runCatching { photos.decode(file, 3072) }.getOrNull() ?: return@execute
            mainHandler.post { if (!isDestroyed) previews.put(file, bitmap) }
        }
    }
    private fun page(delta: Int) {
        val from = reviewFile ?: return
        val target = pageTarget(reviewFiles.indexOf(from), delta, reviewFiles.size) ?: return
        val file = reviewFiles[target]
        val token = ++pageToken
        previews.get(file)?.let { if (reviewing && reviewFile == from) showPhoto(file, it); return }
        disk.execute {
            val bitmap = runCatching { photos.decode(file, 3072) }.getOrNull()
            mainHandler.post {
                if (isDestroyed || token != pageToken || !reviewing || reviewFile != from) return@post
                if (bitmap != null) showPhoto(file, bitmap) else toast("Photo unavailable")
            }
        }
    }
    private fun closeReview() {
        reviewFiles = emptyList()
        pageToken++
        reviewing = false
        reviewFile = null
        preview = null
        message(if (camera == null) "Camera offline" else "Ready")
        render()
        if (retry && camera == null) connect()
    }
    private fun save(file: File) {
        if (reviewFile == file) message("Saving…")
        disk.execute {
            val fix = runCatching { phoneLocation(applicationContext) }.getOrNull()
            val result = runCatching { photos.save(file, fix) }
            mainHandler.post {
                if (isDestroyed) return@post
                if (result.isFailure) toast("Couldn’t save JPEG. Check phone storage.")
                if (reviewFile == file) {
                    message(if (result.isSuccess) "Saved  ·  Pictures/RX10 IV" + if (fix != null) "  ·  GPS" else "  ·  No GPS fix" else "Save failed · Tap to retry")
                    render()
                }
            }
        }
    }

    private fun gallery() {
        val files = photos.list()
        if (files.isEmpty()) { toast("Recent JPEGs will appear here"); return }
        val grid = GridLayout(this).apply { columnCount = 3 }
        val dialog = AlertDialog.Builder(this).setTitle("Recent shots · Temporary")
            .setView(ScrollView(this).apply { addView(grid) }).setNegativeButton("Close",null).show()
        files.forEachIndexed { index,file ->
            val image = ImageView(this).apply {
                contentDescription = "Review shot ${index+1}"
                scaleType = ImageView.ScaleType.CENTER_CROP
                setPadding(4,4,4,4)
                setOnClickListener {
                    dialog.dismiss()
                    disk.execute {
                        val bitmap = runCatching { photos.decode(file,3072) }.getOrNull()
                        mainHandler.post {
                            if (isDestroyed || isFinishing || !running) return@post
                            if (bitmap != null) showPhoto(file,bitmap) else toast("Photo unavailable")
                        }
                    }
                }
            }
            grid.addView(image,GridLayout.LayoutParams().apply {
                columnSpec = GridLayout.spec(index%3,1f)
                width = 0
                height = dp(96)
            })
            disk.execute {
                val bitmap = runCatching { photos.decode(file,256) }.getOrNull()
                mainHandler.post { if (dialog.isShowing && !isDestroyed && !isFinishing) image.setImageBitmap(bitmap) }
            }
        }
    }
    private fun options() {
        val body = panel()
        fun toggle(key: String, title: String) {
            body.slot(Switch(this).apply {
                text = title
                setPadding(dp(16),0,dp(16),0)
                isChecked = prefs.getBoolean(key,false)
                setOnCheckedChangeListener { _,checked ->
                    prefs.edit().putBoolean(key,checked).apply()
                    finder.grid = prefs.getBoolean("grid",false)
                    finder.histogram=prefs.getBoolean("hist",false)
                    finder.invalidate()
                }
            },56)
        }
        toggle("auto","Auto-save JPEGs to phone")
        toggle("watch","Watch camera shutter events")
        toggle("grid","Rule of thirds")
        toggle("hist","Live histogram")
        body.slot(label("Transfer · $transfer\nCamera transfers are postview JPEGs — full-size originals aren't offered by this API.\nReview shows the actual JPEG dimensions.",12,muted),70)
        body.slot(label("Recent shots keeps up to 24 cached JPEGs.\nSave to keep a permanent copy.",13,muted),64)
        val builder = AlertDialog.Builder(this).setTitle("RX10 IV   /   Options" + if(version.isEmpty()) "" else "  ·  v$version").setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton("Done",null)
        if (camera != null || retry) builder.setNeutralButton("Disconnect") { _,_ ->
            retry = false
            prefs.edit().putBoolean("autoConnect", false).apply()
            disconnect()
        }
        builder.setOnDismissListener { render() }.show()
    }

    private fun menu(title: String, choices: List<String>, select: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setItems(choices.toTypedArray()) { _,i -> select(i) }
            .setNegativeButton("Cancel",null).show()
    }

    private val settings=linkedMapOf("FlashMode" to "Flash","SelfTimer" to "Self-timer",
        "ContShootingMode" to "Drive mode","ExposureMode" to "Exposure mode",
        "ExposureCompensation" to "Exposure compensation","FNumber" to "Aperture",
        "ShutterSpeed" to "Shutter speed","IsoSpeedRate" to "ISO","WhiteBalance" to "White balance",
        "FocusMode" to "Focus mode","ShootMode" to "Shooting mode","MovieQuality" to "Movie quality",
        "PostviewImageSize" to "JPEG transfer size")
    private fun setting(key:String) {
        if ("set$key" !in methods) { toast("Select ${settings[key]} on the camera"); return }
        runCamera { c ->
            val ev=c.events().firstOrNull { it.optString("type").equals(key,true) }
            val field=key.replaceFirstChar { it.lowercase() }
            val candidates=ev?.optJSONArray(field+"Candidates") ?: ev?.optJSONArray("candidate")
            val current=ev?.optString("current$key",ev.optString(field)).orEmpty()
            val options=mutableListOf<Pair<String,Any>>()
            var display=current
            if (key in listOf("SelfTimer","ContShootingMode","FlashMode") && candidates!=null) {
                for (item in candidates.items()) options.add((if(key=="SelfTimer") if(item.toString()=="0") "Off" else "$item s" else item.toString()) to item)
            } else {
                val data=c.call("getAvailable$key")
                display=data.optString(0)
                when(key) {
                    "ExposureCompensation" -> {
                        val divisor=if(data.optInt(3)==2) 2.0 else 3.0
                        for (i in data.getInt(2).coerceAtLeast(-100)..data.getInt(1).coerceAtMost(100))
                            options.add("%+.1f EV".format(i/divisor) to i)
                    }
                    "WhiteBalance" -> {
                        display=data.getJSONObject(0).optString("whiteBalanceMode")
                        for (obj in data.getJSONArray(1).items().filterIsInstance<org.json.JSONObject>()) {
                            val mode=obj.optString("whiteBalanceMode")
                            if(mode.isNotBlank() && !mode.contains("Color Temperature",true)) options.add(mode to mode)
                        }
                    }
                    else -> data.getJSONArray(1).items().forEach { options.add(it.toString() to it) }
                }
            }
            if(options.isEmpty()) throw IOException("No choices available in this camera mode")
            return@runCamera {
                menu(settings[key] ?: key,options.map { (name,v)-> if(v.toString()==display) "✓   $name" else name }) { i->
                    val v=options[i].second
                    when(key) {
                        "ContShootingMode" -> command("set$key",org.json.JSONObject().put("contShootingMode",v))
                        "WhiteBalance" -> command("set$key",v,false,0)
                        else -> command("set$key",v)
                    }
                }
            }
        }
    }

    private fun tools() {
        if (busy || remaining > 0 || action.isNotEmpty()) { toast("Finish the current capture first"); return }
        val choices = linkedMapOf<String, () -> Unit>()
        lastFailed?.let { url -> choices["Retry JPEG download"] = { shoot(remoteUrl = url) } }
        for ((key,title) in settings) {
            if ("set$key" in methods && "getAvailable$key" in methods) choices[title]={setting(key)}
        }
        if ("actTakePicture" in methods) choices["Interval timer"] = {
            val delays = listOf(1,2,5,10,30,60,120)
            menu("Pause after each transfer",delays.map { "$it seconds" }) { i ->
                seconds = delays[i]
                val counts = listOf(3,5,10,20,50,100)
                menu("Start sequence",counts.map { "$it photos" }) { j ->
                    if (camera != null && !busy) { remaining = counts[j]; shoot() }
                }
            }
        }
        if ("startContShooting" in methods) choices["Start burst"] = { startAction("ContShooting") }
        if ("startBulbShooting" in methods) choices["Start bulb exposure"] = { startAction("BulbShooting") }
        if ("cancelTouchAFPosition" in methods) choices["Reset touch focus"] = { command("cancelTouchAFPosition") }
        if ("stopMovieRec" in methods && telemetry["CameraStatus"]=="MovieRecording") choices["Stop video"] = { command("stopMovieRec") }
        choices["Available commands"] = {
            AlertDialog.Builder(this).setTitle("DSC-RX10M4").setMessage(methods.sorted().joinToString("\n"))
                .setPositiveButton("Done",null).show()
        }
        menu("Camera tools", choices.keys.toList()) { choices.values.elementAt(it)() }
    }
}
