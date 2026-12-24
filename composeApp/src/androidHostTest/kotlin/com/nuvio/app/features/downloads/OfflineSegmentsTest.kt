package com.nuvio.app.features.downloads

import android.media.MediaFormat
import android.net.Uri
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowMediaCodecList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], manifest = Config.NONE)
class OfflineSegmentsTest {
    @Test fun detectFormatsAndPlaceholders() {
        assertEquals(AdaptiveDownload.HLS, AdaptiveDownload.detect("https://example.org/A.M3U8?token=x", null, null))
        assertEquals(AdaptiveDownload.DASH, AdaptiveDownload.detect("https://example.org/movie", "dash", null))
        assertEquals(null, AdaptiveDownload.detect("https://example.org/file.mp4?path=foo.mpd", null, null))
        assertTrue(OfflineSegments.invalidSegment("", "RIFF0000WEBP".encodeToByteArray()))
        assertFalse(OfflineSegments.invalidSegment("video/mp2t", ByteArray(12)))
    }

    // The fixtures exercise transfer and cache integrity. These bytes are not a video decoder test.
    @Test fun resumeAfterFailedSegmentThenReadWithoutServer() {
        val format = MediaFormat.createVideoFormat("video/avc", 640, 480)
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(format).setIsEncoder(false).setColorFormats(intArrayOf(19)).build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder()
            .setName("OMX.google.h264.decoder").setIsEncoder(false).setCapabilities(caps).build())
        for (kind in AdaptiveDownload.entries) exercise(kind)
    }

    private fun exercise(kind: AdaptiveDownload) {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.filesDir, "downloads")
        val master = if (kind == AdaptiveDownload.HLS) "master.m3u8" else "master.mpd"
        val requests = ConcurrentHashMap<String, Int>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.removePrefix("/")
                val count = requests.merge(path, 1, Int::plus)
                if (path == "part2" && count == 1) return MockResponse().setResponseCode(503)
                return MockResponse().setBody(when (path) {
                    "master.m3u8" -> """#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=200000,RESOLUTION=320x240,CODECS="avc1.42c00d"
video.m3u8
"""
                    "video.m3u8" -> """#EXTM3U
#EXT-X-TARGETDURATION:2
#EXT-X-PLAYLIST-TYPE:VOD
#EXTINF:2,
part1
#EXTINF:2,
part2
#EXT-X-ENDLIST
"""
                    "master.mpd" -> """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static"
                        mediaPresentationDuration="PT4S" minBufferTime="PT1S">
                        <Period start="PT0S"><AdaptationSet contentType="video">
                        <Representation id="0" mimeType="video/mp4" codecs="avc1.42c00b"
                        bandwidth="200000" width="320" height="240">
                        <SegmentTemplate timescale="1" duration="2" media="part${'$'}Number${'$'}" startNumber="1"/>
                        </Representation></AdaptationSet></Period></MPD>"""
                    else -> "test bytes for $path"
                })
            }
        }
        server.start()
        val url = server.url("/$master").toString()
        val item = downloadItem(url).copy(fileName = "test" + kind.suffix)
        val client = OkHttpClient()
        fun runTransfer(): File {
            val job = CoroutineScope(Dispatchers.IO).async {
                OfflineSegments.download(context, item, kind, dir, client) { _, _ -> }
            }
            try {
                repeat(800) {
                    if (job.isCompleted) return runBlocking { job.await() }
                    ShadowLooper.getShadowMainLooper().idle()
                    Thread.sleep(25)
                }
                error("Timed out")
            } finally {
                job.cancel()
            }
        }
        val marker = File(dir, item.fileName)
        server.use {
            assertFailsWith<IOException> { runTransfer() }
            assertTrue(runTransfer().renameTo(marker))
            assertEquals(1, requests["part1"])
            assertEquals(2, requests["part2"])
        }
        val playback = OfflineSegments.open(context, marker.toURI().toString())
        val source = playback.factory.createDataSource()
        try {
            source.open(DataSpec(Uri.parse(url.substringBeforeLast('/') + "/part2")))
            assertEquals("test bytes for part2", DataSourceUtil.readToEnd(source).decodeToString())
        } finally {
            source.close()
            OfflineSegments.remove(context, item.fileName)
            marker.delete()
        }
        assertEquals(0L, OfflineSegments.size(context, item.fileName))
    }
}
