package com.nuvio.app.features.plugins

import kotlin.test.Test
import kotlin.test.assertEquals

class ProviderLabTest {
    @Test
    fun rejectStandaloneImageOnly() {
        val data = ByteArray(72)
        "RIFF".encodeToByteArray().copyInto(data)
        data[4] = 64
        "WEBP".encodeToByteArray().copyInto(data, 8)
        assertEquals(true, labImageOnly(data, data.size))
        assertEquals(false, labImageOnly(data, 60))
    }

    @Test
    fun keepDistinctPlaybackRequests() {
        val first = PluginRuntimeResult("test", url = "https://example.org/movie.mp4",
            headers = mapOf("Cookie" to "first"))
        val second = first.copy(headers = mapOf("Cookie" to "second"))
        val unique = labDistinct(listOf(first, first, second))
        assertEquals(listOf(first, second), unique)
        assertEquals(listOf(second), unique - first)
    }

    @Test
    fun probeHeadersRespectRedirects() {
        val supplied = mapOf("Authorization" to "test", "Cookie" to "sample",
            "Range" to "bytes=0-", "User-Agent" to "example", "Invalid" to "a\nb")
        assertEquals(setOf("Authorization", "Cookie", "User-Agent"), labHeaders(supplied, true).keys)
        assertEquals(setOf("User-Agent"), labHeaders(supplied, false).keys)
    }
}
