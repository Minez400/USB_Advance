package org.usbadvance.feature.diagnostic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.usbadvance.R
import org.usbadvance.feature.diagnostic.engine.FakeDetectionResult
import org.usbadvance.ui.components.SelectableChipRow

@Composable
internal fun FakeScanConfigCard(
    scanMode: FakeScanMode,
    isRunning: Boolean,
    selectedBlockSize: Int,
    selectedLimitGb: Long,
    blockSizes: List<Pair<Int, String>>,
    availableLimits: List<Pair<Long, String>>,
    onSelectMode: (FakeScanMode) -> Unit,
    onSelectBlockSize: (Int) -> Unit,
    onSelectLimitGb: (Long) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF131A29))
            .border(1.dp, Color(0xFF2E3D5B), RoundedCornerShape(16.dp))
            .padding(16.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = stringResource(R.string.fake_detector_mode_label),
                fontWeight = FontWeight.Bold,
                color = Color.White,
                fontSize = 14.sp
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                ScanModeOptionBox(
                    title = stringResource(R.string.fake_detector_mode_full_verify),
                    description = stringResource(R.string.fake_detector_mode_full_verify_desc),
                    isSelected = scanMode == FakeScanMode.FULL_VERIFY,
                    enabled = !isRunning,
                    onClick = { onSelectMode(FakeScanMode.FULL_VERIFY) },
                    modifier = Modifier.weight(1f)
                )
                ScanModeOptionBox(
                    title = stringResource(R.string.fake_detector_mode_probe),
                    description = stringResource(R.string.fake_detector_mode_probe_desc),
                    isSelected = scanMode == FakeScanMode.QUICK_PROBE,
                    enabled = !isRunning,
                    onClick = { onSelectMode(FakeScanMode.QUICK_PROBE) },
                    modifier = Modifier.weight(1f)
                )
            }

            if (scanMode == FakeScanMode.FULL_VERIFY) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.fake_detector_block_size_label),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
                SelectableChipRow(
                    items = blockSizes,
                    selected = selectedBlockSize,
                    onSelect = onSelectBlockSize,
                    enabled = !isRunning
                )

                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.fake_detector_limit_label),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
                SelectableChipRow(
                    items = availableLimits,
                    selected = selectedLimitGb,
                    onSelect = onSelectLimitGb,
                    enabled = !isRunning,
                    accentColor = Color(0xFF10B981)
                )
            }

            Text(
                text = if (scanMode == FakeScanMode.FULL_VERIFY) {
                    stringResource(R.string.fake_detector_warning_destructive)
                } else {
                    stringResource(R.string.fake_detector_warning_probe)
                },
                fontSize = 11.sp,
                color = Color(0xFFFFB300),
                lineHeight = 15.sp
            )
        }
    }
}

@Composable
private fun ScanModeOptionBox(
    title: String,
    description: String,
    isSelected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (isSelected) Color(0xFF00E5FF).copy(alpha = 0.15f) else Color(0xFF1E293B))
            .border(
                1.dp,
                if (isSelected) Color(0xFF00E5FF) else Color(0xFF2E3D5B),
                RoundedCornerShape(12.dp)
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(12.dp)
    ) {
        Column {
            Text(
                text = title,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                color = if (isSelected) Color(0xFF00E5FF) else Color.White
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = description,
                fontSize = 10.sp,
                color = Color(0xFF94A3B8),
                lineHeight = 14.sp
            )
        }
    }
}

@Composable
internal fun FakeScanProgressCard(
    progressPct: Float,
    statusText: String,
    onCancel: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF131A29))
            .border(1.dp, Color(0xFF00E5FF).copy(alpha = 0.4f), RoundedCornerShape(16.dp))
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(
                progress = { progressPct / 100f },
                modifier = Modifier.size(80.dp),
                color = Color(0xFF00E5FF),
                trackColor = Color(0xFF1E293B),
                strokeWidth = 6.dp
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(text = "${progressPct.toInt()}%", fontSize = 22.sp, fontWeight = FontWeight.Black, color = Color.White)
            Spacer(modifier = Modifier.height(6.dp))
            Text(text = statusText, fontSize = 12.sp, color = Color(0xFFCBD5E1), textAlign = TextAlign.Center)
            Spacer(modifier = Modifier.height(14.dp))
            OutlinedButton(
                onClick = onCancel,
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF3D57)),
                shape = RoundedCornerShape(12.dp)
            ) {
                Text(stringResource(R.string.fake_detector_cancel), fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
internal fun FakeScanResultCard(res: FakeDetectionResult) {
    val cardBorderColor = if (res.isAuthentic) Color(0xFF00E676) else Color(0xFFFF3D57)
    val cardBgColor = if (res.isAuthentic) Color(0xFF0E2E1D) else Color(0xFF38151D)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(cardBgColor)
            .border(1.5.dp, cardBorderColor, RoundedCornerShape(16.dp))
            .padding(20.dp)
    ) {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (res.isAuthentic) Icons.Default.CheckCircle else Icons.Default.Dangerous,
                    contentDescription = null,
                    tint = cardBorderColor,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = if (res.isAuthentic) {
                            stringResource(R.string.fake_detector_device_authentic)
                        } else {
                            stringResource(R.string.fake_detector_device_counterfeit)
                        },
                        fontWeight = FontWeight.Black,
                        fontSize = 16.sp,
                        color = Color.White
                    )
                    Text(
                        text = if (res.isAuthentic) {
                            stringResource(R.string.fake_detector_verified)
                        } else {
                            stringResource(R.string.fake_detector_tampered)
                        },
                        fontSize = 12.sp,
                        color = cardBorderColor
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            val detailsText = if (res.isAuthentic) {
                val verifiedGb = res.testedCapacityBytes / (1024.0 * 1024.0 * 1024.0)
                stringResource(R.string.fake_detector_details_authentic, res.testedCheckpoints, verifiedGb)
            } else {
                val declaredGb = res.declaredCapacityBytes / (1024.0 * 1024.0 * 1024.0)
                val realGb = res.realCapacityBytes / (1024.0 * 1024.0 * 1024.0)
                stringResource(R.string.fake_detector_details_counterfeit, declaredGb, realGb)
            }
            Text(text = detailsText, fontSize = 13.sp, color = Color(0xFFE2E8F0), lineHeight = 18.sp)

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = stringResource(R.string.fake_detector_checkpoints_tested, res.testedCheckpoints),
                    fontSize = 11.sp,
                    color = Color(0xFF94A3B8)
                )
                Text(
                    text = stringResource(R.string.fake_detector_checkpoints_failed, res.corruptedCheckpoints),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (res.corruptedCheckpoints == 0) Color(0xFF00E676) else Color(0xFFFF3D57)
                )
            }
        }
    }
}
