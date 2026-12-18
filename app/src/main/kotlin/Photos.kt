package io.howardtechworks.rx10

import android.content.*
import android.graphics.*
import android.provider.MediaStore
import android.net.Uri
import java.io.*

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

    @Synchronized fun save(file: File): Uri {
        stored(file)?.let { return it }
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/RX10 IV")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { out -> file.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            check(resolver.update(uri, values, null, null) == 1)
            saved.edit().putString(file.name, uri.toString()).apply()
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }
}
