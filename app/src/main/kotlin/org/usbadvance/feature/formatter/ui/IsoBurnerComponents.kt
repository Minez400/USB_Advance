package org.usbadvance.feature.formatter.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Dangerous
import androidx.compose.material.icons.filled.HourglassBottom
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.usbadvance.R
import org.usbadvance.core.storage.model.formatByteSize
import org.usbadvance.feature.formatter.engine.IsoBurnProgress
import org.usbadvance.feature.formatter.engine.IsoBurnResult
import java.util.Locale

@Composable
internal fun IsoBurnProgressCard(prog: IsoBurnProgress) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF131A29))
            .border(1.dp, Color(0xFFFF9100).copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .padding(18.dp)
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = prog.stageMessage,
                    fontWeight = FontWeight.Bold,
                    fontSize = 14.sp,
                    color = Color.White,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = String.format(Locale.US, "%.1f%%", prog.progressPct),
                    fontWeight = FontWeight.Black,
                    fontSize = 16.sp,
                    color = Color(0xFFFF9100)
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            LinearProgressIndicator(
                progress = { (prog.progressPct / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                color = Color(0xFFFF9100),
                trackColor = Color(0xFF1E293B)
            )

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SpeedMetricCard(
                    icon = Icons.Default.Speed,
                    label = stringResource(R.string.iso_speed_metric),
                    value = String.format(Locale.US, "%.1f MB/s", prog.speedMbPerSec),
                    color = Color(0xFF00E5FF),
                    modifier = Modifier.weight(1f)
                )
                val etaStr = if (prog.remainingSeconds > 60) {
                    "${prog.remainingSeconds / 60}m ${prog.remainingSeconds % 60}s"
                } else {
                    "${prog.remainingSeconds}s"
                }
                SpeedMetricCard(
                    icon = Icons.Default.HourglassBottom,
                    label = stringResource(R.string.iso_eta_metric),
                    value = if (prog.remainingSeconds > 0) etaStr else "--",
                    color = Color(0xFFFF9100),
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
internal fun IsoBurnResultCard(res: IsoBurnResult) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (res.success) Color(0xFF10281E) else Color(0xFF2A1015))
            .border(1.dp, if (res.success) Color(0xFF00E676) else Color(0xFFFF3D57), RoundedCornerShape(16.dp))
            .padding(18.dp)
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (res.success) Icons.Default.CheckCircle else Icons.Default.Dangerous,
                    contentDescription = null,
                    tint = if (res.success) Color(0xFF00E676) else Color(0xFFFF3D57),
                    modifier = Modifier.size(24.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = if (res.success) {
                        stringResource(R.string.iso_success_title)
                    } else {
                        stringResource(R.string.iso_failure_title)
                    },
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = Color.White
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (res.success) {
                Text(
                    text = stringResource(
                        R.string.iso_burn_written_summary,
                        formatByteSize(res.totalBytesWritten),
                        String.format(Locale.US, "%.0f s", res.durationSeconds),
                        String.format(Locale.US, "%.1f MB/s", res.averageSpeedMbPerSec)
                    ),
                    fontSize = 12.sp,
                    color = Color(0xFFE0E0E0),
                    lineHeight = 16.sp
                )
            } else {
                Text(
                    text = res.errorMessage ?: stringResource(R.string.iso_burn_default_error),
                    fontSize = 12.sp,
                    color = Color(0xFFFFCDD2)
                )
            }
        }
    }
}

@Composable
private fun SpeedMetricCard(
    icon: ImageVector,
    label: String,
    value: String,
    color: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.08f))
            .border(1.dp, color.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
            .padding(10.dp)
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(imageVector = icon, contentDescription = null, tint = color, modifier = Modifier.size(14.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text(text = label, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = color, letterSpacing = 0.5.sp)
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = value, fontSize = 15.sp, fontWeight = FontWeight.Black, color = Color.White)
        }
    }
}
