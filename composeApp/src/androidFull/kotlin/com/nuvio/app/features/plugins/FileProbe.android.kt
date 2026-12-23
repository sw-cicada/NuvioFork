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

internal fun labHeaders(headers: Map<String, String>, sameOrigin: Boolean): Map<String, String> =
    headers.filter { (key, value) ->
        val name = key.lowercase()
        (sameOrigin || name in setOf("user-agent", "accept")) &&
            name !in setOf("host", "content-length", "connection", "transfer-encoding",
                "proxy-authorization", "proxy-connection", "range", "accept-encoding") &&
            key.matches(Regex("[A-Za-z0-9_-]+")) && '\r' !in value && '\n' !in value
    }

internal fun labImageOnly(bytes: ByteArray, n: Int): Boolean =
    n in 12..1024 && ((bytes.decodeToString(0,4) == "RIFF" &&
        bytes.decodeToString(8,12) == "WEBP" &&
        ByteBuffer.wrap(bytes,4,4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int == n-8) ||
        bytes.decodeToString(1,4) == "PNG" && bytes.decodeToString(n-8,n-4) == "IEND")

internal suspend fun checkLabFile(file: PluginRuntimeResult): Pair<String,Boolean> = withContext(Dispatchers.IO) {
    try {
        val original = URL(file.url)
        var target = original
        var sameOrigin = true
        var playlists = 0
        for (hop in 0..5) {
            require(target.protocol == "https" && target.userInfo == null)
            val c = target.openConnection() as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 4000
                c.readTimeout = 4000
                labHeaders(file.headers.orEmpty(), sameOrigin).forEach { (k,v) -> c.setRequestProperty(k,v) }
                c.setRequestProperty("Range","bytes=0-65535")
                c.setRequestProperty("Accept-Encoding","identity")
                val status = c.responseCode
                if (status in listOf(301,302,303,307,308)) {
                    val location = c.getHeaderField("Location") ?: return@withContext "Invalid redirect" to true
                    target = URL(target, location)
                    sameOrigin = sameOrigin && target.host.equals(original.host, true) &&
                        (if (target.port < 0) 443 else target.port) == (if (original.port < 0) 443 else original.port)
                    continue
                }
                if (status !in 200..299) return@withContext "Probe HTTP $status" to (status in listOf(401,403,404,410))
                if (c.contentType?.contains("text/html",true) == true) return@withContext "Skipped HTML response" to true
                val bytes = ByteArray(65536)
                var n = 0
                c.inputStream.use { input ->
                    while (n < bytes.size) {
                        val read = input.read(bytes,n,bytes.size-n)
                        if (read <= 0) break
                        n += read
                    }
                }
                if (n >= 7 && bytes.decodeToString(0,7) == "#EXTM3U") {
                    if (++playlists > 2) return@withContext "Nested playlist unverified" to false
                    val lines = bytes.decodeToString(0,n).lineSequence().map { it.trim() }.toList()
                    if (lines.any { it.startsWith("#EXT-X-KEY:") && !it.contains("METHOD=NONE") })
                        return@withContext "Protected playlist unverified" to false
                    val child = lines.firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                        ?: return@withContext "No playlist segment" to false
                    val next = URL(target, child)
                    if (next.protocol != "https" || next.userInfo != null ||
                        !next.host.equals(target.host, true) || next.port != target.port)
                        return@withContext "External playlist segment unverified" to false
                    target = next
                    continue
                }
                val seconds = labDuration(bytes,n)
                return@withContext when {
                    n == 0 -> "Empty file response" to true
                    labImageOnly(bytes,n) -> "Skipped still image" to true
                    playlists > 0 -> "Segment bytes received, playback unverified" to false
                    seconds != null && seconds < 120 -> "Skipped short clip ($seconds s)" to true
                    else -> (if (status == 206) "Range OK" else "Bytes received") +
                        (seconds?.let { " ($it s)" } ?: " • duration unknown") to false
                }
            } finally { c.disconnect() }
        }
        "Too many redirects" to false
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (_: Exception) { "File check unavailable" to false }
}
