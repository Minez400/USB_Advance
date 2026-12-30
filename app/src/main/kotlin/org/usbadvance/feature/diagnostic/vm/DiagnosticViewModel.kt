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
import org.usbadvance.feature.diagnostic.engine.BenchmarkEngine
import org.usbadvance.feature.diagnostic.engine.BenchmarkResult
import org.usbadvance.feature.diagnostic.engine.BenchmarkStage
import org.usbadvance.feature.formatter.service.FormatForegroundService
import org.usbadvance.session.UsbSessionCoordinator

data class DiagnosticUiState(
    val isRunning: Boolean = false,
    val progressPct: Float = 0f,
    val stage: BenchmarkStage? = null,
    val result: BenchmarkResult? = null,
    val errorMessage: String? = null,
    val selectedBlockSize: Int = 1048576
)

class DiagnosticViewModel(
    private val sessionCoordinator: UsbSessionCoordinator,
    private val engine: BenchmarkEngine = BenchmarkEngine()
) : ViewModel() {

    private val _uiState = MutableStateFlow(DiagnosticUiState())
    val uiState: StateFlow<DiagnosticUiState> = _uiState.asStateFlow()

    private var benchmarkJob: Job? = null
    private var initializedBlockSize = false

    fun initializeBlockSize(defaultBlockSizeBytes: Int) {
        if (!initializedBlockSize) {
            initializedBlockSize = true
            val clamped = defaultBlockSizeBytes.coerceIn(512, BenchmarkEngine.MAX_SINGLE_BLOCK_BYTES)
            _uiState.update { it.copy(selectedBlockSize = clamped) }
        }
    }

    fun selectBlockSize(sizeBytes: Int) {
        if (_uiState.value.isRunning) return
        val clamped = sizeBytes.coerceIn(512, BenchmarkEngine.MAX_SINGLE_BLOCK_BYTES)
        _uiState.update { it.copy(selectedBlockSize = clamped) }
    }

    fun startBenchmark(context: Context, device: IStorageDevice, testSizeMb: Int = 32) {
        if (_uiState.value.isRunning || benchmarkJob?.isActive == true) return
        val appContext = context.applicationContext
        val blockSize = _uiState.value.selectedBlockSize

        _uiState.update {
            it.copy(
                isRunning = true,
                progressPct = 0f,
                stage = BenchmarkStage.READING,
                errorMessage = null
            )
        }

        FormatForegroundService.start(
            appContext,
            device.name,
            appContext.getString(R.string.service_operation_device, device.name)
        )

        benchmarkJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val res = sessionCoordinator.runExclusive(device.id, invalidatesPartitions = false) {
                    var blockDevice: IBlockDevice? = null
                    try {
                        blockDevice = device.openBlockDevice()
                        engine.runBenchmark(
                            blockDevice = blockDevice,
                            testSizeMb = testSizeMb,
                            blockSizeBytes = blockSize
                        ) { pct, stage ->
                            _uiState.update { it.copy(progressPct = pct, stage = stage) }
                        }
                    } finally {
                        try {
                            blockDevice?.close()
                        } catch (_: Exception) {
                        }
                    }
                }
                _uiState.update { it.copy(result = res, errorMessage = null) }
            } catch (_: CancellationException) {
                _uiState.update {
                    it.copy(
                        stage = null,
                        errorMessage = appContext.getString(R.string.iso_cancelled_by_user)
                    )
                }
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: e.message ?: ""
                _uiState.update {
                    it.copy(
                        stage = null,
                        errorMessage = appContext.getString(R.string.diagnostic_failed, msg)
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    benchmarkJob = null
                    _uiState.update { it.copy(isRunning = false) }
                    FormatForegroundService.stop(appContext)
                }
            }
        }
    }

    fun cancelBenchmark() {
        benchmarkJob?.cancel()
    }

    override fun onCleared() {
        super.onCleared()
        benchmarkJob?.cancel()
    }
}
