package com.nuvio.app.features.plugins

import androidx.compose.runtime.staticCompositionLocalOf
import com.nuvio.app.features.player.PlayerLaunch

internal val LocalTestPlayer = staticCompositionLocalOf<(PlayerLaunch) -> Unit> { {} }
