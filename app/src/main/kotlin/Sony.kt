package io.howardtechworks.rx10

import android.content.Context
import android.net.*
import android.net.wifi.WifiManager
import org.json.*
import java.net.*
import java.io.*
import java.util.concurrent.atomic.AtomicInteger

class CameraError(val code: Int, method: String, detail: String) :
    IOException(when (code) {
        40400 -> "Shutter failed · Check focus and memory card"
        40401,40404 -> "$method unavailable in this camera mode"
        else -> "$method · ${detail.ifBlank { "Camera error" }} ($code)"
    })

fun JSONArray.items() = List(length()) { get(it) }

class Sony(private val wifi: Network, private val host: String) {
    private lateinit var api: String
    private val id = AtomicInteger()
    var available = emptySet<String>()
        private set

    companion object {
        fun find(context: Context): Sony {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val wifi = cm.allNetworks.firstOrNull {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: error("Join the camera’s DIRECT Wi-Fi first")
            val lock = context.getSystemService(WifiManager::class.java).createMulticastLock("RX10")
            lock.acquire()
            try {
                DatagramSocket().use { socket ->
                    wifi.bindSocket(socket)
                    val query = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                        "MAN: \"ssdp:discover\"\r\nMX: 1\r\nST: urn:schemas-sony-com:service:ScalarWebAPI:1\r\n\r\n").toByteArray()
                    socket.soTimeout = 1250
                    repeat(3) {
                        socket.send(DatagramPacket(query, query.size, InetAddress.getByName("239.255.255.250"), 1900))
                        val until = System.currentTimeMillis() + 1250
                        while (System.currentTimeMillis() < until) {
                            val p = DatagramPacket(ByteArray(8192), 8192)
                            socket.soTimeout = (until - System.currentTimeMillis()).toInt().coerceAtLeast(1)
                            try { socket.receive(p) } catch (_: SocketTimeoutException) { break }
                            try {
                                val addr = p.address
                                if (!addr.isSiteLocalAddress && !addr.isLinkLocalAddress) continue
                                val location = String(p.data, 0, p.length).lines()
                                    .firstOrNull { it.startsWith("location:", true) }?.substringAfter(':')?.trim() ?: continue
                                val host = addr.hostAddress!!
                                val camera = Sony(wifi, host)
                                val xml = camera.read(location)
                                camera.api = endpoint(host, xml)
                                return camera
                            } catch (_: Exception) { } // another UPnP device (Roku, media server) — keep listening
                        }
                    }
                }
            } finally { lock.release() }
            error("RX10 IV not found. Check Ctrl w/ Smartphone.")
        }
    }

