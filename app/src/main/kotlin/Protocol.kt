package io.howardtechworks.rx10

import java.io.DataInputStream
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

fun cameraUrl(host: String, value: String): String {
    val uri = URI(value)
    require(uri.scheme == "http" && uri.host == host && uri.userInfo == null &&
        uri.rawAuthority == host + (if (uri.port == -1) "" else ":" + uri.port))
    return value
}

fun endpoint(host: String, xml: String): String {
    require(!xml.contains("<!DOCTYPE", true))
    val doc = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
    }.newDocumentBuilder().parse(xml.byteInputStream()).documentElement
    fun Element.field(name: String) = getElementsByTagNameNS("*", name).item(0)?.textContent?.trim().orEmpty()
    val model = doc.field("modelName") + " " + doc.field("friendlyName")
    require(Regex("""(?i)\bRX10(?:M4| IV)\b""").containsMatchIn(model)) { "Expected DSC-RX10M4" }
    val services = doc.getElementsByTagNameNS("*", "X_ScalarWebAPI_Service")
    for (i in 0 until services.length) {
        val service = services.item(i) as Element
        if (service.field("X_ScalarWebAPI_ServiceType") == "camera") {
            val base = service.field("X_ScalarWebAPI_ActionList_URL").trimEnd('/')
            return cameraUrl(host, if (base.endsWith("/camera")) base else "$base/camera")
        }
    }
    error("Camera service missing")
}

// Sony live view has an 8-byte common header, 128-byte payload header and padding.
fun DataInputStream.frame(): ByteArray {
    while (true) {
        require(readUnsignedByte() == 255)
        val type = readUnsignedByte()
        readFully(ByteArray(6))
        require(readInt() == 0x24356879)
        val size = (readUnsignedByte() shl 16) + readUnsignedShort()
        val pad = readUnsignedByte()
        require(size <= 4_194_304)
        readFully(ByteArray(120))
        val bytes = ByteArray(size)
        readFully(bytes)
        readFully(ByteArray(pad))
        if (type == 1) return bytes
    }
}

// A pre-existing camera event is never presented as the user's new photograph.
class ShotTracker {
    private var ready = false
    private var previous: String? = null
    fun mark(url: String?) {
        previous = url
        ready = true
    }
    fun changed(url: String?): String? {
        if (!ready) { mark(url); return null }
        if (url == null || previous == url) return null
        mark(url)
        return url
    }
}

/** Only the release is retried by the operator. Never send a second exposure. */
fun <T> focusedShot(press: () -> Unit, status: () -> String?, release: () -> Unit,
                    expose: () -> T): T {
    try {
        press()
        repeat(24) {
            val state = status()?.trim()?.lowercase()
            if (state == "focused" || state == "focused successfully") return expose()
            if (state?.contains("fail") == true) throw java.io.IOException("No focus lock · Check subject distance")
        }
        throw java.io.IOException("No focus lock · Try AF again or select Direct for manual focus")
    } finally { release() }
}
