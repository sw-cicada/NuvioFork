package com.nuvio.app.features.streams

import com.nuvio.app.features.addons.fetchAddonResponseText
import com.nuvio.app.features.servers.ServerStreamSource
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Match locally before sending a request. Each provider joins Nuvio's existing search session. */
internal interface BuiltInVideoProvider {
    val id: String
    val name: String
    fun matches(type: String, videoId: String): Boolean
    suspend fun resolve(videoId: String, refresh: Boolean): List<StreamItem>
}

internal object BuiltInVideoSources {
    private val providers = listOf<BuiltInVideoProvider>(BlenderFilms, CommonsClassics)

    fun supports(type: String, videoId: String) = providers.any { it.matches(type, videoId) }

    fun sources(type: String, videoId: String, refresh: Boolean): List<ServerStreamSource> =
        providers.filter { it.matches(type, videoId) }.map { provider ->
            ServerStreamSource(provider.id, provider.name, preferred = false) {
                withTimeoutOrNull(8_000L) { provider.resolve(videoId, refresh) }.orEmpty()
            }
        }
}

internal object BlenderFilms : BuiltInVideoProvider {
    override val id = "builtin:blender-open-movies"
    override val name = "Blender Studio"
    private const val host = "https://video.blender.org"
    private val json = Json { ignoreUnknownKeys = true }

    private data class Film(val imdb: String, val tmdb: Int, val number: Int, val uuid: String, val seconds: Int)

    // Studio uploads only. Alternative edits and making-of videos have different UUIDs.
    private val films = listOf(
        Film("tt0807840", 9761, 55, "cccc3e60-0291-4ecc-aa56-39b2e2c7d0d5", 654), // Elephants Dream
        Film("tt1254207", 10378, 54, "bf1f3fb5-b119-4f9f-9930-8e20e892b898", 596), // Big Buck Bunny
        Film("tt1727587", 45745, 52, "0eb052d0-fd51-43e6-aa33-ecdbf77a5d40", 888), // Sintel
        Film("tt2285752", 133701, 53, "8533ea43-4271-4a57-9694-e9d0b35e1aa1", 734), // Tears of Steel
        Film("tt4957236", 358332, 50, "f507dfdc-e73e-45a4-9778-d758cbe1ce96", 730), // Cosmos Laundromat
    )

    private fun film(videoId: String) = films.firstOrNull {
        videoId == it.imdb || videoId == "tmdb:${it.tmdb}" || videoId == "imdb:${it.imdb}"
    }

    override fun matches(type: String, videoId: String) = type == "movie" && film(videoId) != null

    override suspend fun resolve(videoId: String, refresh: Boolean): List<StreamItem> {
        val movie = film(videoId) ?: return emptyList()
        return parse(videoId, fetchAddonResponseText("$host/api/v1/videos/${movie.number}", refresh))
    }

    @Serializable private data class Channel(val name: String)
    @Serializable private data class Resolution(val id: Int)
    @Serializable private data class VideoFile(
        val resolution: Resolution, val size: Long, val fileUrl: String,
        val hasAudio: Boolean = false, val hasVideo: Boolean = false,
    )
    @Serializable private data class Upload(
        val uuid: String, val duration: Int, val channel: Channel,
        val downloadEnabled: Boolean = false, val files: List<VideoFile> = emptyList(),
    )

    internal fun parse(videoId: String, body: String): List<StreamItem> {
        val movie = film(videoId) ?: return emptyList()
        val upload = try {
            json.decodeFromString<Upload>(body)
        } catch (_: IllegalArgumentException) {
            return emptyList()
        }
        if (!upload.downloadEnabled || upload.uuid != movie.uuid ||
            upload.channel.name != "blender_open_movies" || upload.duration != movie.seconds
        ) return emptyList()

        // Prefer a moderate mobile size while retaining smaller and higher quality choices.
        return upload.files.filter { file ->
            file.hasVideo && file.hasAudio && file.size > 0 && file.resolution.id > 0 &&
                file.fileUrl == "$host/object-storage/web_videos/${movie.uuid}-${file.resolution.id}.mp4"
        }.distinctBy { it.fileUrl }.sortedWith(
            compareBy<VideoFile> { it.resolution.id != 480 }.thenBy { it.size }
        ).map { file ->
            val quality = "${file.resolution.id}p"
            val label = "$quality • ${(file.size + 500_000) / 1_000_000} MB"
            StreamItem(
                name = "$name $quality", title = label, description = label, url = file.fileUrl,
                addonId = id, addonName = name, sourceName = name,
                behaviorHints = StreamBehaviorHints(
                    filename = file.fileUrl.substringAfterLast('/'), videoSize = file.size,
                ),
            )
        }
    }
}

/** Reviewed editions only. Never choose an unrelated upload by title similarity. */
internal object CommonsClassics : BuiltInVideoProvider {
    override val id = "builtin:commons-classics"
    override val name = "Wikimedia Commons"

    // George A. Romero, Night of the Living Dead (1968), 95m53s.
    // https://commons.wikimedia.org/wiki/File:Night_of_the_Living_Dead_(1968).webm
    private const val original = "Night_of_the_Living_Dead_%281968%29.webm"
    private const val base = "https://upload.wikimedia.org/wikipedia/commons/transcoded/2/24/$original/$original"
    private val editions = listOf(240 to 183773262L, 480 to 528721638L, 1080 to 2059201981L)

    override fun matches(type: String, videoId: String) = type == "movie" &&
        videoId in setOf("tt0063350", "imdb:tt0063350", "tmdb:10331")

    override suspend fun resolve(videoId: String, refresh: Boolean): List<StreamItem> {
        if (!matches("movie", videoId)) return emptyList()
        return editions.map { (height, bytes) ->
            val label = "${height}p • ~${(bytes + 500000) / 1000000} MB"
            StreamItem(
                name = "$name ${height}p", title = label, description = label,
                url = "$base.${height}p.vp9.webm", addonId = id, addonName = name, sourceName = name,
                behaviorHints = StreamBehaviorHints(
                    filename = "Night of the Living Dead (1968) ${height}p.webm", videoSize = bytes,
                ),
            )
        }
    }
}
