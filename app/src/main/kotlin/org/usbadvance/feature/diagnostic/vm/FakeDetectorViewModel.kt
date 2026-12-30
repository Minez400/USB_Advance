package org.usbadvance.feature.diagnostic.vm

import android.content.Context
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
import org.usbadvance.feature.diagnostic.engine.FakeCapacityDetector
import org.usbadvance.feature.diagnostic.engine.FakeDetectionResult
import org.usbadvance.feature.diagnostic.ui.FakeScanMode
import org.usbadvance.feature.formatter.service.FormatForegroundService
import org.usbadvance.session.UsbSessionCoordinator

data class FakeDetectorUiState(
    val isRunning: Boolean = false,
    val progressPct: Float = 0f,
    val statusText: String = "",
    val errorMessage: String? = null,
    val result: FakeDetectionResult? = null,
    val scanMode: FakeScanMode = FakeScanMode.QUICK_PROBE,
    val selectedBlockSize: Int = 1048576,
    val selectedLimitGb: Long = 0L,
    val showConfirmDialog: Boolean = false
)

class FakeDetectorViewModel(
    private val sessionCoordinator: UsbSessionCoordinator,
    private val detector: FakeCapacityDetector = FakeCapacityDetector()
) : ViewModel() {

    private val _uiState = MutableStateFlow(FakeDetectorUiState())
    val uiState: StateFlow<FakeDetectorUiState> = _uiState.asStateFlow()

    private var scanJob: Job? = null

    fun selectScanMode(mode: FakeScanMode) {
        if (_uiState.value.isRunning) return
        _uiState.update { it.copy(scanMode = mode) }
    }

    fun selectBlockSize(sizeBytes: Int) {
        if (_uiState.value.isRunning) return
        _uiState.update { it.copy(selectedBlockSize = sizeBytes) }
    }

    fun selectLimitGb(limitGb: Long) {
        if (_uiState.value.isRunning) return
        _uiState.update { it.copy(selectedLimitGb = limitGb) }
    }

    fun requestStartScan() {
        if (_uiState.value.isRunning) return
        _uiState.update { it.copy(showConfirmDialog = true) }
    }

    fun dismissConfirmation() {
        _uiState.update { it.copy(showConfirmDialog = false) }
    }

    fun confirmAndStartScan(context: Context, device: IStorageDevice) {
        val current = _uiState.value
        if (current.isRunning || scanJob?.isActive == true) return
        val appContext = context.applicationContext
        val mode = current.scanMode
        val blockSize = current.selectedBlockSize
        val limitGb = current.selectedLimitGb

        _uiState.update {
            it.copy(
                showConfirmDialog = false,
                isRunning = true,
                progressPct = 0f,
                statusText = appContext.getString(R.string.fake_detector_ready),
                errorMessage = null,
                result = null
            )
        }

        FormatForegroundService.start(
            appContext,
            device.name,
            appContext.getString(R.string.service_operation_device, device.name)
        )

        scanJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val probeResult = sessionCoordinator.runExclusive(
                    deviceId = device.id,
                    invalidatesPartitions = (mode == FakeScanMode.FULL_VERIFY)
                ) {
                    var blockDevice: IBlockDevice? = null
                    try {
                        blockDevice = device.openBlockDevice()
                        if (mode == FakeScanMode.FULL_VERIFY) {
                            val maxBytes = if (limitGb <= 0L) {
                                device.geometry.capacityBytes
                            } else {
                                limitGb * 1024L * 1024L * 1024L
                            }
                            detector.runFullFillTest(
                                blockDevice = blockDevice,
                                blockSizeBytes = blockSize,
                                maxTestBytes = maxBytes
                            ) { pct, desc ->
                                _uiState.update { it.copy(progressPct = pct, statusText = desc) }
                            }
                        } else {
                            detector.runQuickProbe(blockDevice) { pct, desc ->
                                _uiState.update { it.copy(progressPct = pct, statusText = desc) }
                            }
                        }
                    } finally {
                        try {
                            blockDevice?.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                _uiState.update { it.copy(result = probeResult, errorMessage = null) }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(errorMessage = appContext.getString(R.string.iso_cancelled_by_user))
                }
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: e.message ?: ""
                _uiState.update {
                    it.copy(errorMessage = appContext.getString(R.string.fake_detector_status_error, msg))
                }
            } finally {
                withContext(NonCancellable) {
                    scanJob = null
                    _uiState.update { it.copy(isRunning = false) }
                    FormatForegroundService.stop(appContext)
                }
            }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
    }

    override fun onCleared() {
        super.onCleared()
        scanJob?.cancel()
    }
}