    fun open(url: String) = (wifi.openConnection(URL(cameraUrl(host, url)), java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 3000
        readTimeout = 5000
        useCaches = false
    }

    private fun read(url: String, body: String? = null, timeout: Int = 5000): String {
        val c = open(url)
        try {
            if (body != null) {
                c.readTimeout = timeout
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                val bytes = body.toByteArray()
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            return c.inputStream.use {
                val bytes = it.readNBytes(524289)
                require(bytes.size <= 524288)
                String(bytes)
            }
        } finally { c.disconnect() }
    }

    fun call(method: String, vararg args: Any): JSONArray = rpc(method,"1.0",*args)
    private fun rpc(method: String, version: String, vararg args: Any): JSONArray {
        val json = JSONObject().put("method", method).put("params", JSONArray(args.toList()))
            .put("id", id.incrementAndGet()).put("version",version)
        val timeout = if (method in listOf("actTakePicture","awaitTakePicture","stopBulbShooting")) 75000 else 5500
        val response = JSONObject(read(api, json.toString(), timeout))
        response.optJSONArray("error")?.let { throw CameraError(it.optInt(0), method, it.optString(1)) }
        return response.getJSONArray("result")
    }

    fun refresh(): Set<String> {
        available = call("getAvailableApiList").getJSONArray(0).items().map { it.toString() }.toSet()
        return available
    }

    fun connect() {
        if ("startRecMode" in refresh()) {
            call("startRecMode")
            repeat(8) {
                Thread.sleep(350)
                if ("startLiveview" in refresh() || "actTakePicture" in available) return
            }
        }
    }

    private fun eventObjects(items: List<Any?>): List<JSONObject> = items.flatMap { el ->
        when (el) {
            is JSONObject -> listOf(el)
            is JSONArray -> el.items().filterIsInstance<JSONObject>()
            else -> emptyList()
        }
    }

    private fun takePictureUrl(list: List<JSONObject>): String? =
        list.firstOrNull { it.optString("type")=="takePicture" }?.optJSONArray("takePictureUrl")
            ?.optString(0)?.takeIf { it.startsWith("http://") }

    private fun recordShot(list: List<JSONObject>) {
        takePictureUrl(list)?.let { url ->
            tracker.changed(url)?.let { pendingShot = it }
        }
    }

    private var eventVersion = "1.3"
    fun events(): List<JSONObject> {
        if ("getEvent" !in available) return emptyList()
        val data = try { rpc("getEvent",eventVersion,false) } catch (e: CameraError) {
            if (eventVersion != "1.3") throw e
            eventVersion = "1.1"
            rpc("getEvent",eventVersion,false)
        }
        val list = eventObjects(data.items())
        recordShot(list)
        return list
    }
    fun readings(): Map<String,String> {
        val values = mutableMapOf<String,String>()
        for (obj in events()) {
            val type=obj.optString("type")
            val key=type.replaceFirstChar { it.uppercase() }
            val value=when(type) {
                "zoomInformation" -> obj.optString("zoomPosition")
                else -> obj.optString("current$key",obj.optString(type))
            }
            if (value.isNotBlank() && value.length < 45) values[key]=value
        }
        return values
    }
    fun configureTransfer(): String {
        if ("setPostviewImageSize" !in available || "getAvailablePostviewImageSize" !in available)
            return "Camera JPEG"
        val data=call("getAvailablePostviewImageSize")
        val original=data.optJSONArray(1)?.items()?.firstOrNull { it.toString().equals("Original",true) }
        if (original != null && data.optString(0)!=original.toString()) call("setPostviewImageSize",original)
        return original?.toString() ?: data.optString(0)
    }
    fun withFocus(auto: Boolean, active: () -> Boolean, shot: () -> String?): String? {
        if (!auto || !available.containsAll(listOf("actHalfPressShutter","cancelHalfPressShutter","getEvent")))
            return shot()
        val start=android.os.SystemClock.elapsedRealtime()
        return focusedShot({
            call("actHalfPressShutter")
        },{
            if (!active()) throw IOException("Focus cancelled")
            if (android.os.SystemClock.elapsedRealtime()-start > 5000) throw IOException("Focus timed out · Check subject distance")
            Thread.sleep(125)
            events().firstOrNull { it.optString("type")=="focusStatus" }?.optString("focusStatus")
        },{
            runCatching { call("cancelHalfPressShutter") }.onFailure { android.util.Log.w("RX10","Focus release failed",it) }
        },{
            if (!active()) throw IOException("Focus cancelled")
            shot()
        })
    }
    private var pendingShot: String? = null
    private val tracker = ShotTracker()

    // Polls getEvent readings until the predicate holds or the timeout passes.
    fun await(predicate: (Map<String,String>) -> Boolean, timeoutMs: Long = 6000): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val r = runCatching { readings() }.getOrNull()
            if (r != null && predicate(r)) return true
            Thread.sleep(200)
        }
        return false
    }
    fun baseline() {
        val list = runCatching { events() }.getOrNull()
        tracker.mark(list?.let { takePictureUrl(it) })
        pendingShot = null
    }
    fun nextPhoto(): String? {
        pendingShot?.let { pendingShot = null; return it }
        // A body-shutter photo is reported in one getEvent reply; record it before it clears.
        runCatching { recordShot(eventObjects(call("getEvent", false).items())) }
        return pendingShot.also { pendingShot = null }
    }

    // Never replay a shutter command, even if the reply is lost.
    fun capture(method: String = "actTakePicture"): String? {
        var request=method
        var waits=0
        lateinit var result: JSONArray
        while (true) {
            try { result=call(request); break } catch (e: CameraError) {
                if (e.code != 40403 || ++waits > 6) throw e
                request="awaitTakePicture"
                Thread.sleep(300)
            }
        }
        val urls = result.optJSONArray(0) ?: result
        urls.items().filterIsInstance<String>().firstOrNull { it.startsWith("http://") }?.let {
            tracker.mark(it)
            return it
        }
        if ("getEvent" in available) repeat(5) {
            Thread.sleep(300)
            nextPhoto()?.let { return it }
        }
        return null
    }
}
