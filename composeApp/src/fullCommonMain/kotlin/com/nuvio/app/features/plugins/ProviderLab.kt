package com.nuvio.app.features.plugins

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.*
import com.nuvio.app.features.addons.httpGetText
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.player.PlayerLaunch
import com.nuvio.app.features.plugins.runtime.PLUGIN_TIMEOUT_MS
import com.nuvio.app.features.plugins.runtime.PluginRuntime
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.streams.toStreamItem
import kotlinx.coroutines.*
import kotlin.time.TimeSource

private const val repo = "https://raw.githubusercontent.com/NuvioPlugin/All-in-One-Nuvio/3f09a6ff4360498895e622877af7a32212f75038"
private val choices = listOf("VidLink","VidRock","MovieBox","1Shows","ShowBox","AnimePahe","AniZone","Open film")
private data class Sample(val name: String, val id: String, val season: Int? = null, val episode: Int? = null)
private val titles = listOf(Sample("Big Buck Bunny", "10378"), Sample("The Matrix", "603"),
    Sample("Breaking Bad S1 E1", "1396", 1, 1), Sample("Attack on Titan S1 E1", "1429", 1, 1))
private data class Check(val source: String, val index: Int)
private data class Finding(val check: Check, val summary: String, val links: List<PluginRuntimeResult> = emptyList())
private val batch = choices.flatMap { source ->
    val tests = when(source) {
        "Open film" -> listOf(0)
        "AniZone", "AnimePahe" -> listOf(3)
        else -> listOf(1,2,3)
    }
    tests.map { Check(source, it) }
}
private fun PluginRuntimeResult.isFile() = clearKeys.isNullOrEmpty() &&
    url.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase() in
        listOf("mp4","mkv","webm","mov","m4v","avi")

private val diagnostics = """
(function(){
const sourceFetch = globalThis.fetch;
const issues = new Set();
globalThis.fetch = async function(...params) {
    try {
        const response = await sourceFetch.apply(globalThis, params);
        if (!response.ok) issues.add(response.status ? "HTTP " + response.status : "Network error");
        return response;
    } catch (e) {
        issues.add("Network error");
        throw e;
    }
};
const readStreams = module.exports.getStreams || globalThis.getStreams;
module.exports.getStreams = async function(...params) {
    const note = msg => ({title: msg, url: "lab:status"});
    if (typeof readStreams !== "function") return [note("Missing search function")];
    try {
        const data = await readStreams.apply(module.exports, params);
        if (!Array.isArray(data)) return [note("Invalid response format")];
        const valid = data.filter(row => row && typeof (row.url?.url || row.url) === "string");
        const notes = [];
        if (data.length !== valid.length) notes.push((data.length-valid.length)+" missing URL");
        if (!data.length) notes.push("Empty response");
        return [...valid,note([data.length+" returned", ...notes,...issues].join(", "))];
    } catch(e) {
        return [note(["Plugin exception",...issues].join(", "))];
    }
};
})();
""".trimIndent()

private fun List<PluginScraper>.labSource(source: String): PluginScraper? =
    firstOrNull { it.enabled && it.name.equals(source, ignoreCase = true) && it.code.isNotBlank() }

internal fun labDistinct(rows: List<PluginRuntimeResult>) = rows.distinctBy {
    Triple(it.url, it.headers.orEmpty(), it.clearKeys)
}

private suspend fun inspectSource(check: Check, installed: List<PluginScraper>, cache: MutableMap<String,String>): Finding {
    val sample = titles[check.index]
    val source = check.source
    val slug = source.lowercase()
    val start = TimeSource.Monotonic.markNow()
    var stage = "Load plugin"
    fun failed(reason: String) = Finding(check, "$stage • $reason • ${start.elapsedNow().inWholeMilliseconds} ms")
    try {
        return run {
            val control = source == "Open film"
            val found = if (control) listOf(
                PluginRuntimeResult("Big Buck Bunny", url = "https://archive.org/download/BigBuckBunny_328/BigBuckBunny_512kb.mp4", size = "41.3 MiB")
            ) else {
                val custom = installed.labSource(source)
                val code = custom?.code ?: cache.getOrPut(source) {
                    require(source in choices)
                    withTimeout(PLUGIN_TIMEOUT_MS) { httpGetText("$repo/providers/$slug.js") }
                }
                stage = "Search"
                PluginRuntime.executePlugin(code + "\n;" + diagnostics, sample.id,
                    jsPluginMediaType(if (sample.season == null) "movie" else "tv",
                        custom?.supportedTypes.orEmpty(), sample.season, sample.episode),
                    sample.season, sample.episode,
                    custom?.id ?: "lab-$slug", respectSearchPause = false)
            }
            val elapsed = start.elapsedNow().inWholeMilliseconds
            val raw = found.filterNot { it.url == "lab:status" }
            val diagnostic = if (control) "Fixed sample" else found.lastOrNull { it.url == "lab:status" }?.title
                ?.takeIf { it.matches(Regex("[a-zA-Z0-9 ,]{1,160}")) } ?: "Plugin or parser failed"
            val https = raw.filter { it.url.startsWith("https://", true) }
            val links = labDistinct(https)
            val details = mutableListOf("$elapsed ms", diagnostic, "${links.size} HTTPS")
            if (raw.size > https.size) details += "${raw.size-https.size} excluded"
            if (https.size > links.size) details += "${https.size-links.size} duplicates"
            if (links.isNotEmpty()) {
                val qualities = links.mapNotNull { Regex("(?i)\\b([0-9]{3,4}p|4k)\\b").find(it.quality.orEmpty()+" "+it.title)?.value }.distinct()
                details += qualities.joinToString("/").ifEmpty { "Quality unknown" }
                details += "${links.count { it.isFile() }} file candidates"
            }
            stage = "File check"
            val first = links.firstOrNull { it.isFile() }
                ?: links.firstOrNull { it.url.substringBefore('?').endsWith(".m3u8", true) }
            var usable = links
            if (first != null) {
                val (note,reject) = checkLabFile(first)
                details += note
                if (reject) usable = links - first
            }
            Finding(check, details.joinToString(" • "), usable)
        }
    } catch (_: TimeoutCancellationException) { return failed("Timeout") }
    catch (e: CancellationException) { throw e }
    catch (_: Exception) { return failed("Failed") }
}

