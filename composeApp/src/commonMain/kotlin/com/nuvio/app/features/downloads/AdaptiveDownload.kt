package com.nuvio.app.features.downloads

/** The local file holds the selected tracks. Media bytes live in Media3's private cache. */
internal enum class AdaptiveDownload(val suffix: String) {
    HLS(".nuviohls"), DASH(".nuviodash");

    companion object {
        fun fromFile(name: String) = entries.firstOrNull { name.endsWith(it.suffix) }

        fun detect(url: String, type: String?, responseHeaders: Map<String, String>?): AdaptiveDownload? {
            val path = url.substringBefore('#').substringBefore('?').lowercase()
            val contentType = responseHeaders?.entries?.firstOrNull { it.key.equals("Content-Type", true) }
                ?.value?.substringBefore(';')?.trim()?.lowercase()
            return when {
                path.endsWith(".m3u8") -> HLS
                path.endsWith(".mpd") -> DASH
                type?.lowercase() in listOf("hls", "m3u8") ||
                    contentType in listOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "audio/mpegurl") -> HLS
                type?.lowercase() in listOf("dash", "mpd") || contentType == "application/dash+xml" -> DASH
                else -> null
            }
        }
    }
}
