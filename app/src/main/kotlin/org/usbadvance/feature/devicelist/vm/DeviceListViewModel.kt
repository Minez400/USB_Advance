package org.usbadvance.feature.devicelist.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.usbadvance.core.storage.api.IStorageDevice
import org.usbadvance.core.storage.api.StorageBusType
import org.usbadvance.core.usb.detector.UsbHostDetector
import org.usbadvance.session.UsbSessionCoordinator
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

sealed class DeviceListError {
    object PermissionDenied : DeviceListError()
    object ZeroCapacity : DeviceListError()
    data class RefreshFailed(val detail: String) : DeviceListError()
}

data class DeviceListUiState(
    val isLoading: Boolean = false,
    val devices: List<IStorageDevice> = emptyList(),
    val error: DeviceListError? = null
)

class DeviceListViewModel(
    private val usbHostDetector: UsbHostDetector,
    private val sessionCoordinator: UsbSessionCoordinator
) : ViewModel() {

    private val _uiState = MutableStateFlow(DeviceListUiState(isLoading = true))
    val uiState: StateFlow<DeviceListUiState> = _uiState.asStateFlow()

    private val attemptedAutoConnectIds = ConcurrentHashMap.newKeySet<String>()
    private val isAutoConnecting = AtomicBoolean(false)

    init {
        startListening()
    }

    private fun startListening() {
        viewModelScope.launch {
            usbHostDetector.startListening()
            usbHostDetector.connectedDevices.collect { deviceList ->
                val currentIds = deviceList.map { it.id }.toSet()
                attemptedAutoConnectIds.retainAll(currentIds)

                _uiState.update {
                    it.copy(
                        isLoading = false,
                        devices = deviceList,
                        error = null
                    )
                }

                maybeAutoConnectNext(deviceList)
            }
        }
    }

    private fun maybeAutoConnectNext(deviceList: List<IStorageDevice>) {
        val pendingDevice = deviceList.firstOrNull {
            it.busType == StorageBusType.USB &&
                it.geometry.capacityBytes <= 0 &&
                !attemptedAutoConnectIds.contains(it.id)
        } ?: return

        if (!isAutoConnecting.compareAndSet(false, true)) return
        attemptedAutoConnectIds.add(pendingDevice.id)

        viewModelScope.launch {
            try {
                val granted = usbHostDetector.requestPermission(pendingDevice)
                if (granted) {
                    val refreshedDevices = usbHostDetector.refreshDevicesAsync()
                    _uiState.update {
                        it.copy(
                            devices = refreshedDevices,
                            error = null
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            } finally {
                isAutoConnecting.set(false)
                // Check if another USB drive arrived while the first permission dialog was open
                maybeAutoConnectNext(_uiState.value.devices)
            }
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(error = null) }
    }

    fun refresh() {
        attemptedAutoConnectIds.clear()
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            try {
                val devices = usbHostDetector.refreshDevicesAsync()
                _uiState.update {
                    it.copy(
                        devices = devices,
                        error = null
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(error = DeviceListError.RefreshFailed(e.localizedMessage ?: e.message ?: ""))
                }
            } finally {
                _uiState.update { it.copy(isLoading = false) }
            }
        }
    }

    fun selectDevice(device: IStorageDevice, onDeviceReady: (IStorageDevice) -> Unit) {
        if (device.busType == StorageBusType.USB && device.geometry.capacityBytes <= 0) {
            viewModelScope.launch {
                _uiState.update { it.copy(isLoading = true, error = null) }
                try {
                    val granted = usbHostDetector.requestPermission(device)
                    if (granted) {
                        val refreshedDevices = usbHostDetector.refreshDevicesAsync()
                        val updated = refreshedDevices.firstOrNull { it.id == device.id }
                        _uiState.update {
                            it.copy(
                                devices = refreshedDevices,
                                isLoading = false,
                                error = if (updated == null || updated.geometry.capacityBytes <= 0) {
                                    DeviceListError.ZeroCapacity
                                } else null
                            )
                        }
                        if (updated != null && updated.geometry.capacityBytes > 0) {
                            onDeviceReady(updated)
                        }
                    } else {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                error = DeviceListError.PermissionDenied
                            )
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = DeviceListError.RefreshFailed(e.localizedMessage ?: e.message ?: "")
                        )
                    }
                }
            }
        } else if (device.geometry.capacityBytes > 0) {
            onDeviceReady(device)
        }
    }

    suspend fun ejectDevice(device: IStorageDevice): Boolean {
        return sessionCoordinator.runExclusive(device.id, invalidatesPartitions = false) {
            usbHostDetector.ejectDevice(device)
        }
    }
}
