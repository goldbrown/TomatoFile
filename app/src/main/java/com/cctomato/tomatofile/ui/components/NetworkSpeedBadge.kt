package com.cctomato.tomatofile.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.LocalContext
import com.cctomato.tomatofile.tomatoContainer
import com.cctomato.tomatofile.util.formatBytes

/**
 * Compact live throughput pill. Renders nothing while idle, so it only takes space while a
 * download or upload is actually moving bytes.
 */
@Composable
fun NetworkSpeedBadge(
    modifier: Modifier = Modifier,
    containerColor: Color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
    contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant
) {
    val context = LocalContext.current
    val speed by context.tomatoContainer.networkSpeed.speed.collectAsStateWithLifecycle()
    if (!speed.isActive) return

    val parts = buildList {
        if (speed.downloadBytesPerSecond > 0L) {
            add("↓ ${formatBytes(speed.downloadBytesPerSecond)}/s")
        }
        if (speed.uploadBytesPerSecond > 0L) {
            add("↑ ${formatBytes(speed.uploadBytesPerSecond)}/s")
        }
    }
    Row(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(containerColor)
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = parts.joinToString("  "),
            style = MaterialTheme.typography.labelMedium,
            color = contentColor,
            maxLines = 1
        )
    }
}
