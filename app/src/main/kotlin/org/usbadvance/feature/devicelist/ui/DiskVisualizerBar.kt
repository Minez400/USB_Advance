package org.usbadvance.feature.devicelist.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.usbadvance.R
import org.usbadvance.core.storage.api.IStorageDevice

/**
 * Graphical visualizer of the physical disk sector layout showing LBA 0 (MBR/GPT),
 * 1 MiB Flash alignment reserve, and the primary data partition.
 */
@Composable
fun DiskVisualizerBar(
    device: IStorageDevice,
    modifier: Modifier = Modifier
) {
    val totalCapacity = remember(device.geometry.capacityBytes) { device.geometry.getFormattedCapacity() }
    val isReady = remember(device.geometry.capacityBytes) { device.geometry.capacityBytes > 0 }
    val dataPartitionBrush = remember {
        Brush.horizontalGradient(
            listOf(Color(0xFF00E5FF), Color(0xFF00B0FF))
        )
    }

    Column(modifier = modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(18.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(Color(0xFF0F172A))
                .border(1.dp, Color(0xFF334155), RoundedCornerShape(9.dp))
        ) {
            if (isReady) {
                Row(modifier = Modifier.fillMaxWidth().fillMaxHeight()) {
                    Box(
                        modifier = Modifier
                            .weight(0.04f)
                            .fillMaxHeight()
                            .background(Color(0xFFFFB300))
                    )
                    Box(
                        modifier = Modifier
                            .weight(0.03f)
                            .fillMaxHeight()
                            .background(Color(0xFF334155))
                    )
                    Box(
                        modifier = Modifier
                            .weight(0.93f)
                            .fillMaxHeight()
                            .background(dataPartitionBrush)
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .fillMaxHeight()
                        .background(Color(0xFF1E293B))
                )
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (isReady) Color(0xFFFFB300) else Color.Gray)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.visualizer_lba_0, device.partitionTableType.name),
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.width(8.dp))

                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (isReady) Color(0xFF00E5FF) else Color.Gray)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.visualizer_alignment_ok),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF00E5FF)
                )
            }

            Text(
                text = if (isReady) totalCapacity else stringResource(R.string.device_status_connecting),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                color = if (isReady) MaterialTheme.colorScheme.onSurface else Color(0xFF00E5FF)
            )
        }
    }
}
