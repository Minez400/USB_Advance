package org.usbadvance.feature.diagnostic.ui

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.filled.FindInPage
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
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
import org.usbadvance.feature.diagnostic.vm.FakeDetectorViewModel
import org.usbadvance.ui.components.DeviceSummaryCard

enum class FakeScanMode {
    FULL_VERIFY,
    QUICK_PROBE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FakeDetectorScreen(
    device: IStorageDevice,
    viewModel: FakeDetectorViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    BackHandler(enabled = uiState.isRunning) {
        // Keep user on screen until scan completes or is explicitly cancelled
    }

    val blockSizes = remember {
        listOf(
            65536 to "64 KB",
            262144 to "256 KB",
            1048576 to "1 MB",
            4194304 to "4 MB",
            16777216 to "16 MB"
        )
    }

    val fullLimitLabel = stringResource(R.string.fake_detector_limit_all)
    val availableLimits = remember(device.geometry.capacityBytes, fullLimitLabel) {
        val driveGb = device.geometry.capacityBytes / (1024.0 * 1024.0 * 1024.0)
        val list = mutableListOf(0L to fullLimitLabel)
        listOf(4L, 8L, 16L, 32L, 64L, 128L).forEach { gb ->
            if (gb < driveGb) {
                list.add(gb to context.getString(R.string.fake_detector_limit_gb, gb))
            }
        }
        list
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.fake_detector_title), fontWeight = FontWeight.Bold, color = Color.White) },
                navigationIcon = {
                    IconButton(onClick = onBack, enabled = !uiState.isRunning) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.fake_detector_back),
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
                subtitle = stringResource(R.string.fake_detector_announced_capacity, device.geometry.getFormattedCapacity())
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xFF131A29))
                    .border(1.dp, Color(0xFF2E3D5B), RoundedCornerShape(16.dp))
                    .padding(16.dp)
            ) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(imageVector = Icons.Default.Shield, contentDescription = null, tint = Color(0xFF00E5FF), modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(text = stringResource(R.string.fake_detector_how_it_works), fontWeight = FontWeight.Bold, color = Color.White, fontSize = 14.sp)
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.fake_detector_explanation),
                        fontSize = 12.sp,
                        color = Color(0xFF94A3B8),
                        lineHeight = 17.sp
                    )
                }
            }

            FakeScanConfigCard(
                scanMode = uiState.scanMode,
                isRunning = uiState.isRunning,
                selectedBlockSize = uiState.selectedBlockSize,
                selectedLimitGb = uiState.selectedLimitGb,
                blockSizes = blockSizes,
                availableLimits = availableLimits,
                onSelectMode = { viewModel.selectScanMode(it) },
                onSelectBlockSize = { viewModel.selectBlockSize(it) },
                onSelectLimitGb = { viewModel.selectLimitGb(it) }
            )

            if (uiState.isRunning) {
                FakeScanProgressCard(
                    progressPct = uiState.progressPct,
                    statusText = uiState.statusText,
                    onCancel = { viewModel.cancelScan() }
                )
            }

            uiState.errorMessage?.let { err ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF38151D))
                        .border(1.dp, Color(0xFFFF3D57), RoundedCornerShape(14.dp))
                        .padding(14.dp)
                ) {
                    Text(text = err, color = Color(0xFFFFCDD2), fontSize = 12.sp)
                }
            }

            uiState.result?.let { res ->
                FakeScanResultCard(res = res)
            }

            Spacer(modifier = Modifier.weight(1f))

            if (!uiState.isRunning) {
                Button(
                    onClick = { viewModel.requestStartScan() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF00E5FF),
                        contentColor = Color(0xFF00363D)
                    ),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                ) {
                    Icon(imageVector = Icons.Default.FindInPage, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    val btnText = when {
                        uiState.result != null -> stringResource(R.string.fake_detector_repeat_test)
                        uiState.scanMode == FakeScanMode.FULL_VERIFY -> stringResource(R.string.fake_detector_start_full_verify)
                        else -> stringResource(R.string.fake_detector_start_probe)
                    }
                    Text(btnText, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                }

                OutlinedButton(
                    onClick = onBack,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Text(stringResource(R.string.fake_detector_back_to_hub), color = Color(0xFF94A3B8))
                }
            }
        }
    }

    if (uiState.showConfirmDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissConfirmation() },
            title = {
                Text(stringResource(R.string.fake_detector_confirm_title), fontWeight = FontWeight.Bold, color = Color.White)
            },
            text = {
                Text(
                    text = stringResource(R.string.fake_detector_confirm_body, device.name),
                    color = Color(0xFFCBD5E1),
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmAndStartScan(context, device) },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFF3D57), contentColor = Color.White),
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text(stringResource(R.string.fake_detector_confirm_action), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissConfirmation() }) {
                    Text(stringResource(R.string.safety_dialog_cancel), color = Color(0xFF94A3B8))
                }
            },
            containerColor = Color(0xFF1E293B),
            shape = RoundedCornerShape(16.dp)
        )
    }
}
