package app.vplusstudio.browser

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.net.URLDecoder

/** Saves downloads to Downloads/Vplus Browser and keeps a short list of recent ones. */
object Downloads {
    data class Item(val name: String, val uri: Uri, val mime: String, val size: Long, val time: Long)

    val recent = ArrayList<Item>()

    suspend fun save(ctx: Context, response: WebResponse): Item = withContext(Dispatchers.IO) {
        val headers = response.headers.mapKeys { it.key.lowercase() }
        val mime = (headers["content-type"] ?: "application/octet-stream").substringBefore(';').trim()
            .ifEmpty { "application/octet-stream" }
        val name = fileName(headers["content-disposition"], response.uri, mime)
        val body = response.body ?: throw Exception("the site sent an empty download")
        var size = 0L
        val uri: Uri
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Vplus Browser")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw Exception("could not create the file in Downloads")
            resolver.openOutputStream(uri)!!.use { out -> body.use { size = it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } else {
            val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: ctx.filesDir
            val f = File(dir, name)
            f.outputStream().use { out -> body.use { size = it.copyTo(out) } }
            uri = Uri.fromFile(f)
        }
        val item = Item(name, uri, mime, size, System.currentTimeMillis())
        synchronized(recent) {
            recent.add(0, item)
            while (recent.size > 30) recent.removeAt(recent.size - 1)
        }
        item
    }

    private fun fileName(disposition: String?, url: String, mime: String): String {
        var name: String? = null
        if (disposition != null) {
            Regex("filename\\*\\s*=\\s*[^']*''([^;]+)", RegexOption.IGNORE_CASE).find(disposition)?.let {
                name = try { URLDecoder.decode(it.groupValues[1].trim('"'), "UTF-8") } catch (_: Exception) { null }
            }
            if (name == null) Regex("filename\\s*=\\s*\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(disposition)?.let {
                name = it.groupValues[1].trim()
            }
        }
        if (name.isNullOrBlank()) {
            name = try { Uri.parse(url).lastPathSegment } catch (_: Exception) { null }
            if (name.isNullOrBlank() || url.startsWith("blob:") || url.startsWith("data:")) name = "download"
        }
        var n = name!!.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").take(120)
        if (!n.contains('.')) {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)?.let { n += ".$it" }
        }
        return n
    }

    fun sizeText(b: Long): String = when {
        b >= 1024 * 1024 -> String.format("%.1f MB", b / 1048576.0)
        b >= 1024 -> String.format("%.0f KB", b / 1024.0)
        else -> "$b B"
    }
}
