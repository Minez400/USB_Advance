package org.usbadvance.feature.explorer.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import org.usbadvance.core.storage.api.IStorageDevice
import org.usbadvance.core.storage.model.formatByteSize
import org.usbadvance.core.vfs.model.FsEntry
import org.usbadvance.feature.explorer.vm.FileExplorerViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FileExplorerScreen(
    device: IStorageDevice,
    viewModel: FileExplorerViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var showNewFolderDialog by remember { mutableStateOf(false) }
    var entryToDelete by remember { mutableStateOf<FsEntry?>(null) }

    val importFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        viewModel.importFilesFromUris(uris, context.contentResolver)
    }

    val exportFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { destUri ->
        viewModel.completePendingExport(destUri, context.contentResolver)
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(uiState.transientMessage) {
        uiState.transientMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.consumeTransientMessage()
        }
    }

    BackHandler(enabled = uiState.currentPath != "/" && uiState.currentPath.isNotEmpty()) {
        viewModel.navigateUp()
    }

    LaunchedEffect(device.id) {
        viewModel.mountDevice(device)
    }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = uiState.volumeLabel.ifEmpty { device.name },
                            fontWeight = FontWeight.Bold,
                            fontSize = 17.sp,
                            color = Color.White
                        )
                        val fsShort = uiState.filesystemType.displayName.substringBefore(' ')
                        val roTag = if (uiState.isReadOnly) " • Somente Leitura" else ""
                        Text(
                            text = "$fsShort • ${formatByteSize(uiState.totalSpaceBytes)}$roTag",
                            fontSize = 12.sp,
                            color = if (uiState.isReadOnly) Color(0xFFFFB74D) else Color(0xFF94A3B8)
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Voltar",
                            tint = Color.White
                        )
                    }
                },
                actions = {
                    if (!uiState.isReadOnly) {
                        IconButton(onClick = { showNewFolderDialog = true }) {
                            Icon(
                                imageVector = Icons.Default.CreateNewFolder,
                                contentDescription = "Nova Pasta",
                                tint = Color(0xFF00E5FF)
                            )
                        }
                        IconButton(onClick = { importFilesLauncher.launch(arrayOf("*/*")) }) {
                            Icon(
                                imageVector = Icons.Default.Add,
                                contentDescription = "Copiar do Celular",
                                tint = Color(0xFF00E5FF)
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF0B0F19))
            )
        },
        floatingActionButton = {
            if (!uiState.isReadOnly) {
                ExtendedFloatingActionButton(
                    onClick = { importFilesLauncher.launch(arrayOf("*/*")) },
                    containerColor = Color(0xFF00E5FF),
                    contentColor = Color(0xFF0B0F19),
                    shape = RoundedCornerShape(16.dp),
                    icon = {
                        Icon(
                            imageVector = Icons.Default.FileUpload,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                    },
                    text = {
                        Text(
                            text = "Copiar do Celular",
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = Color(0xFF0B0F19)
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (uiState.partitions.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF0F172A))
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    uiState.partitions.forEachIndexed { index, part ->
                        val isSelected = index == uiState.currentPartitionIndex
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (isSelected) Color(0xFF00E5FF).copy(alpha = 0.2f) else Color(0xFF1E293B))
                                .border(
                                    1.dp,
                                    if (isSelected) Color(0xFF00E5FF) else Color(0xFF334155),
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable { viewModel.switchPartition(index) }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                text = "Partição ${index + 1}: ${part.filesystem?.name ?: "RAW"} (${formatByteSize(part.sizeBytes)})",
                                fontSize = 11.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSelected) Color(0xFF00E5FF) else Color(0xFF94A3B8)
                            )
                        }
                    }
                }
            }

            BreadcrumbBar(
                breadcrumbs = uiState.breadcrumbs,
                onBreadcrumbClick = { path -> viewModel.loadDirectory(path) }
            )

            uiState.activeTransfer?.let { transfer ->
                ActiveTransferCard(
                    transfer = transfer,
                    onCancel = { viewModel.cancelActiveTransfer() }
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .weight(1f)
            ) {
                when {
                    uiState.isMounting || uiState.isLoadingDirectory -> {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            CircularProgressIndicator(
                                color = Color(0xFF00E5FF),
                                strokeWidth = 3.dp,
                                modifier = Modifier.size(44.dp)
                            )
                            Spacer(modifier = Modifier.height(14.dp))
                            Text(
                                text = if (uiState.isMounting) "Montando sistema de arquivos USB…" else "Lendo pasta…",
                                color = Color(0xFF94A3B8),
                                fontSize = 14.sp
                            )
                        }
                    }

                    uiState.errorMessage != null -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Default.Storage,
                                contentDescription = null,
                                tint = Color(0xFFFF5252),
                                modifier = Modifier.size(56.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Não foi possível carregar",
                                fontWeight = FontWeight.Bold,
                                fontSize = 18.sp,
                                color = Color.White
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = uiState.errorMessage ?: "",
                                color = Color(0xFF94A3B8),
                                fontSize = 13.sp
                            )
                            Spacer(modifier = Modifier.height(18.dp))
                            Button(
                                onClick = { viewModel.retryMount(device) },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00E5FF))
                            ) {
                                Text("Tentar Novamente", color = Color(0xFF0B0F19), fontWeight = FontWeight.Bold)
                            }
                        }
                    }

                    uiState.entries.isEmpty() -> {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                imageVector = Icons.Default.Folder,
                                contentDescription = null,
                                tint = Color(0xFF64748B),
                                modifier = Modifier.size(56.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Esta pasta está vazia",
                                color = Color(0xFF94A3B8),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium
                            )
                            if (!uiState.isReadOnly) {
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = "Toque em 'Copiar do Celular' para adicionar arquivos",
                                    color = Color(0xFF64748B),
                                    fontSize = 12.sp
                                )
                            }
                        }
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            items(uiState.entries, key = { it.fullPath }) { entry ->
                                FileEntryRow(
                                    entry = entry,
                                    onClick = {
                                        if (entry.isDirectory) {
                                            viewModel.loadDirectory(entry.fullPath)
                                        } else {
                                            viewModel.selectEntry(entry)
                                        }
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        uiState.selectedEntry?.let { entry ->
            val streamUrl = remember(entry.fullPath) { viewModel.getStreamUrl(entry) }
            FileActionBottomSheet(
                entry = entry,
                streamUrl = streamUrl,
                contiguityInfo = uiState.contiguityInfo,
                isCheckingContiguity = uiState.isCheckingContiguity,
                isReadOnly = uiState.isReadOnly,
                onDismiss = { viewModel.selectEntry(null) },
                onPlayStream = { url -> playWithExternalPlayer(context, url, entry) },
                onExport = {
                    viewModel.prepareExport(entry)
                    exportFileLauncher.launch(entry.name)
                    viewModel.selectEntry(null)
                },
                onDelete = {
                    entryToDelete = entry
                    viewModel.selectEntry(null)
                }
            )
        }

        if (showNewFolderDialog) {
            NewFolderDialog(
                onDismiss = { showNewFolderDialog = false },
                onConfirm = { folderName ->
                    viewModel.createDirectory(folderName)
                    showNewFolderDialog = false
                }
            )
        }

        entryToDelete?.let { entry ->
            DeleteEntryConfirmDialog(
                entry = entry,
                onDismiss = { entryToDelete = null },
                onConfirm = {
                    viewModel.deleteEntry(entry)
                    entryToDelete = null
                }
            )
        }
    }
}
