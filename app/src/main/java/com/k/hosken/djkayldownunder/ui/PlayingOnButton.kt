package com.k.hosken.djkayldownunder.ui

import android.media.MediaRoute2Info
import android.media.MediaRouter2
import android.media.RouteDiscoveryPreference
import android.os.Build
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.k.hosken.djkayldownunder.playback.openSpeakerList

/**
 * "Playing on: T03" under the song title (9 Dec 2026). The phone had quietly sent the music to
 * Bose earbuds sitting in their case, and nothing on screen said so. Tapping it opens the phone's
 * own speaker list so Kayl can pick another. Android 14+ only; hidden on older phones.
 */
@Composable
fun PlayingOnButton(modifier: Modifier = Modifier) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
    val context = LocalContext.current
    val router = remember { MediaRouter2.getInstance(context) }
    var name by remember { mutableStateOf(currentOutputName(router)) }

    DisposableEffect(router) {
        val routeCallback = object : MediaRouter2.RouteCallback() {
            override fun onRoutesUpdated(routes: List<MediaRoute2Info>) {
                name = currentOutputName(router)
            }
        }
        val controllerCallback = object : MediaRouter2.ControllerCallback() {
            override fun onControllerUpdated(controller: MediaRouter2.RoutingController) {
                name = currentOutputName(router)
            }
        }
        router.registerRouteCallback(
            context.mainExecutor,
            routeCallback,
            RouteDiscoveryPreference.Builder(listOf(MediaRoute2Info.FEATURE_LIVE_AUDIO), false).build()
        )
        router.registerControllerCallback(context.mainExecutor, controllerCallback)
        onDispose {
            router.unregisterRouteCallback(routeCallback)
            router.unregisterControllerCallback(controllerCallback)
        }
    }

    AssistChip(
        modifier = modifier,
        onClick = { openSpeakerList(context) },
        label = {
            Text(
                "Playing on: ${name ?: "this phone"}",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        leadingIcon = {
            Icon(Icons.Filled.Speaker, contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize))
        }
    )
}

private fun currentOutputName(router: MediaRouter2): String? =
    runCatching { router.systemController.selectedRoutes.firstOrNull()?.name?.toString() }.getOrNull()
