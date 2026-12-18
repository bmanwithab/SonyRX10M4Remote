package io.howardtechworks.rx10

import android.content.Context
import android.net.*
import android.net.wifi.WifiManager
import org.json.*
import java.net.*
import java.io.*
import java.util.concurrent.atomic.AtomicInteger

class CameraError(val code: Int, method: String, detail: String) :
    IOException("$method · $detail ($code)")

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
                        val p = DatagramPacket(ByteArray(8192), 8192)
                        try { socket.receive(p) } catch (_: SocketTimeoutException) { return@repeat }
                        val addr = p.address
                        if (!addr.isSiteLocalAddress && !addr.isLinkLocalAddress) return@repeat
                        val location = String(p.data, 0, p.length).lines()
                            .firstOrNull { it.startsWith("location:", true) }?.substringAfter(':')?.trim() ?: return@repeat
                        val host = addr.hostAddress!!
                        val camera = Sony(wifi, host)
                        val xml = camera.read(location)
                        camera.api = endpoint(host, xml)
                        return camera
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

    fun call(method: String, vararg args: Any): JSONArray {
        val json = JSONObject().put("method", method).put("params", JSONArray(args.toList()))
            .put("id", id.incrementAndGet()).put("version", "1.0")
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

    private fun recent(): String? {
        if ("getEvent" !in available) return null
        return call("getEvent", false).items().filterIsInstance<JSONObject>()
            .firstOrNull { it.optString("type") == "takePicture" }
            ?.optJSONArray("takePictureUrl")?.optString(0)?.takeIf { it.startsWith("http://") }
    }

    private val tracker = ShotTracker()
    fun baseline() { runCatching { tracker.mark(recent()) } }
    fun nextPhoto(): String? = tracker.changed(recent())

    // Never replay a shutter command, even if the reply is lost.
    fun capture(method: String = "actTakePicture"): String? {
        val result = try { call(method) } catch (e: CameraError) {
            if (e.code != 40403) throw e
            call("awaitTakePicture")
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
