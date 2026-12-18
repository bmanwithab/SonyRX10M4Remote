package io.howardtechworks.rx10

import android.Manifest
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ExifInterface
import android.os.Looper
import android.provider.MediaStore
import android.net.Uri
import java.io.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Review paging stays inside the gallery list: null at either edge.
fun pageTarget(index: Int, delta: Int, size: Int): Int? =
    (index + delta).takeIf { index in 0 until size && it in 0 until size }

// Phone location for the saved photo: a fresh fix when possible, else a recent last-known.
fun phoneLocation(context: Context, timeout: Long = 5000): Location? {
    if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
        context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
    val manager = context.getSystemService(LocationManager::class.java) ?: return null
    val providers = runCatching { manager.getProviders(true) }.getOrDefault(emptyList())
    val fresh = 30 * 60 * 1000L
    fun lastKnown() = providers.mapNotNull { p -> runCatching { manager.getLastKnownLocation(p) }.getOrNull() }
        .filter { System.currentTimeMillis() - it.time < fresh }.maxByOrNull { it.time }
    lastKnown()?.takeIf { System.currentTimeMillis() - it.time < 2 * 60 * 1000 }?.let { return it }
    val asked = providers.filter { it == LocationManager.GPS_PROVIDER || it == LocationManager.NETWORK_PROVIDER }
    if (asked.isEmpty()) return lastKnown()
    val latch = CountDownLatch(1)
    var fix: Location? = null
    val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            synchronized(latch) { if (fix == null) { fix = location; latch.countDown() } }
        }
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }
    return try {
        asked.forEach { runCatching { manager.requestLocationUpdates(it, 0L, 0f, listener, Looper.getMainLooper()) } }
        latch.await(timeout, TimeUnit.MILLISECONDS)
        synchronized(latch) { fix } ?: lastKnown()
    } catch (_: Exception) {
        lastKnown()
    } finally {
        runCatching { manager.removeUpdates(listener) }
    }
}

// EXIF GPS wants degrees, minutes, seconds as rationals.
fun gpsDms(value: Double): String {
    val a = kotlin.math.abs(value)
    var d = a.toInt()
    val minutes = (a - d) * 60
    var m = minutes.toInt()
    var s = ((minutes - m) * 60 * 10000).toInt()
    if (s >= 600000) { s -= 600000; m++; if (m >= 60) { m -= 60; d++ } }
    return "$d/1,$m/1,$s/10000"
}

class Photos(private val context: Context) {
    private val directory = File(context.cacheDir, "review").apply { mkdirs() }
    private val saved = context.getSharedPreferences("saved", 0)

    fun list() = directory.listFiles().orEmpty().filter { it.extension == "jpg" }.sortedByDescending { it.name }

    fun fetch(camera: Sony, url: String, progress: (Int) -> Unit): File {
        val tmp = File.createTempFile("incoming", ".part", directory)
        val connection = camera.open(url)
        try {
            connection.readTimeout = 15000
            val length = connection.contentLengthLong
            val limit = 64L * 1024 * 1024
            require(length <= limit)
            var total = 0L
            connection.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    val buffer = ByteArray(65536)
                    var percent = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= limit)
                        output.write(buffer, 0, count)
                        if (length > 0 && total * 100 / length >= percent + 5) {
                            percent = (total * 100 / length).toInt()
                            progress(percent)
                        }
                    }
                }
            }
            require(length < 0 || length == total) { "Incomplete image" }
            val info = bounds(tmp)
            require(info.outMimeType == "image/jpeg" && info.outWidth > 0 && info.outHeight > 0) { "No JPEG received" }
            val file = File(directory, "RX10_${System.currentTimeMillis()}.jpg")
            check(tmp.renameTo(file))
            list().drop(24).forEach { if (it.delete()) saved.edit().remove(it.name).apply() }
            return file
        } finally {
            connection.disconnect()
            tmp.delete()
        }
    }

    fun bounds(file: File) = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
        BitmapFactory.decodeFile(file.path, this)
    }

    fun decode(file: File, edge: Int): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
        val longest = maxOf(info.size.width, info.size.height)
        if (longest > edge) decoder.setTargetSize(
            (info.size.width * edge / longest).coerceAtLeast(1),
            (info.size.height * edge / longest).coerceAtLeast(1))
    }

    fun stored(file: File): Uri? = saved.getString(file.name, null)?.let(Uri::parse)

    @Synchronized fun save(file: File, location: Location? = null): Uri {
        stored(file)?.let { return it }
        val tagged = location?.let { runCatching { tag(file, it) }.getOrNull() }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RX10 IV")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { out -> (tagged ?: file).inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
            saved.edit().putString(file.name, uri.toString()).apply()
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        } finally {
            tagged?.delete()
        }
    }

    // Copies the JPEG so the cached original stays untouched, then writes the phone's GPS into its EXIF.
    private fun tag(file: File, location: Location): File {
        val tmp = File.createTempFile("tagged", ".jpg", context.cacheDir)
        try {
            file.copyTo(tmp, overwrite = true)
            ExifInterface(tmp.path).apply {
                setAttribute(ExifInterface.TAG_GPS_LATITUDE, gpsDms(location.latitude))
                setAttribute(ExifInterface.TAG_GPS_LATITUDE_REF, if (location.latitude >= 0) "N" else "S")
                setAttribute(ExifInterface.TAG_GPS_LONGITUDE, gpsDms(location.longitude))
                setAttribute(ExifInterface.TAG_GPS_LONGITUDE_REF, if (location.longitude >= 0) "E" else "W")
                if (location.hasAltitude()) {
                    setAttribute(ExifInterface.TAG_GPS_ALTITUDE, "${kotlin.math.round(kotlin.math.abs(location.altitude) * 1000)}/1000")
                    setAttribute(ExifInterface.TAG_GPS_ALTITUDE_REF, if (location.altitude >= 0) "0" else "1")
                }
                saveAttributes()
            }
            return tmp
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }
}
