package org.usbadvance.feature.retro.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.usbadvance.core.retro.ps2.UlCfgManager
import org.usbadvance.core.retro.ps2.UlGameEntry
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.api.IStorageDevice
import org.usbadvance.core.vfs.VfsFactory
import org.usbadvance.core.vfs.api.IVirtualFileSystem
import org.usbadvance.core.vfs.model.ContiguityInfo
import org.usbadvance.core.vfs.model.FsEntry
import org.usbadvance.session.UsbSessionCoordinator

sealed class RetroGameItem {
    abstract val id: String
    abstract val title: String
    abstract val sizeBytes: Long

    data class UlGame(
        val entry: UlGameEntry
    ) : RetroGameItem() {
        override val id: String get() = "ul:${entry.imagePrefix}:${entry.title}"
        override val title: String get() = entry.title
        override val sizeBytes: Long get() = entry.sizeBytes
    }

    data class IsoGame(
        val fsEntry: FsEntry,
        val contiguity: ContiguityInfo?,
        val sourceFolder: String
    ) : RetroGameItem() {
        override val id: String get() = "iso:${fsEntry.fullPath}"
        override val title: String get() = fsEntry.name.removeSuffix(".${fsEntry.extension}")
        override val sizeBytes: Long get() = fsEntry.sizeBytes
    }
}

data class RetroHubUiState(
    val isLoading: Boolean = false,
    val games: List<RetroGameItem> = emptyList(),
    val totalGamesCount: Int = 0,
    val ulGamesCount: Int = 0,
    val isoGamesCount: Int = 0,
    val fragmentedCount: Int = 0,
    val selectedGame: RetroGameItem? = null,
    val errorMessage: String? = null
)

class RetroHubViewModel(
    private val sessionCoordinator: UsbSessionCoordinator,
    private val ulCfgManager: UlCfgManager = UlCfgManager()
) : ViewModel() {

    private val _uiState = MutableStateFlow(RetroHubUiState())
    val uiState: StateFlow<RetroHubUiState> = _uiState.asStateFlow()

    private val scanMutex = Mutex()
    private var loadJob: Job? = null

    init {
        sessionCoordinator.registerReaderReleaser {
            loadJob?.cancel()
        }
    }

    /**
     * Scans `ul.cfg`, `/DVD`, and `/CD` on [device], closing the VFS and USB block device
     * immediately once scanning finishes so no exclusive USB handle is held idle.
     */
    fun loadGames(device: IStorageDevice) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            scanMutex.withLock {
                var blockDevice: IBlockDevice? = null
                var vfs: IVirtualFileSystem? = null
                try {
                    sessionCoordinator.releaseReaders(device.id)
                    blockDevice = device.openBlockDevice()

                    val mountResult = VfsFactory.mountBestPartition(
                        blockDevice = blockDevice,
                        knownPartitions = device.partitions
                    )
                    val mounted = mountResult.getOrNull()
                    if (mounted == null) {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                errorMessage = mountResult.exceptionOrNull()?.message
                                    ?: "Não foi possível montar a unidade exFAT/FAT32/NTFS para buscar jogos."
                            )
                        }
                        return@withLock
                    }
                    vfs = mounted.vfs

                    val items = mutableListOf<RetroGameItem>()

                    // 1. Scan ul.cfg catalog (USBUtil format)
                    val ulGames = ulCfgManager.readCatalogFromVfs(vfs)
                    for (ul in ulGames) {
                        items.add(RetroGameItem.UlGame(ul))
                    }

                    // 2. Scan /DVD and /CD folders for direct ISOs
                    val dvdEntries = try {
                        vfs.listEntries("/DVD").filter { it.isDiscImage }.map { it to "/DVD" }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }

                    val cdEntries = try {
                        vfs.listEntries("/CD").filter { it.isDiscImage }.map { it to "/CD" }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }

                    var fragmented = 0
                    val allIsos = dvdEntries + cdEntries
                    for ((iso, folder) in allIsos) {
                        val contiguity = try {
                            vfs.checkContiguity(iso.fullPath)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }

                        if (contiguity != null && !contiguity.isContiguous) {
                            fragmented++
                        }

                        items.add(RetroGameItem.IsoGame(iso, contiguity, folder))
                    }

                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            games = items,
                            totalGamesCount = items.size,
                            ulGamesCount = ulGames.size,
                            isoGamesCount = allIsos.size,
                            fragmentedCount = fragmented
                        )
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = "Erro ao buscar jogos: ${e.message}"
                        )
                    }
                } finally {
                    runCatching { vfs?.close() }
                    runCatching { blockDevice?.close() }
                }
            }
        }
    }

    fun selectGame(game: RetroGameItem?) {
        _uiState.update { it.copy(selectedGame = game) }
    }

    override fun onCleared() {
        super.onCleared()
        loadJob?.cancel()
    }
}
