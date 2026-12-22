package com.nuvio.app.features.plugins

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URL
import java.net.HttpURLConnection
import java.nio.ByteBuffer

@Composable
internal fun labShare(): (String) -> Unit {
    val context = LocalContext.current
    return { report ->
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,report)
        context.startActivity(Intent.createChooser(send,"Share test report"))
    }
}

// Read only complete ISO BMFF boxes from the start of an MP4. Never infer duration from file size.
internal fun labDuration(bytes: ByteArray, count: Int): Long? {
    val b = ByteBuffer.wrap(bytes,0,count)
    var pos = 0
    var inside = false
    var end = count
    while (pos+8 <= end) {
        val size = b.getInt(pos)
        if (size < 8) return null
        val type = b.getInt(pos+4)
        if (!inside && type == 0x6d6f6f76) {
            inside = true
            end = pos + minOf(size, end-pos)
            pos += 8
            continue
        }
        if (size > end-pos) return null
        if (inside && type == 0x6d766864 && size >= 28) {
            val v = b.get(pos+8).toInt()
            if (v !in 0..1 || (v == 1 && size < 40)) return null
            val off = pos + if (v == 1) 28 else 20
            val scale = b.getInt(off)
            val duration = if (v == 1) b.getLong(off+4) else b.getInt(off+4).toLong()
            return if (scale > 0 && duration > 0) duration / scale else null
        }
        pos += size
    }
    return null
}

internal suspend fun checkLabFile(file: PluginRuntimeResult): Pair<String,Boolean> = withContext(Dispatchers.IO) {
    try {
        val c = URL(file.url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 4000
            c.readTimeout = 4000
            file.headers.orEmpty().forEach { (k,v) ->
                if (k.lowercase() in listOf("user-agent","referer","origin","accept")) c.setRequestProperty(k,v)
            }
            c.setRequestProperty("Range","bytes=0-65535")
            c.setRequestProperty("Accept-Encoding","identity")
            val status = c.responseCode
            when {
                status !in 200..299 -> "First file HTTP $status" to false
                c.contentType?.contains("text/html",true) == true -> "Skipped HTML response" to true
                else -> {
                    val bytes = ByteArray(65536)
                    var n = 0
                    c.inputStream.use { input ->
                        while (n < bytes.size) {
                            val read = input.read(bytes,n,bytes.size-n)
                            if (read <= 0) break
                            n += read
                        }
                    }
                    val seconds = labDuration(bytes,n)
                    when {
                        n == 0 -> "Empty file response" to true
                        seconds != null && seconds < 120 -> "Skipped short clip ($seconds s)" to true
                        else -> (if (status == 206) "Range OK" else "Bytes received") +
                            (seconds?.let { " ($it s)" } ?: " • duration unknown") to false
                    }
                }
            }
        } finally { c.disconnect() }
    } catch (_: Exception) { "File check unavailable" to false }
}
