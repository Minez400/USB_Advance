package org.usbadvance.feature.formatter.vm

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
import org.usbadvance.core.partition.PartitionManager
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.api.IStorageDevice
import org.usbadvance.core.storage.model.ErrorCode
import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.storage.model.FormatOptions
import org.usbadvance.core.storage.model.FormatProgress
import org.usbadvance.core.storage.model.FormatResult
import org.usbadvance.core.storage.model.FormatStage
import org.usbadvance.core.storage.model.PartitionTableType
import org.usbadvance.core.storage.model.ValidationResult
import org.usbadvance.core.storage.provider.FilesystemRegistry
import org.usbadvance.feature.formatter.service.FormatForegroundService
import org.usbadvance.session.UsbSessionCoordinator

sealed class FormatterStep {
    object Configuration : FormatterStep()
    object SafetyConfirmation : FormatterStep()
    object Executing : FormatterStep()
    data class Completed(val result: FormatResult) : FormatterStep()
}

data class FormatterUiState(
    val step: FormatterStep = FormatterStep.Configuration,
    val device: IStorageDevice? = null,
    val options: FormatOptions = FormatOptions(FilesystemType.FAT32),
    val validationResult: ValidationResult = ValidationResult.valid(),
    val progress: FormatProgress = FormatProgress(FormatStage.INITIALIZING, "", 0.0f),
    val errorMessage: String? = null
)

class FormatterViewModel(
    private val sessionCoordinator: UsbSessionCoordinator,
    private val partitionManager: PartitionManager = PartitionManager()
) : ViewModel() {

    private val _uiState = MutableStateFlow(FormatterUiState())
    val uiState: StateFlow<FormatterUiState> = _uiState.asStateFlow()

    private var formatJob: Job? = null

    fun selectDevice(
        device: IStorageDevice,
        preferredFs: String? = null,
        preferredQuickFormat: Boolean? = null
    ) {
        if (formatJob?.isActive == true) return
        val fsType = when (preferredFs?.uppercase()) {
            "EXFAT" -> FilesystemType.EXFAT
            "NTFS" -> FilesystemType.NTFS
            "EXT4" -> FilesystemType.EXT4
            "FAT16" -> FilesystemType.FAT16
            else -> FilesystemType.FAT32
        }
        val quick = preferredQuickFormat ?: true
        val defaultOptions = FormatOptions.defaultFor(fsType).copy(
            quickFormat = quick,
            wipeSectors = !quick
        )
        _uiState.update {
            it.copy(
                device = device,
                options = defaultOptions,
                step = FormatterStep.Configuration,
                errorMessage = null
            )
        }
        validate()
    }

    fun updateFilesystem(fs: FilesystemType) {
        _uiState.update {
            it.copy(
                options = it.options.copy(
                    filesystemType = fs,
                    clusterSizeBytes = 0 // 0 = Automatic cluster size selection
                )
            )
        }
        validate()
    }

    fun updatePartitionTable(table: PartitionTableType) {
        _uiState.update { it.copy(options = it.options.copy(partitionTableType = table)) }
        validate()
    }

    fun updateVolumeLabel(label: String) {
        _uiState.update { it.copy(options = it.options.copy(volumeLabel = label)) }
        validate()
    }

    fun updateQuickFormat(quick: Boolean) {
        _uiState.update {
            it.copy(options = it.options.copy(quickFormat = quick, wipeSectors = !quick))
        }
    }

    private fun validate(): Boolean {
        val state = _uiState.value
        val device = state.device ?: return false
        val provider = FilesystemRegistry.get(state.options.filesystemType) ?: return false

        if (device.geometry.capacityBytes <= 0) {
            val validation = ValidationResult.invalidWithKeys(
                errors = listOf("Device capacity could not be detected. Reconnect OTG adapter."),
                errorKeys = listOf("validation_err_zero_capacity")
            )
            _uiState.update { it.copy(validationResult = validation) }
            return false
        }

        val validation = provider.validateOptions(state.options, device.geometry.capacityBytes)
        _uiState.update { it.copy(validationResult = validation) }
        return validation.isValid
    }

    fun proceedToConfirmation() {
        if (validate()) {
            _uiState.update { it.copy(step = FormatterStep.SafetyConfirmation) }
        }
    }

    fun cancelConfirmation() {
        _uiState.update { it.copy(step = FormatterStep.Configuration) }
    }

    fun startFormat(context: Context) {
        if (_uiState.value.step is FormatterStep.Executing || formatJob?.isActive == true) return
        val device = _uiState.value.device ?: return
        val options = _uiState.value.options
        val appContext = context.applicationContext

        _uiState.update {
            it.copy(
                step = FormatterStep.Executing,
                progress = FormatProgress(
                    stage = FormatStage.INITIALIZING,
                    stageDescription = appContext.getString(R.string.progress_preparing),
                    percentage = 0.0f
                )
            )
        }
        FormatForegroundService.start(appContext, device.name)

        formatJob = viewModelScope.launch {
            try {
                val result = sessionCoordinator.runExclusive(device.id, invalidatesPartitions = true) {
                    executeFormatInternal(appContext, device, options)
                }
                _uiState.update {
                    it.copy(
                        step = FormatterStep.Completed(result),
                        errorMessage = if (result is FormatResult.Failure) result.errorMessage else null
                    )
                }
            } finally {
                withContext(NonCancellable) {
                    formatJob = null
                    FormatForegroundService.stop(appContext)
                }
            }
        }
    }

    private suspend fun executeFormatInternal(
        appContext: Context,
        device: IStorageDevice,
        options: FormatOptions
    ): FormatResult = withContext(Dispatchers.IO) {
        var blockDevice: IBlockDevice? = null
        try {
            blockDevice = device.openBlockDevice()

            if (blockDevice.isWriteProtected()) {
                return@withContext FormatResult.Failure(
                    errorCode = ErrorCode.WRITE_PROTECTED,
                    errorMessage = appContext.getString(R.string.format_error_wp),
                    canRetry = false
                )
            }

            _uiState.update {
                it.copy(
                    progress = FormatProgress(
                        stage = FormatStage.CREATING_PARTITION_TABLE,
                        stageDescription = "Writing partition table (${options.partitionTableType.name})...",
                        percentage = 10.0f
                    )
                )
            }

            val partition = partitionManager.createSinglePartition(
                blockDevice = blockDevice,
                tableType = options.partitionTableType,
                fsType = options.filesystemType,
                volumeLabel = options.volumeLabel
            )

            val provider = FilesystemRegistry.get(options.filesystemType)
                ?: return@withContext FormatResult.Failure(
                    errorCode = ErrorCode.INTERNAL_NATIVE_ERROR,
                    errorMessage = appContext.getString(R.string.format_error_provider_not_found)
                )

            provider.format(
                blockDevice = blockDevice,
                partition = partition,
                options = options,
                progressCallback = { p ->
                    _uiState.update { it.copy(progress = p) }
                }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FormatResult.Failure(
                errorCode = ErrorCode.IO_ERROR,
                errorMessage = appContext.getString(R.string.format_error_failed, e.message ?: "Unknown error"),
                cause = e
            )
        } finally {
            try {
                blockDevice?.close()
            } catch (_: Exception) {
            }
        }
    }
}
