package org.usbadvance.feature.diagnostic.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.usbadvance.R
import org.usbadvance.core.storage.api.IStorageDevice
import org.usbadvance.feature.diagnostic.engine.BenchmarkStage
import org.usbadvance.feature.diagnostic.vm.DiagnosticViewModel
import org.usbadvance.ui.components.DeviceSummaryCard
import org.usbadvance.ui.components.SelectableChipRow
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticScreen(
    device: IStorageDevice,
    viewModel: DiagnosticViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    ioBlockSizeBytes: Int = 1048576
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    LaunchedEffect(ioBlockSizeBytes) {
        viewModel.initializeBlockSize(ioBlockSizeBytes)
    }

    BackHandler(enabled = uiState.isRunning) {
        // Prevent navigating away while non-destructive sector restoration may be required
    }

    val blockSizes = remember {
        listOf(
            512 to "512 B",
            4096 to "4 KB",
            65536 to "64 KB",
            262144 to "256 KB",
            1048576 to "1 MB",
            4194304 to "4 MB",
            16777216 to "16 MB"
        )
    }

    val statusText = when (uiState.stage) {
        BenchmarkStage.READING -> stringResource(R.string.diagnostic_reading)
        BenchmarkStage.WRITING -> stringResource(R.string.diagnostic_writing)
        BenchmarkStage.RESTORING -> stringResource(R.string.diagnostic_restoring)
        BenchmarkStage.COMPLETED -> stringResource(R.string.diagnostic_completed)
        null -> stringResource(R.string.diagnostic_ready)
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.diagnostic_title), fontWeight = FontWeight.Bold, color = Color.White) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !uiState.isRunning) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.diagnostic_back),
                            tint = Color.White
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0B0F19))
            )
        },
        containerColor = Color(0xFF0B0F19)
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            DeviceSummaryCard(
                title = device.name,
                subtitle = "ID: ${device.id} • ${device.geometry.getFormattedCapacity()}"
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF131A29))
                    .border(1.dp, Color(0xFF2E3D5B), RoundedCornerShape(16.dp))
                    .padding(18.dp)
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.diagnostic_transfer_rate_benchmark),
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.diagnostic_benchmark_desc),
                        fontSize = 12.sp,
                        color = Color(0xFF94A3B8)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.diagnostic_non_destructive_notice),
                        fontSize = 11.sp,
                        color = Color(0xFF10B981)
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    AnimatedVisibility(visible = uiState.isRunning) {
                        Column(modifier = Modifier.padding(bottom = 16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = statusText,
                                    fontSize = 12.sp,
                                    color = Color(0xFF00E5FF),
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = String.format(Locale.US, "%.0f%%", uiState.progressPct),
                                    fontSize = 12.sp,
                                    color = Color.White,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            LinearProgressIndicator(
                                progress = { uiState.progressPct / 100f },
                                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                                color = Color(0xFF00E5FF),
                                trackColor = Color(0xFF1E293B)
                            )
                        }
                    }

                    uiState.result?.let { res ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            SpeedResultBadge(
                                label = stringResource(R.string.diagnostic_seq_read),
                                speedMb = res.readSpeedMbPerSec,
                                color = Color(0xFF00E5FF),
                                modifier = Modifier.weight(1f)
                            )
                            SpeedResultBadge(
                                label = stringResource(R.string.diagnostic_seq_write),
                                speedMb = res.writeSpeedMbPerSec,
                                color = Color(0xFF00E676),
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                    }

                    uiState.errorMessage?.let { err ->
                        Text(
                            text = err,
                            color = Color(0xFFFF3D57),
                            fontSize = 12.sp,
                            modifier = Modifier.padding(bottom = 12.dp)
                        )
                    }

                    Text(
                        text = stringResource(R.string.diagnostic_block_size_label),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(6.dp))

                    SelectableChipRow(
                        items = blockSizes,
                        selected = uiState.selectedBlockSize,
                        onSelect = { viewModel.selectBlockSize(it) },
                        enabled = !uiState.isRunning
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    Button(
                        onClick = { viewModel.startBenchmark(context, device) },
                        enabled = !uiState.isRunning,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF00E5FF),
                            contentColor = Color(0xFF00363D)
                        ),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        if (uiState.isRunning) {
                            CircularProgressIndicator(
                                color = Color(0xFF00363D),
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.diagnostic_running_test), fontWeight = FontWeight.Bold)
                        } else {
                            Icon(imageVector = Icons.Default.Speed, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (uiState.result == null) {
                                    stringResource(R.string.diagnostic_start_benchmark)
                                } else {
                                    stringResource(R.string.diagnostic_repeat_benchmark)
                                },
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    if (uiState.isRunning) {
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = { viewModel.cancelBenchmark() },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFFF3D57)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp)
                        ) {
                            Text(stringResource(R.string.diagnostic_cancel), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            OutlinedButton(
                onClick = onBack,
                enabled = !uiState.isRunning,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Text(stringResource(R.string.diagnostic_back), color = Color(0xFF94A3B8))
            }
        }
    }
}

@Composable
private fun SpeedResultBadge(
    label: String,
    speedMb: Double,
    color: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(color.copy(alpha = 0.1f))
            .border(1.dp, color.copy(alpha = 0.3f), RoundedCornerShape(12.dp))
            .padding(12.dp)
    ) {
        Column {
            Text(text = label, fontSize = 9.sp, fontWeight = FontWeight.Bold, color = color, letterSpacing = 0.5.sp)
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = String.format(Locale.US, "%.1f MB/s", speedMb),
                fontSize = 18.sp,
                fontWeight = FontWeight.Black,
                color = Color.White
            )
        }
    }
}
