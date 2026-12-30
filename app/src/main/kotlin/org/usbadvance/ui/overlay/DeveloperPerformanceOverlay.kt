package org.usbadvance.ui.overlay

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Locale

/**
 * Lightweight performance overlay rendering real-time UI diagnostics only while [visible] is true:
 * - FPS: 1-second rolling frame rate
 * - RAM: Active JVM heap memory vs Max heap
 * - THR: Active JVM thread count
 * - FT: Smoothed frame interval in milliseconds
 */
@Composable
fun DeveloperPerformanceOverlay(
    modifier: Modifier = Modifier,
    visible: Boolean = true
) {
    var fps by remember { mutableIntStateOf(60) }
    var frameTimeMs by remember { mutableFloatStateOf(16.6f) }
    var ramUsedMb by remember { mutableLongStateOf(0L) }
    var ramMaxMb by remember { mutableLongStateOf(0L) }
    var activeThreads by remember { mutableIntStateOf(0) }

    // Only collect Choreographer frame timings while overlay is enabled
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        var frameCount = 0
        var lastPublishNanos = withFrameNanos { it }
        var prevFrameNanos = lastPublishNanos
        var emaFrameMs = 16.6f

        while (isActive) {
            withFrameNanos { frameNanos ->
                val intervalMs = ((frameNanos - prevFrameNanos).coerceAtLeast(0L)) / 1_000_000f
                prevFrameNanos = frameNanos
                if (intervalMs > 0f && intervalMs < 1000f) {
                    emaFrameMs = (emaFrameMs * 0.80f) + (intervalMs * 0.20f)
                }

                frameCount++
                val deltaNanos = frameNanos - lastPublishNanos
                if (deltaNanos >= 1_000_000_000L) {
                    val currentFps = ((frameCount * 1_000_000_000L) / deltaNanos).toInt()
                    fps = currentFps.coerceIn(0, 240)
                    frameTimeMs = emaFrameMs
                    frameCount = 0
                    lastPublishNanos = frameNanos
                }
            }
        }
    }

    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        val runtime = Runtime.getRuntime()
        while (isActive) {
            val total = runtime.totalMemory()
            val free = runtime.freeMemory()
            val max = runtime.maxMemory()

            ramUsedMb = (total - free) / (1024 * 1024)
            ramMaxMb = max / (1024 * 1024)
            activeThreads = Thread.activeCount()

            delay(1500)
        }
    }

    val fpsColor = when {
        fps >= 50 -> Color(0xFF10B981)
        fps >= 30 -> Color(0xFFFFB300)
        else -> Color(0xFFEF4444)
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(Color(0xEB0F172A))
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(20.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(fpsColor)
                )
                Text(
                    text = "$fps FPS",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = fpsColor
                )
            }

            Text(text = "|", fontSize = 11.sp, color = Color(0xFF475569))

            Text(
                text = "RAM: $ramUsedMb/${ramMaxMb}MB",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                color = Color(0xFF38BDF8)
            )

            Text(text = "|", fontSize = 11.sp, color = Color(0xFF475569))

            Text(
                text = "THR: $activeThreads",
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                color = Color(0xFFA78BFA)
            )

            Text(text = "|", fontSize = 11.sp, color = Color(0xFF475569))

            Text(
                text = String.format(Locale.US, "FT: %.1fms", frameTimeMs),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Monospace,
                color = Color(0xFFF472B6)
            )
        }
    }
}