@Composable
internal fun ProviderLab(installed: List<PluginScraper>) {
    val scope = rememberCoroutineScope()
    val play = LocalTestPlayer.current
    val share = labShare()
    var provider by rememberSaveable { mutableStateOf("VidLink") }
    var sampleIndex by rememberSaveable { mutableStateOf(1) }
    var busy by remember { mutableStateOf(false) }
    var active by remember { mutableStateOf<Job?>(null) }
    var status by rememberSaveable { mutableStateOf("") }
    var report by rememberSaveable { mutableStateOf("") }
    val rows = remember { mutableStateListOf<Finding>() }
    val cache = remember { mutableMapOf<String,String>() }
    val options = (choices + installed.filter { it.enabled }.map { it.name }).distinctBy { it.lowercase() }
    fun test(plan: List<Check>) {
        if (busy) return
        busy = true
        rows.clear()
        report = ""
        active = scope.launch {
            try {
                plan.forEachIndexed { i, task ->
                    ensureActive()
                    status = "${i+1}/${plan.size}   ${task.source} • ${titles[task.index].name}"
                    val row = inspectSource(task, installed, cache)
                    rows.add(row)
                    val name = if (task.source in choices) task.source else "Custom"
                    report += "$name / ${titles[task.index].name} / ${row.summary}\n"
                }
                status = "${rows.size} checked • ${rows.count { it.links.isNotEmpty() }} with candidates"
            } catch (e: CancellationException) {
                status = "Stopped after ${rows.size} checks"
                throw e
            } finally { busy = false }
        }
    }
    NuvioSectionLabel("Provider test V2")
    NuvioSurfaceCard {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Runs third-party searches and checks one file or playlist per result set, up to 64 KB per request. Keep this screen open. No full video downloads.",style=MaterialTheme.typography.bodySmall)
            NuvioPrimaryButton(if (busy) "Stop tests" else "Run all tests") {
                if (busy) active?.cancel() else test(batch)
            }
            if (status.isNotBlank()) Text(status)
            if (report.isNotBlank()) {
                OutlinedButton(onClick = { share("Nuvio provider test V2\nSearch times include initial script loading. First file or playlist only. Playback unverified.\n" + report) }) {
                    Text("Share report")
                }
            }
            LabMenu("Source", provider, options, !busy) {
                provider = it
                if (it == "Open film") sampleIndex = 0
            }
            LabMenu("Title", titles[sampleIndex].name, titles.map { it.name }, !busy && provider != "Open film") { name ->
                sampleIndex = titles.indexOfFirst { it.name == name }
            }
            OutlinedButton(enabled = !busy, onClick = { test(listOf(Check(provider,sampleIndex))) }) {
                Text("Test selected only")
            }
            Text("Tap a result to see playback options. Open film is Big Buck Bunny by Blender Foundation (CC BY 3.0).",style=MaterialTheme.typography.bodySmall)
            rows.forEach { row ->
                key(row.check) { LabRow(row,installed,busy,play) }
            }
            if (rows.isEmpty() && report.isNotEmpty() && !busy) Text(report)
        }
    }
}

@Composable
private fun LabRow(row: Finding, installed: List<PluginScraper>, busy: Boolean, play: (PlayerLaunch) -> Unit) {
    val provider = row.check.source
    val sample = titles[row.check.index]
    val results = row.links
    val custom = installed.labSource(provider)
    val providerId = custom?.id ?: ("lab-" + provider.lowercase())
    val type = if (sample.season == null) "movie" else "series"
    val titleId = "lab:" + providerId + ":" + type + ":" + sample.id
    var expanded by remember(row) { mutableStateOf(results.isNotEmpty()) }
    HorizontalDivider()
    TextButton(enabled = !busy && results.isNotEmpty(),onClick = { expanded = !expanded }) {
        Text("$provider • ${sample.name}" + if (results.isEmpty()) "" else if (expanded) " ▴" else " ▾")
    }
    Text(row.summary, style = MaterialTheme.typography.bodySmall)
    if (busy || !expanded) return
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
