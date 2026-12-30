package org.usbadvance.feature.explorer.vm

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.api.IPartition
import org.usbadvance.core.storage.api.IStorageDevice
import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.transfer.TransferItem
import org.usbadvance.core.transfer.TransferManager
import org.usbadvance.core.transfer.TransferStatus
import org.usbadvance.core.vfs.VfsFactory
import org.usbadvance.core.vfs.api.IVirtualFileSystem
import org.usbadvance.core.vfs.common.VfsPathUtils
import org.usbadvance.core.vfs.model.ContiguityInfo
import org.usbadvance.core.vfs.model.FsEntry
import org.usbadvance.core.vfs.stream.LocalMediaStreamServer
import org.usbadvance.session.UsbSessionCoordinator
import java.io.IOException

data class BreadcrumbItem(
    val path: String,
    val name: String
)

data class FileExplorerUiState(
    val isMounting: Boolean = false,
    val isLoadingDirectory: Boolean = false,
    val currentPath: String = "/",
    val breadcrumbs: List<BreadcrumbItem> = listOf(BreadcrumbItem("/", "Root")),
    val entries: List<FsEntry> = emptyList(),
    val volumeLabel: String = "USB Storage",
    val filesystemType: FilesystemType = FilesystemType.EXFAT,
    val totalSpaceBytes: Long = 0L,
    val freeSpaceBytes: Long = 0L,
    val isReadOnly: Boolean = false,
    val selectedEntry: FsEntry? = null,
    val contiguityInfo: ContiguityInfo? = null,
    val isCheckingContiguity: Boolean = false,
    val activeTransfer: TransferItem? = null,
    val errorMessage: String? = null,
    val transientMessage: String? = null,
    val partitions: List<IPartition> = emptyList(),
    val currentPartitionIndex: Int = 0
)

