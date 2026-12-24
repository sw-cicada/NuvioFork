package com.nuvio.app.features.streams

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BuiltInVideoSourcesTest {
    private val uuid = "0eb052d0-fd51-43e6-aa33-ecdbf77a5d40"
    private fun file(p: Int) = """{"resolution":{"id":$p},"size":${p*100000},
        "fileUrl":"https://video.blender.org/object-storage/web_videos/$uuid-$p.mp4",
        "hasVideo":true,"hasAudio":true}"""
    private val body = """{"uuid":"$uuid","channel":{"name":"blender_open_movies"},
        "duration":888,"downloadEnabled":true,"files":[${file(720)},${file(480)},${file(480)}]}"""

    @Test fun onlyExactMovieIdsMatch() {
        assertTrue(BuiltInVideoSources.supports("movie", "tt1727587"))
        assertTrue(BuiltInVideoSources.supports("movie", "tmdb:45745"))
        assertFalse(BuiltInVideoSources.supports("series", "tt1727587"))
        assertFalse(BuiltInVideoSources.supports("movie", "tt1727587:1:1"))
        assertFalse(BuiltInVideoSources.supports("movie", "tt0133093"))
        assertTrue(BuiltInVideoSources.supports("movie", "tt0063350"))
        assertTrue(BuiltInVideoSources.supports("movie", "tmdb:10331"))
        assertFalse(BuiltInVideoSources.supports("series", "tt0063350"))
    }

    @Test fun keepsDistinctQualitiesWithMobileChoiceFirst() {
        val streams = BlenderFilms.parse("tt1727587", body)
        assertEquals(listOf(48000000L, 72000000L), streams.map { it.behaviorHints.videoSize })
        assertTrue(streams.all { it.playableDirectUrl?.endsWith(".mp4") == true })
    }

    @Test fun rejectsWrongFilmAndUnusableFiles() {
        assertTrue(BlenderFilms.parse("tt1254207", body).isEmpty())
        for (bad in listOf("{}", body.replace("888","22"), body.replace("true","false"),
            body.replace("blender_open_movies","unknown"), body.replace("video.blender.org","example.org"),
            body.replace("\"hasAudio\":true","\"hasAudio\":false"),
            body.replace("\"downloadEnabled\":true","\"downloadEnabled\":false"))) {
            assertTrue(BlenderFilms.parse("tt1727587", bad).isEmpty())
        }
    }
}
