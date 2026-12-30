package org.usbadvance.feature.formatter.vm

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.usbadvance.R
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.api.IStorageDevice
import org.usbadvance.feature.formatter.engine.IsoBurnProgress
import org.usbadvance.feature.formatter.engine.IsoBurnResult
import org.usbadvance.feature.formatter.engine.IsoWriterEngine
import org.usbadvance.feature.formatter.service.FormatForegroundService
import org.usbadvance.session.UsbSessionCoordinator

data class IsoBurnerState(
    val selectedUri: Uri? = null,
    val fileName: String? = null,
    val fileSizeBytes: Long = 0L,
    val isLoadingFileInfo: Boolean = false,
    val unknownSizeError: Boolean = false,
    val isBurning: Boolean = false,
    val isCancelling: Boolean = false,
    val burnProgress: IsoBurnProgress? = null,
    val burnResult: IsoBurnResult? = null,
    val showConfirmDialog: Boolean = false
)

class IsoBurnerViewModel(
    private val sessionCoordinator: UsbSessionCoordinator,
    private val isoEngine: IsoWriterEngine = IsoWriterEngine()
) : ViewModel() {
    private val _uiState = MutableStateFlow(IsoBurnerState())
    val uiState: StateFlow<IsoBurnerState> = _uiState.asStateFlow()

    private var burnJob: Job? = null
    private var fileInfoJob: Job? = null
    @Volatile
    private var pendingCancelMessage: String? = null

    fun onFileSelected(context: Context, uri: Uri?) {
        if (uri == null || _uiState.value.isBurning) return
        val appContext = context.applicationContext
        fileInfoJob?.cancel()
        _uiState.update {
            it.copy(
                selectedUri = uri,
                isLoadingFileInfo = true,
                unknownSizeError = false,
                burnResult = null,
                burnProgress = null
            )
        }
        fileInfoJob = viewModelScope.launch(Dispatchers.IO) {
            val (name, size) = IsoWriterEngine.queryFileInfo(appContext.contentResolver, uri)
            _uiState.update {
                it.copy(
                    fileName = name,
                    fileSizeBytes = size,
                    isLoadingFileInfo = false,
                    unknownSizeError = size <= 0L
                )
            }
        }
    }

    fun showConfirmation() {
        if (_uiState.value.isBurning) return
        _uiState.update { it.copy(showConfirmDialog = true) }
    }

    fun hideConfirmation() {
        _uiState.update { it.copy(showConfirmDialog = false) }
    }

    fun startBurn(context: Context, device: IStorageDevice) {
        val state = _uiState.value
        if (state.isBurning || burnJob?.isActive == true) return
        val uri = state.selectedUri ?: return
        val size = state.fileSizeBytes
        if (size <= 0L) return
        val appContext = context.applicationContext
        pendingCancelMessage = null

        _uiState.update {
            it.copy(
                showConfirmDialog = false,
                isBurning = true,
                isCancelling = false,
                burnResult = null,
                burnProgress = null
            )
        }

        FormatForegroundService.start(
            appContext,
            device.name,
            appContext.getString(R.string.service_operation_device, device.name)
        )

        burnJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val res = sessionCoordinator.runExclusive(device.id, invalidatesPartitions = true) {
                    var blockDevice: IBlockDevice? = null
                    try {
                        blockDevice = device.openBlockDevice()
                        isoEngine.burnImage(
                            contentResolver = appContext.contentResolver,
                            imageUri = uri,
                            imageSizeBytes = size,
                            blockDevice = blockDevice,
                            onProgress = { prog ->
                                _uiState.update { it.copy(burnProgress = prog) }
                            }
                        )
                    } finally {
                        try {
                            blockDevice?.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                _uiState.update { it.copy(burnResult = res) }
            } catch (_: CancellationException) {
                val cancelMsg = pendingCancelMessage ?: appContext.getString(R.string.iso_cancelled_by_user)
                _uiState.update {
                    it.copy(
                        burnResult = IsoBurnResult(
                            success = false,
                            totalBytesWritten = it.burnProgress?.bytesWritten ?: 0L,
                            durationSeconds = 0.0,
                            averageSpeedMbPerSec = 0.0,
                            errorMessage = cancelMsg
                        )
                    )
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        burnResult = IsoBurnResult(
                            success = false,
                            totalBytesWritten = 0,
                            durationSeconds = 0.0,
                            averageSpeedMbPerSec = 0.0,
                            errorMessage = e.message ?: appContext.getString(R.string.iso_burn_default_error)
                        )
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    burnJob = null
                    pendingCancelMessage = null
                    _uiState.update { it.copy(isBurning = false, isCancelling = false) }
                    FormatForegroundService.stop(appContext)
                }
            }
        }
    }

    fun cancelBurn(cancelMessage: String) {
        if (burnJob?.isActive != true) return
        pendingCancelMessage = cancelMessage
        _uiState.update { it.copy(isCancelling = true) }
        burnJob?.cancel()
    }

    override fun onCleared() {
        super.onCleared()
        fileInfoJob?.cancel()
        burnJob?.cancel()
    }
}
