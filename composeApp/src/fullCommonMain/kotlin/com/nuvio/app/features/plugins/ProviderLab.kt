package com.nuvio.app.features.plugins

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.*
import com.nuvio.app.features.addons.httpGetText
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.player.PlayerLaunch
import com.nuvio.app.features.plugins.runtime.PluginRuntime
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.streams.toStreamItem
import kotlinx.coroutines.*
import kotlin.time.TimeSource

private const val repo = "https://raw.githubusercontent.com/NuvioPlugin/All-in-One-Nuvio/3f09a6ff4360498895e622877af7a32212f75038"
private val choices = listOf("MovieBox", "1Shows", "AnimePahe", "ShowBox", "Open film")
private data class Sample(val name: String, val id: String, val season: Int? = null, val episode: Int? = null)
private val titles = listOf(Sample("Sintel", "45745"), Sample("The Matrix", "603"),
    Sample("Breaking Bad S1 E1", "1396", 1, 1), Sample("Attack on Titan S1 E1", "1429", 1, 1))

@Composable
internal fun ProviderLab(installed: List<PluginScraper>) {
    val scope = rememberCoroutineScope()
    val play = LocalTestPlayer.current
    var provider by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("MovieBox") }
    var sampleIndex by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(1) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<PluginRuntimeResult>>(emptyList()) }
    val sample = titles[sampleIndex]
    val type = if (sample.season == null) "movie" else "tv"
    val slug = provider.lowercase()
    val providerId = "lab-$slug"
    val custom = installed.firstOrNull { it.name == provider && it.enabled }
    val options = (choices + installed.filter { it.enabled }.map { it.name }).distinct()
    val titleId = "lab:" + providerId + ":" + type + ":" + sample.id
    NuvioSectionLabel("Provider test")
    NuvioSurfaceCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            LabMenu("Source", provider, options, !busy) {
                provider = it
                if (it == "Open film") sampleIndex = 0
                status = ""
                results = emptyList()
            }
            LabMenu("Title", sample.name, titles.map { it.name }, !busy && provider != "Open film") { name ->
                sampleIndex = titles.indexOfFirst { it.name == name }
                status = ""
                results = emptyList()
            }
            Text(if (provider == "Open film") "Internet Archive • Blender Foundation • CC BY 3.0"
                else "Runs a third-party provider on this phone. Search time excludes playback.",
                style = MaterialTheme.typography.bodySmall)
            NuvioPrimaryButton(text = if (busy) "Finding sources…" else "Test provider", enabled = !busy) {
                busy = true
                results = emptyList()
                status = ""
                scope.launch {
                    val start = TimeSource.Monotonic.markNow()
                    try {
                        val found = withTimeout(35000L) {
                            if (provider == "Open film") listOf(
                                PluginRuntimeResult("Sintel", url = "https://archive.org/download/Sintel/sintel-2048-stereo_512kb.mp4", size = "73.8 MB"),
                                PluginRuntimeResult("Sintel", url = "https://archive.org/download/Sintel/sintel-2048-stereo.mp4", size = "269.6 MB"),
                            ) else {
                                val code = custom?.code ?: withContext(Dispatchers.Default) {
                                    httpGetText(repo + "/providers/" + slug + ".js")
                                }
                                PluginRuntime.executePlugin(code, sample.id, type, sample.season, sample.episode,
                                    custom?.id ?: providerId, respectSearchPause = false)
                            }
                        }
                        results = found.filter { it.url.startsWith("https://") }.distinctBy { it.url }
                        status = if (provider == "Open film") "Select a file to test connectivity"
                            else "${results.size} HTTPS links • ${start.elapsedNow().inWholeMilliseconds} ms"
                    } catch (_: TimeoutCancellationException) {
                        status = "Timed out after 35 seconds"
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { status = "Search failed. Try another provider or Open film." }
                    finally { busy = false }
                }
            }
            if (status.isNotEmpty()) Text(status)
            var limit by remember(results) { mutableStateOf(4) }
            results.take(limit).forEachIndexed { index, result ->
                val scraper = custom ?: PluginScraper(providerId, repo, provider, "", "1", "", listOf(type), true, true, code = "")
                val stream = result.toStreamItem(scraper)
                val path = result.url.substringBefore('?').substringBefore('#').lowercase()
                val ext = path.substringAfterLast('.', "")
                val direct = ext in listOf("mp4","mkv","webm","mov","m4v","avi") && result.clearKeys.isNullOrEmpty()
                HorizontalDivider()
                Text(listOfNotNull("#" + (index + 1), result.quality, result.size, result.language,
                    if (direct || ext in listOf("m3u8","mpd")) ext.uppercase() else "Unverified format").joinToString(" • "))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NuvioPrimaryButton("Play", Modifier.weight(1f)) {
                        play(PlayerLaunch(profileId = ProfileRepository.activeProfileId, title = sample.name,
                            sourceUrl = result.url, sourceHeaders = stream.behaviorHints.proxyHeaders?.request.orEmpty(),
                            externalSubtitles = stream.externalSubtitles, streamType = stream.streamType,
                            seasonNumber = sample.season, episodeNumber = sample.episode,
                            streamTitle = stream.streamLabel, providerName = provider, providerAddonId = stream.addonId,
                            contentType = type, videoId = titleId, parentMetaId = titleId, parentMetaType = type, stream = stream))
                    }
                    if (direct) NuvioPrimaryButton("Download", Modifier.weight(1f)) {
                        DownloadsRepository.ensureLoaded()
                        if (DownloadsRepository.uiState.value.items.any { it.parentMetaId == titleId }) {
                            NuvioToastController.show("Already added. Check Library → Downloads.")
                        } else {
                            val outcome = DownloadsRepository.enqueueFromStream(type, titleId, titleId, type,
                                sample.name, null, null, null, sample.season, sample.episode, null, null, stream)
                            NuvioToastController.show(outcome.toastMessage())
                        }
                    }
                }
            }
            if (results.size > limit) TextButton(onClick = { limit += 4 }) { Text("More results") }
        }
    }
}

@Composable
private fun LabMenu(label: String, value: String, options: List<String>, enabled: Boolean, select: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth()) {
            Text("$label  ·  $value  ▾")
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(option) }, onClick = { open = false; select(option) })
            }
        }
    }
}