class FileExplorerViewModel(
    private val sessionCoordinator: UsbSessionCoordinator,
    private val transferManager: TransferManager = TransferManager()
) : ViewModel() {

    private val _uiState = MutableStateFlow(FileExplorerUiState())
    val uiState: StateFlow<FileExplorerUiState> = _uiState.asStateFlow()

    private var activeVfs: IVirtualFileSystem? = null
    private var activeBlockDevice: IBlockDevice? = null
    private var streamServer: LocalMediaStreamServer? = null
    private var currentStorageDevice: IStorageDevice? = null
    @Volatile
    private var mountedDeviceId: String? = null

    /** Pending export entry stored in ViewModel so SAF CreateDocument survives Activity recreation. */
    @Volatile
    private var pendingExportEntry: FsEntry? = null

    /** Serializes every VFS operation AND shared with LocalMediaStreamServer. */
    private val vfsMutex = Mutex()
    private var mountJob: Job? = null
    private var loadJob: Job? = null
    private var contiguityJob: Job? = null
    private var transferJob: Job? = null

    init {
        sessionCoordinator.registerReaderReleaser { deviceId ->
            releaseSession(deviceId)
        }
    }

    fun consumeTransientMessage() {
        _uiState.update { it.copy(transientMessage = null) }
    }

    private fun notify(message: String) {
        _uiState.update { it.copy(transientMessage = message) }
    }

    fun prepareExport(entry: FsEntry) {
        pendingExportEntry = entry
    }

    fun completePendingExport(destinationUri: Uri?, contentResolver: ContentResolver) {
        val target = pendingExportEntry
        pendingExportEntry = null
        if (destinationUri != null && target != null) {
            exportFileToUri(target, destinationUri, contentResolver)
        }
    }

    /**
     * Releases all open USB / VFS / HTTP stream resources for [deviceId] (or any device if null).
     * Invoked automatically by [UsbSessionCoordinator] before Format, ISO Burn, Benchmark, Fake Scan,
     * Eject, or physical USB detach.
     */
    suspend fun releaseSession(deviceId: String? = null) {
        if (deviceId != null && mountedDeviceId != deviceId) return
        mountJob?.cancel()
        loadJob?.cancel()
        contiguityJob?.cancel()
        transferJob?.cancel()
        _uiState.value.activeTransfer?.let { transferManager.cancelTransfer(it.id) }

        withContext(NonCancellable + Dispatchers.IO) {
            vfsMutex.withLock {
                closeResourcesLocked()
            }
            _uiState.update {
                it.copy(
                    isMounting = false,
                    isLoadingDirectory = false,
                    activeTransfer = null,
                    selectedEntry = null,
                    contiguityInfo = null
                )
            }
        }
    }

    private fun closeResourcesLocked() {
        runCatching { streamServer?.close() }
        streamServer = null
        runCatching { activeVfs?.close() }
        activeVfs = null
        runCatching { activeBlockDevice?.close() }
        activeBlockDevice = null
        mountedDeviceId = null
    }

    /**
     * Mounts [device] unless it is already mounted (e.g., returning from SAF file picker).
     * Use [force] for explicit retries or partition switches.
     */
    fun mountDevice(device: IStorageDevice, partitionIndex: Int? = null, force: Boolean = false) {
        if (!force && partitionIndex == null && mountedDeviceId == device.id && activeVfs != null) return
        if (_uiState.value.activeTransfer?.status == TransferStatus.IN_PROGRESS || transferJob?.isActive == true) {
            notify("Aguarde a transferência terminar antes de remontar a unidade.")
            return
        }
        currentStorageDevice = device
        mountJob?.cancel()
        loadJob?.cancel()
        contiguityJob?.cancel()
        mountJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isMounting = true, errorMessage = null) }
            val mountedSuccessfully = vfsMutex.withLock {
                var openedBlockDevice: IBlockDevice? = null
                var mountedVfs: IVirtualFileSystem? = null
                try {
                    loadJob?.cancel()
                    contiguityJob?.cancel()
                    closeResourcesLocked()

                    val blockDevice = device.openBlockDevice()
                    openedBlockDevice = blockDevice

                    val mountResult = VfsFactory.mountBestPartition(
                        blockDevice = blockDevice,
                        knownPartitions = device.partitions,
                        explicitPartitionIndex = partitionIndex
                    )
                    val mounted = mountResult.getOrNull()
                    if (mounted == null) {
                        runCatching { blockDevice.close() }
                        openedBlockDevice = null
                        _uiState.update {
                            it.copy(
                                isMounting = false,
                                errorMessage = mountResult.exceptionOrNull()?.message
                                    ?: "Não foi possível montar a partição USB. Verifique o formato (exFAT, FAT32, NTFS)."
                            )
                        }
                        return@withLock false
                    }

                    val vfs = mounted.vfs
                    mountedVfs = vfs
                    activeBlockDevice = blockDevice
                    activeVfs = vfs
                    mountedDeviceId = device.id

                    _uiState.update {
                        it.copy(
                            isMounting = false,
                            volumeLabel = vfs.volumeLabel,
                            totalSpaceBytes = vfs.totalSpaceBytes,
                            freeSpaceBytes = vfs.freeSpaceBytes,
                            filesystemType = vfs.filesystemType,
                            isReadOnly = vfs.isReadOnly,
                            partitions = mounted.partitions,
                            currentPartitionIndex = mounted.partitionIndex,
                            currentPath = "/",
                            entries = emptyList(),
                            errorMessage = null
                        )
                    }

                    // Start HTTP streaming server sharing vfsMutex to prevent concurrent USB BOT races
                    try {
                        val server = LocalMediaStreamServer(vfs, vfsIoMutex = vfsMutex)
                        server.start()
                        streamServer = server
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (se: Exception) {
                        android.util.Log.w("FileExplorerVM", "Local media streaming server unavailable: ${se.message}")
                    }
                    true
                } catch (e: CancellationException) {
                    runCatching { streamServer?.close() }
                    streamServer = null
                    runCatching { mountedVfs?.close() }
                    activeVfs = null
                    runCatching { openedBlockDevice?.close() }
                    activeBlockDevice = null
                    mountedDeviceId = null
                    throw e
                } catch (e: Exception) {
                    runCatching { streamServer?.close() }
                    streamServer = null
                    runCatching { mountedVfs?.close() }
                    activeVfs = null
                    runCatching { openedBlockDevice?.close() }
                    activeBlockDevice = null
                    mountedDeviceId = null
                    _uiState.update {
                        it.copy(
                            isMounting = false,
                            errorMessage = "Erro ao acessar unidade USB: ${e.localizedMessage ?: e.message}"
                        )
                    }
                    false
                }
            }
            if (mountedSuccessfully) loadDirectory("/")
        }
    }

    fun switchPartition(index: Int) {
        val dev = currentStorageDevice ?: return
        mountDevice(dev, index, force = true)
    }

    fun retryMount(device: IStorageDevice) = mountDevice(device, force = true)

    fun loadDirectory(path: String) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoadingDirectory = true, errorMessage = null) }
            try {
                val (rawEntries, updatedFreeBytes) = vfsMutex.withLock {
                    val vfs = activeVfs ?: return@withLock null
                    val entries = vfs.listEntries(path)
                    entries to runCatching { vfs.freeSpaceBytes }.getOrDefault(-1L)
                } ?: run {
                    _uiState.update { it.copy(isLoadingDirectory = false) }
                    return@launch
                }

                val sorted = rawEntries.sortedWith(
                    compareByDescending<FsEntry> { it.isDirectory }
                        .thenBy { it.name.lowercase() }
                )

                val breadcrumbs = buildBreadcrumbs(path)
                _uiState.update {
                    it.copy(
                        isLoadingDirectory = false,
                        currentPath = path,
                        breadcrumbs = breadcrumbs,
                        entries = sorted,
                        freeSpaceBytes = if (updatedFreeBytes >= 0L) updatedFreeBytes else it.freeSpaceBytes,
                        contiguityInfo = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoadingDirectory = false,
                        errorMessage = "Erro ao ler a pasta: ${e.message}"
                    )
                }
            }
        }
    }

    fun navigateUp(): Boolean {
        val current = _uiState.value.currentPath
        if (current == "/" || current.isEmpty()) return false
        val parent = current.substringBeforeLast('/', "")
        val target = if (parent.isEmpty()) "/" else parent
        loadDirectory(target)
        return true
    }

    fun selectEntry(entry: FsEntry?) {
        contiguityJob?.cancel()
        _uiState.update { it.copy(selectedEntry = entry, contiguityInfo = null, isCheckingContiguity = false) }
        if (entry != null && !entry.isDirectory) {
            checkContiguity(entry)
        }
    }

    fun checkContiguity(entry: FsEntry) {
        contiguityJob?.cancel()
        contiguityJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isCheckingContiguity = true) }
            try {
                val info = vfsMutex.withLock {
                    val vfs = activeVfs ?: return@withLock null
                    vfs.checkContiguity(entry.fullPath)
                }
                _uiState.update {
                    if (it.selectedEntry?.fullPath == entry.fullPath) {
                        it.copy(isCheckingContiguity = false, contiguityInfo = info)
                    } else {
                        it.copy(isCheckingContiguity = false)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(isCheckingContiguity = false) }
            }
        }
    }

    fun getStreamUrl(entry: FsEntry): String? {
        val server = streamServer ?: return null
        if (!server.isRunning) return null
        return try {
            server.getStreamUrl(entry.fullPath)
        } catch (_: Exception) {
            null
        }
    }

    /** Imports files sequentially; cancels the entire remaining batch if the user cancels. */
    fun importFilesFromUris(uris: List<Uri>, contentResolver: ContentResolver) {
        if (uris.isEmpty()) return
        if (transferJob?.isActive == true) {
            notify("Já existe uma transferência em andamento.")
            return
        }
        val targetDir = _uiState.value.currentPath
        transferJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                var ok = 0
                for (uri in uris) {
                    val imported = importSingle(uri, contentResolver, targetDir)
                    if (imported) ok++
                    if (_uiState.value.activeTransfer?.status == TransferStatus.CANCELLED) break
                }
                _uiState.update { it.copy(activeTransfer = null) }
                if (_uiState.value.currentPath == targetDir) loadDirectory(targetDir)
                if (ok > 0) {
                    notify(
                        if (ok == uris.size) "$ok arquivo(s) copiado(s) para o USB."
                        else "$ok de ${uris.size} arquivo(s) copiado(s)."
                    )
                }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(activeTransfer = null) }
                if (_uiState.value.currentPath == targetDir) loadDirectory(targetDir)
            } finally {
                transferJob = null
            }
        }
    }

    private suspend fun importSingle(
        uri: Uri,
        contentResolver: ContentResolver,
        currentDir: String
    ): Boolean {
        return try {
            var fileName = "arquivo_usb"
            var totalBytes = 0L

            contentResolver.query(uri, null, null, null, null)?.use {
                if (it.moveToFirst()) {
                    val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIndex != -1 && !it.isNull(nameIndex)) {
                        fileName = it.getString(nameIndex) ?: fileName
                    }
                    if (sizeIndex != -1 && !it.isNull(sizeIndex)) {
                        totalBytes = it.getLong(sizeIndex)
                    }
                }
            }

            fileName = fileName.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().trimEnd('.')
                .ifEmpty { "arquivo_usb" }

            val inputStream = contentResolver.openInputStream(uri)
                ?: throw IOException("Não foi possível acessar o arquivo selecionado")

            inputStream.use { input ->
                vfsMutex.withLock {
                    val vfs = activeVfs ?: return@withLock false
                    if (vfs.isReadOnly) {
                        notify("A unidade USB está montada em modo somente leitura.")
                        return@withLock false
                    }
                    if (totalBytes > 0 && totalBytes > vfs.freeSpaceBytes) {
                        notify("Espaço insuficiente no USB para '$fileName'.")
                        return@withLock false
                    }
                    if (totalBytes >= 4L * 1024 * 1024 * 1024 && vfs.filesystemType == FilesystemType.FAT32) {
                        notify("'$fileName' tem 4 GB ou mais — o FAT32 não suporta. Use exFAT ou divida o arquivo.")
                        return@withLock false
                    }
                    transferManager.importFile(
                        vfs = vfs,
                        destinationDir = currentDir,
                        fileName = fileName,
                        inputStream = input,
                        totalBytes = totalBytes
                    ) { item ->
                        _uiState.update { it.copy(activeTransfer = item) }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            notify("Erro ao copiar arquivo para USB: ${e.message}")
            false
        }
    }

    fun exportFileToUri(entry: FsEntry, destinationUri: Uri, contentResolver: ContentResolver) {
        if (transferJob?.isActive == true) {
            notify("Já existe uma transferência em andamento.")
            return
        }
        transferJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val outputStream = contentResolver.openOutputStream(destinationUri)
                    ?: throw IOException("Não foi possível abrir o local de destino no celular")

                val success = outputStream.use { out ->
                    vfsMutex.withLock {
                        val vfs = activeVfs ?: return@withLock false
                        transferManager.exportFile(
                            vfs = vfs,
                            sourceVfsPath = entry.fullPath,
                            outputStream = out
                        ) { item ->
                            _uiState.update { it.copy(activeTransfer = item) }
                        }
                    }
                }

                if (success) {
                    notify("'${entry.name}' salvo no celular.")
                    delay(1200)
                }
                _uiState.update { it.copy(activeTransfer = null) }
            } catch (_: CancellationException) {
                _uiState.update { it.copy(activeTransfer = null) }
            } catch (e: Exception) {
                _uiState.update { it.copy(activeTransfer = null) }
                notify("Erro ao salvar arquivo no celular: ${e.message}")
            } finally {
                transferJob = null
            }
        }
    }

    fun cancelActiveTransfer() {
        _uiState.value.activeTransfer?.let { transferManager.cancelTransfer(it.id) }
        transferJob?.cancel()
    }

    fun createDirectory(folderName: String) {
        if (transferJob?.isActive == true) {
            notify("Aguarde a transferência terminar.")
            return
        }
        val trimmed = folderName.trim()
        if (trimmed.isEmpty()) return
        if (Regex("[\\\\/:*?\"<>|]").containsMatchIn(trimmed) || trimmed == "." || trimmed == "..") {
            notify("Nome de pasta inválido. Evite os caracteres \\ / : * ? \" < > |")
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                val current = _uiState.value.currentPath
                if (_uiState.value.entries.any { it.name.equals(trimmed, ignoreCase = true) }) {
                    notify("Já existe um item chamado '$trimmed'.")
                    return@launch
                }
                val targetPath = VfsPathUtils.join(current, trimmed)
                val success = vfsMutex.withLock {
                    val vfs = activeVfs ?: return@withLock false
                    if (vfs.isReadOnly) {
                        notify("A unidade USB está montada em modo somente leitura.")
                        return@withLock false
                    }
                    vfs.createDirectory(targetPath)
                }
                if (success) {
                    loadDirectory(current)
                } else {
                    notify("Não foi possível criar a pasta '$trimmed'.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notify("Erro ao criar pasta: ${e.message}")
            }
        }
    }

    fun deleteEntry(entry: FsEntry) {
        if (transferJob?.isActive == true) {
            notify("Aguarde a transferência terminar.")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val current = _uiState.value.currentPath
                val success = vfsMutex.withLock {
                    val vfs = activeVfs ?: return@withLock false
                    if (vfs.isReadOnly) {
                        notify("A unidade USB está montada em modo somente leitura.")
                        return@withLock false
                    }
                    vfs.deleteEntry(entry.fullPath)
                }
                if (success) {
                    _uiState.update { it.copy(selectedEntry = null) }
                    loadDirectory(current)
                    notify("'${entry.name}' excluído.")
                } else {
                    notify("Não foi possível excluir '${entry.name}'. Verifique se a pasta está vazia.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notify("Erro ao excluir: ${e.message}")
            }
        }
    }

    private fun buildBreadcrumbs(path: String): List<BreadcrumbItem> {
        if (path == "/" || path.isEmpty()) {
            return listOf(BreadcrumbItem("/", "Root"))
        }

        val items = mutableListOf(BreadcrumbItem("/", "Root"))
        val segments = path.split("/").filter { it.isNotEmpty() }
        var accumulated = ""

        for (seg in segments) {
            accumulated += "/$seg"
            items.add(BreadcrumbItem(accumulated, seg))
        }

        return items
    }

    override fun onCleared() {
        super.onCleared()
        mountJob?.cancel()
        loadJob?.cancel()
        contiguityJob?.cancel()
        transferJob?.cancel()
        closeResourcesLocked()
    }
}
