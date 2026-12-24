package com.nuvio.app.features.plugins
import androidx.compose.runtime.Composable
@Composable internal fun labShare(): (String) -> Unit = {}
internal suspend fun checkLabFile(file: PluginRuntimeResult) = "Not probed" to false
