package com.nuvio.app.features.downloads

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.dash.offline.DashDownloader
import androidx.media3.exoplayer.hls.offline.HlsDownloader
import androidx.media3.exoplayer.offline.DownloadHelper
import androidx.media3.exoplayer.offline.Downloader
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

/** Separate from the evictable playback cache. Keys are private to a single queued download. */
internal object OfflineSegments {
    private var instance: SimpleCache? = null

    @Synchronized private fun cache(context: Context): SimpleCache = instance ?: SimpleCache(
        File(context.noBackupFilesDir, "offline-segments"),
        NoOpCacheEvictor(),
        StandaloneDatabaseProvider(context.applicationContext),
    ).also { instance = it }

    private fun prefix(file: String) = android.util.Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(file.toByteArray()), android.util.Base64.NO_WRAP,
    ) + ":"

    private fun factory(context: Context, file: String, upstream: DataSource.Factory?): CacheDataSource.Factory {
        val scope = prefix(file)
        return CacheDataSource.Factory().setCache(cache(context))
            .setCacheKeyFactory { spec -> scope + (spec.key ?: spec.uri.toString()) }
            .setUpstreamDataSourceFactory(upstream)
            .setFlags(CacheDataSource.FLAG_BLOCK_ON_CACHE)
    }

    fun remove(context: Context, file: String) {
        val scope = prefix(file)
        val store = cache(context)
        store.keys.filter { it.startsWith(scope) }.forEach(store::removeResource)
    }

    fun size(context: Context, file: String): Long {
        val scope = prefix(file)
        val store = cache(context)
        return store.keys.filter { it.startsWith(scope) }.sumOf { key ->
            store.getCachedSpans(key).sumOf { it.length }
        }
    }

    private fun media(url: String, type: AdaptiveDownload, keys: List<StreamKey>) =
        MediaItem.Builder().setUri(url).setStreamKeys(keys)
            .setMimeType(if (type == AdaptiveDownload.HLS) MimeTypes.APPLICATION_M3U8 else MimeTypes.APPLICATION_MPD)
            .build()

    private suspend fun select(
        context: Context, item: MediaItem, upstream: DataSource.Factory,
    ): List<StreamKey> = withContext(Dispatchers.Main.immediate) {
        val params = DownloadHelper.DEFAULT_TRACK_SELECTOR_PARAMETERS.buildUpon()
            .setMaxVideoSize(854, 480)
            .setForceHighestSupportedBitrate(true)
            .build()
        val helper = DownloadHelper.Factory().setDataSourceFactory(upstream)
            .setRenderersFactory(DefaultRenderersFactory(context.applicationContext))
            .setTrackSelectionParameters(params).create(item)
        try {
            withTimeoutOrNull(45_000L) {
                suspendCancellableCoroutine<Unit> { ready ->
                    helper.prepare(object : DownloadHelper.Callback {
                        override fun onPrepared(helper: DownloadHelper, tracksInfoAvailable: Boolean) {
                            if (tracksInfoAvailable) ready.resume(Unit)
                            else ready.resumeWithException(IllegalStateException("Missing video track information"))
                        }
                        override fun onPrepareError(helper: DownloadHelper, e: IOException) = ready.resumeWithException(e)
                    })
                }
            } ?: throw IOException("Timed out reading the video playlist")
            check(helper.periodCount > 0) { "Empty playlist" }
            for (period in 0 until helper.periodCount) {
                val info = helper.getMappedTrackInfo(period)
                var hasVideo = false
                for (renderer in 0 until info.rendererCount) {
                    for (selection in helper.getTrackSelections(period, renderer)) {
                        for (i in 0 until selection.length()) {
                            val format = selection.getFormat(i)
                            check(format.drmInitData == null) { "Protected downloads are unsupported" }
                            if (info.getRendererType(renderer) == C.TRACK_TYPE_VIDEO) hasVideo = true
                        }
                    }
                }
                check(hasVideo) { "No supported video track" }
            }
            helper.getDownloadRequest(null).streamKeys.also {
                check(it.isNotEmpty()) { "No offline tracks selected" }
            }
        } finally {
            helper.release()
        }
    }

    private fun network(item: DownloadItem, client: OkHttpClient): DataSource.Factory {
        val origin = item.sourceUrl.toHttpUrl()
        val scoped = client.newBuilder().followSslRedirects(false).addNetworkInterceptor { chain ->
            val request = chain.request()
            val url = request.url
            if (origin.isHttps && !url.isHttps) throw IOException("Insecure segment URL")
            val builder = request.newBuilder()
            if (url.scheme == origin.scheme && url.host == origin.host && url.port == origin.port) {
                for ((key, value) in item.sourceHeaders) {
                    if (key.lowercase() !in setOf("host", "range", "if-range", "content-length",
                            "transfer-encoding", "accept-encoding", "connection", "proxy-authorization")) {
                        builder.header(key, value)
                    }
                }
            }
            val response = chain.proceed(builder.build())
            try {
                if (response.isSuccessful) {
                    val mime = response.header("Content-Type").orEmpty().lowercase()
                    if (invalidSegment(mime, response.peekBody(12).bytes())) {
                        throw IOException("Video source returned a placeholder")
                    }
                }
                response
            } catch (e: Exception) {
                response.close()
                throw e
            }
        }.build()
        return OkHttpDataSource.Factory(scoped)
    }

    internal fun invalidSegment(mime: String, head: ByteArray): Boolean =
        mime.startsWith("text/html") || mime.startsWith("image/") ||
            (head.size >= 12 && head.decodeToString(0, 4) == "RIFF" && head.decodeToString(8, 12) == "WEBP")

    suspend fun download(
        context: Context, item: DownloadItem, type: AdaptiveDownload, directory: File,
        client: OkHttpClient, progress: (Long, Long?) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val file = item.fileName
        require(File(file).name == file && AdaptiveDownload.fromFile(file) == type)
        check(directory.isDirectory || directory.mkdirs())
        val upstream = network(item, client)
        val source = factory(context, file, upstream)
        val keys = select(context, media(item.sourceUrl, type, emptyList()), source)
        val selected = media(item.sourceUrl, type, keys)
        val downloader: Downloader = when (type) {
            AdaptiveDownload.HLS -> HlsDownloader.Factory(source).create(selected)
            AdaptiveDownload.DASH -> DashDownloader.Factory(source).create(selected)
        }
        try {
            runInterruptible {
                downloader.download { total, bytes, _ -> progress(bytes, total.takeIf { it > 0 }) }
            }
        } finally {
            downloader.cancel()
        }
        currentCoroutineContext().ensureActive()
        File(directory, "$file.part").also { marker ->
            DataOutputStream(marker.outputStream().buffered()).use { out ->
                out.writeUTF(item.sourceUrl)
                out.writeInt(keys.size)
                keys.forEach { key ->
                    out.writeInt(key.periodIndex)
                    out.writeInt(key.groupIndex)
                    out.writeInt(key.streamIndex)
                }
            }
        }
    }

    data class Playback(val item: MediaItem, val factory: DataSource.Factory)

    fun isOffline(url: String) = url.startsWith("file:") && AdaptiveDownload.fromFile(url) != null

    // No upstream factory. A missing segment must fail locally rather than spend mobile data.
    fun open(context: Context, url: String): Playback {
        val file = File(URI(url))
        require(file.canonicalFile.parentFile == File(context.filesDir, "downloads").canonicalFile)
        val type = requireNotNull(AdaptiveDownload.fromFile(file.name))
        return DataInputStream(file.inputStream().buffered()).use { input ->
            val original = input.readUTF()
            val count = input.readInt()
            require(count in 1..100_000)
            val keys = List(count) { StreamKey(input.readInt(), input.readInt(), input.readInt()) }
            Playback(media(original, type, keys), factory(context, file.name, null))
        }
    }
}
