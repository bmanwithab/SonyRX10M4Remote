package io.howardtechworks.rx10

import android.app.*
import android.content.*
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*
import java.io.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val commands = Executors.newSingleThreadExecutor()
    private val video = Executors.newSingleThreadExecutor()
    private val disk = Executors.newFixedThreadPool(2)
    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getPreferences(0) }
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
    private var lastFailed: String? = null
    private var remaining = 0
    private var seconds = 5
    private var reviewFile: File? = null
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
        handler.removeCallbacksAndMessages(null)
        commands.shutdown()
        disk.shutdown()
        video.shutdownNow()
        super.onDestroy()
    }
    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        render()
    }

    private fun render() {
        val wide = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val root = panel(wide)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left+dp(12), b.top+dp(4), b.right+dp(12), b.bottom+dp(6))
            insets
        }
        val stage = panel()
        val controls = panel()
        val bar = panel(true)
        bar.slot(label("RX10  IV",20),42,100)
        bar.slot(label(if (reviewing) "REVIEW" else if (camera == null) "REMOTE" else "●  LINKED",11,orange),42,0,1f)
        bar.slot(button("Options") { options() },44,88)
        stage.slot(bar,52)
        finder = Finder(this).apply {
            review = reviewing
            grid = prefs.getBoolean("grid", false)
            setBackgroundColor(Color.BLACK)
            setImageBitmap(if (review) preview else live)
            if ("setTouchAFPosition" in methods) focus = { x,y -> command("setTouchAFPosition",x,y) }
        }
        stage.slot(finder,0,fill,1f)
        note = label(status,13,muted)
        stage.slot(note,44)
        val c = camera
        val file = reviewFile
        if (reviewing && file != null) {
            val saved = photos.stored(file)
            controls.slot(label("JPEG    ·    $dimensions",13,muted),36)
            controls.slot(button(if (saved == null) "↓   Save to phone" else "✓   Open saved photo",true) {
                if (saved == null) save(file)
                else runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(saved,"image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }.onFailure { toast("Check Pictures/RX10 IV") }
            },56,gap=4)
            controls.slot(button("Back to camera") { closeReview() },50,gap=4)
        } else if (c == null) {
            controls.slot(label("Network   ›   Ctrl w/ Smartphone   ›   Connection",13,muted),42)
            controls.slot(button(if (busy) "Searching…" else "Connect RX10 IV",true,!busy) { connect() },56,gap=4)
            val row = panel(true)
            row.slot(button("Wi-Fi settings") { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) },48,0,1f,4)
            row.slot(button("Recent shots") { gallery() },48,0,1f,4)
            controls.slot(row,60)
        } else {
            val row = panel(true)
            for ((title,dir) in listOf("W −" to "out", "T +" to "in")) {
                row.slot(button(title,enabled = !busy && "actZoom" in methods) { command("actZoom",dir,"1shot") },48,0,1f,3)
            }
            row.slot(button("Tools") { tools() },48,0,1f,3)
            controls.slot(row,56)
            val dock = panel(true)
            val recent = ImageView(this).apply {
                setImageBitmap(thumb)
                background = shape(slate)
                clipToOutline = true
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = "Recent shots"
                setOnClickListener { gallery() }
            }
            dock.slot(if (thumb == null) button("Roll") { gallery() } else recent,54,58)
            val stopping = action.isNotEmpty() || remaining > 0
            val shutter = label(if (stopping) "STOP" else "",14,dark).apply {
                background = shape(if (stopping) orange else white,60).apply { setStroke(dp(5),slate) }
                contentDescription = if (stopping) "Stop" else "Take photo"
                isEnabled = remaining > 0 || (!busy && (stopping || "actTakePicture" in methods))
                alpha = if (isEnabled) 1f else .4f
                setOnClickListener {
                    performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    when {
                        remaining > 0 -> { remaining = 0; message("Interval stopped"); render() }
                        action.isNotEmpty() -> stopAction()
                        else -> shoot()
                    }
                }
            }
            dock.slot(FrameLayout(this).apply {
                addView(shutter, FrameLayout.LayoutParams(dp(78),dp(78),Gravity.CENTER))
            },88,0,1f)
            dock.slot(button("REC",enabled = !busy && !stopping && "startMovieRec" in methods) {
                startAction("MovieRec")
            }.apply { setTextColor(0xffff6961.toInt()) },54,58)
            controls.slot(dock,96)
        }
        if (wide) {
            root.slot(stage,fill,0,1f)
            root.slot(controls,fill,248,gap=5)
        } else {
            root.slot(stage,0,fill,1f)
            root.slot(controls,-2)
        }
        setContentView(root)
        root.requestApplyInsets()
        window.decorView.keepScreenOn = c != null
    }

    private fun disconnect() {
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
                c.baseline()
                val stream = if ("startLiveview" in c.available) runCatching { c.call("startLiveview").getString(0) }.getOrNull() else null
                val apis = c.refresh()
                handler.post {
                    if (generation != token) return@post
                    camera = c
                    methods = apis
                    busy = false
                    retry = true
                    if (!reviewing) message(if (stream == null) "Connected · Live view unavailable" else "Connected · RX10 IV")
                    render()
                    if (stream != null) stream(c,stream,token)
                    heartbeat(c,token)
                    watchShutter(c,token)
                }
            } catch (e: Exception) {
                handler.post {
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
        handler.postDelayed({ if (generation == token && retry && running && !reviewing) connect() },4000)
    }

    private fun watchShutter(c: Sony, token: Int) {
        handler.postDelayed({
            if (token != generation) return@postDelayed
            if (!prefs.getBoolean("watch",false) || "getEvent" !in methods || busy ||
                remaining > 0 || action.isNotEmpty()) {
                watchShutter(c,token)
                return@postDelayed
            }
            commands.execute {
                val url = runCatching { c.nextPhoto() }.getOrNull()
                handler.post {
                    if (generation != token) return@post
                    if (url != null && !busy) shoot(remoteUrl = url)
                    watchShutter(c,token)
                }
            }
        },900)
    }

    private fun heartbeat(c: Sony, token: Int) {
        handler.postDelayed({
            if (token != generation) return@postDelayed
            if (!busy) commands.execute {
                try {
                    val next = c.refresh()
                    handler.post {
                        if (token == generation && next != methods) {
                            methods = next
                            if (!reviewing) render()
                        }
                    }
                } catch (_: Exception) {
                    handler.post {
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
                            handler.post {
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
                handler.post {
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
            handler.post {
                if (token != generation) return@post
                busy = false
                result.onSuccess { it() }.onFailure {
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
            return@runCamera { methods = apis; message("Ready") }
        }
    }
    private fun startAction(kind: String) {
        if ("start$kind" !in methods || action.isNotEmpty()) return
        runCamera { c ->
            c.call("start$kind")
            return@runCamera { action = kind; message("●  $kind active   ·   Tap STOP to finish") }
        }
    }
    private fun stopAction() {
        val kind = action
        if (kind == "BulbShooting") shoot(true)
        else runCamera { c ->
            c.call("stop$kind")
            return@runCamera { action = ""; message("Stopped") }
        }
    }

    private fun shoot(bulb: Boolean = false, remoteUrl: String? = null) {
        if (busy || camera == null) return
        val interval = remaining > 0
        val token = generation
        message(when {
            remoteUrl != null -> "Receiving JPEG…"
            interval -> "Interval · $remaining left"
            else -> "Capturing…"
        })
        runCamera { c ->
            val url = remoteUrl ?: c.capture(if (bulb) "stopBulbShooting" else "actTakePicture")
            handler.post {
                if (token == generation) {
                    action = ""
                    lastFailed = url
                    message(if (url == null) "No new JPEG returned · Check camera card" else "Receiving JPEG…")
                }
            }
            val file = url?.let {
                photos.fetch(c,it) { percent ->
                    handler.post { if (token == generation) message("Receiving JPEG   $percent%") }
                }
            }
            if (file != null) {
                handler.post { if (token == generation) lastFailed = null }
                if (prefs.getBoolean("auto",false)) {
                    // Saving and decoding run independently so MediaStore cannot delay review.
                    handler.post { if (!isDestroyed) save(file) }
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
                        handler.postDelayed({ if (token == generation && remaining > 0) shoot() },seconds*1000L)
                    }
                }
            }
        }
    }

    private fun updateThumb() {
        disk.execute {
            val small = runCatching { photos.list().firstOrNull()?.let { photos.decode(it,192) } }.getOrNull()
            handler.post { if (!isDestroyed) { thumb = small; if (!reviewing) render() } }
        }
    }
    private fun showPhoto(file: File, bitmap: Bitmap) {
        reviewing = true
        reviewFile = file
        val info = photos.bounds(file)
        dimensions = "${info.outWidth} × ${info.outHeight}"
        preview = bitmap
        message(if (photos.stored(file) != null) "Saved  ·  Pictures/RX10 IV" else "Pinch or double-tap to inspect")
        render()
    }
    private fun closeReview() {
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
            val result = runCatching { photos.save(file) }
            handler.post {
                if (isDestroyed) return@post
                if (result.isFailure) toast("Couldn’t save JPEG. Check phone storage.")
                if (reviewFile == file) {
                    message(if (result.isSuccess) "Saved  ·  Pictures/RX10 IV" else "Save failed · Tap to retry")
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
                        handler.post { if (bitmap != null && !isDestroyed) showPhoto(file,bitmap) else toast("Photo unavailable") }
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
                handler.post { image.setImageBitmap(bitmap) }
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
                    finder.invalidate()
                }
            },56)
        }
        toggle("auto","Auto-save JPEGs to phone")
        toggle("watch","Watch camera shutter events")
        toggle("grid","Rule of thirds")
        body.slot(label("Recent shots keeps up to 24 cached JPEGs.\nSave to keep a permanent copy.",13,muted),64)
        val builder = AlertDialog.Builder(this).setTitle("RX10 IV   /   Options").setView(ScrollView(this).apply { addView(body) })
            .setPositiveButton("Done",null)
        if (camera != null || retry) builder.setNeutralButton("Disconnect") { _,_ -> retry = false; disconnect() }
        builder.show()
    }

    private fun menu(title: String, choices: List<String>, select: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setItems(choices.toTypedArray()) { _,i -> select(i) }
            .setNegativeButton("Cancel",null).show()
    }

    private fun tools() {
        if (busy || remaining > 0 || action.isNotEmpty()) { toast("Finish the current capture first"); return }
        val choices = linkedMapOf<String, () -> Unit>()
        lastFailed?.let { url -> choices["Retry JPEG download"] = { shoot(remoteUrl = url) } }
        for ((key,title) in mapOf("PostviewImageSize" to "JPEG transfer size", "ShootMode" to "Shooting mode",
            "IsoSpeedRate" to "ISO", "FNumber" to "Aperture", "ShutterSpeed" to "Shutter speed",
            "ExposureCompensation" to "Exposure compensation", "FocusMode" to "Focus mode",
            "ContShootingMode" to "Drive mode")) {
            if ("getAvailable$key" !in methods || "set$key" !in methods) continue
            choices[title] = {
                runCamera { c ->
                    val data = c.call("getAvailable$key")
                    val items = if (key == "ExposureCompensation") (data.getInt(2).coerceAtLeast(-100)..data.getInt(1).coerceAtMost(100)).toList()
                        else data.getJSONArray(1).items()
                    return@runCamera {
                        menu("$title   ·   ${data.get(0)}",items.map { it.toString() }) { i -> command("set$key",items[i]) }
                    }
                }
            }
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
        if ("stopMovieRec" in methods) choices["Stop video"] = { command("stopMovieRec") }
        choices["Available commands"] = {
            AlertDialog.Builder(this).setTitle("DSC-RX10M4").setMessage(methods.sorted().joinToString("\n"))
                .setPositiveButton("Done",null).show()
        }
        menu("Camera tools", choices.keys.toList()) { choices.values.elementAt(it)() }
    }
}
