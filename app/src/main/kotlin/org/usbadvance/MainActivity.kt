package org.usbadvance

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.usbadvance.core.storage.api.IStorageDevice
import org.usbadvance.core.usb.detector.UsbHostDetector
import org.usbadvance.feature.devicelist.ui.DeviceHubScreen
import org.usbadvance.feature.devicelist.vm.DeviceListViewModel
import org.usbadvance.feature.diagnostic.ui.DiagnosticScreen
import org.usbadvance.feature.diagnostic.ui.FakeDetectorScreen
import org.usbadvance.feature.diagnostic.vm.DiagnosticViewModel
import org.usbadvance.feature.diagnostic.vm.FakeDetectorViewModel
import org.usbadvance.feature.explorer.ui.FileExplorerScreen
import org.usbadvance.feature.explorer.vm.FileExplorerViewModel
import org.usbadvance.feature.formatter.ui.FormatWizardScreen
import org.usbadvance.feature.formatter.ui.IsoBurnerScreen
import org.usbadvance.feature.formatter.vm.FormatterViewModel
import org.usbadvance.feature.formatter.vm.IsoBurnerViewModel
import org.usbadvance.feature.retro.ui.RetroHubScreen
import org.usbadvance.feature.retro.vm.RetroHubViewModel
import org.usbadvance.feature.settings.data.SettingsManager
import org.usbadvance.feature.settings.model.AppSettings
import org.usbadvance.feature.settings.vm.SettingsViewModel
import org.usbadvance.session.UsbSessionCoordinator
import org.usbadvance.ui.MainScreen
import org.usbadvance.ui.overlay.DeveloperPerformanceOverlay
import org.usbadvance.ui.theme.UsbAdvanceTheme

/**
 * Holds process-lifetime objects that must survive Activity recreation
 * (rotation, locale switch, dark mode, returning from the SAF picker under memory pressure).
 */
class AppSessionViewModel(app: Application) : AndroidViewModel(app) {
    val usbHostDetector = UsbHostDetector(app.applicationContext)
    val sessionCoordinator = UsbSessionCoordinator(
        onPartitionsInvalidated = { deviceId ->
            usbHostDetector.invalidateDeviceCache(deviceId)
            usbHostDetector.refreshDevicesAsync()
        }
    )
    var selectedDevice by mutableStateOf<IStorageDevice?>(null)

    override fun onCleared() {
        super.onCleared()
        usbHostDetector.stopListening()
    }
}

class MainActivity : AppCompatActivity() {

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* User decision respected; foreground service still functions silently if denied */ }

    private val session: AppSessionViewModel by viewModels()
    private val deviceListViewModel: DeviceListViewModel by viewModels {
        viewModelFactory {
            initializer { DeviceListViewModel(session.usbHostDetector, session.sessionCoordinator) }
        }
    }
    private val formatterViewModel: FormatterViewModel by viewModels {
        viewModelFactory { initializer { FormatterViewModel(session.sessionCoordinator) } }
    }
    private val isoBurnerViewModel: IsoBurnerViewModel by viewModels {
        viewModelFactory { initializer { IsoBurnerViewModel(session.sessionCoordinator) } }
    }
    private val diagnosticViewModel: DiagnosticViewModel by viewModels {
        viewModelFactory { initializer { DiagnosticViewModel(session.sessionCoordinator) } }
    }
    private val fakeDetectorViewModel: FakeDetectorViewModel by viewModels {
        viewModelFactory { initializer { FakeDetectorViewModel(session.sessionCoordinator) } }
    }
    private val fileExplorerViewModel: FileExplorerViewModel by viewModels {
        viewModelFactory { initializer { FileExplorerViewModel(session.sessionCoordinator) } }
    }
    private val retroHubViewModel: RetroHubViewModel by viewModels {
        viewModelFactory { initializer { RetroHubViewModel(session.sessionCoordinator) } }
    }
    private val settingsViewModel: SettingsViewModel by viewModels {
        viewModelFactory { initializer { SettingsViewModel(SettingsManager.getInstance(applicationContext)) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        setContent {
            val appSettings by settingsViewModel.settings.collectAsStateWithLifecycle()

            UsbAdvanceTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        UsbAdvanceNavGraph(
                            session = session,
                            appSettings = appSettings,
                            deviceListViewModel = deviceListViewModel,
                            formatterViewModel = formatterViewModel,
                            isoBurnerViewModel = isoBurnerViewModel,
                            diagnosticViewModel = diagnosticViewModel,
                            fakeDetectorViewModel = fakeDetectorViewModel,
                            fileExplorerViewModel = fileExplorerViewModel,
                            retroHubViewModel = retroHubViewModel,
                            settingsViewModel = settingsViewModel
                        )

                        DeveloperPerformanceOverlay(
                            visible = appSettings.developerMode,
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .statusBarsPadding()
                                .padding(top = 8.dp)
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        session.usbHostDetector.refreshDevices()
    }
}

/** Renders [content] with the selected device, or returns to the main screen if it was lost. */
@Composable
private fun RequireDevice(
    device: IStorageDevice?,
    navController: NavHostController,
    content: @Composable (IStorageDevice) -> Unit
) {
    if (device != null) {
        content(device)
    } else {
        LaunchedEffect(Unit) {
            if (!navController.popBackStack("main_screen", inclusive = false)) {
                navController.navigate("main_screen") { launchSingleTop = true }
            }
        }
    }
}

/**
 * Isolated observer that reacts to physical USB detach events without causing the entire
 * [NavHost] to recompose whenever [DeviceListViewModel.uiState] updates.
 */
@Composable
private fun DeviceDetachWatcher(
    session: AppSessionViewModel,
    deviceListViewModel: DeviceListViewModel,
    navController: NavHostController
) {
    val deviceState by deviceListViewModel.uiState.collectAsStateWithLifecycle()
    val connectedDevices = deviceState.devices
    val current = session.selectedDevice

    LaunchedEffect(connectedDevices, current) {
        if (current != null && !connectedDevices.any { it.id == current.id }) {
            session.sessionCoordinator.releaseReaders(current.id)
            session.selectedDevice = null
            navController.popBackStack("main_screen", inclusive = false)
        } else if (current != null) {
            // Keep selectedDevice synced with fresh partitions after format/ISO refresh
            val refreshed = connectedDevices.firstOrNull { it.id == current.id }
            if (refreshed != null && refreshed != current) {
                session.selectedDevice = refreshed
            }
        }
    }
}

@Composable
fun UsbAdvanceNavGraph(
    session: AppSessionViewModel,
    appSettings: AppSettings,
    deviceListViewModel: DeviceListViewModel,
    formatterViewModel: FormatterViewModel,
    isoBurnerViewModel: IsoBurnerViewModel,
    diagnosticViewModel: DiagnosticViewModel,
    fakeDetectorViewModel: FakeDetectorViewModel,
    fileExplorerViewModel: FileExplorerViewModel,
    retroHubViewModel: RetroHubViewModel,
    settingsViewModel: SettingsViewModel
) {
    val navController = rememberNavController()
    var selectedDevice by session::selectedDevice

    DeviceDetachWatcher(
        session = session,
        deviceListViewModel = deviceListViewModel,
        navController = navController
    )

    fun selectAndNavigate(device: IStorageDevice, route: String, onReady: (IStorageDevice) -> Unit = {}) {
        deviceListViewModel.selectDevice(device) { readyDevice ->
            selectedDevice = readyDevice
            onReady(readyDevice)
            navController.navigate(route) { launchSingleTop = true }
        }
    }

    NavHost(
        navController = navController,
        startDestination = "main_screen"
    ) {
        composable("main_screen") {
            MainScreen(
                deviceListViewModel = deviceListViewModel,
                settingsViewModel = settingsViewModel,
                onDeviceSelected = { device ->
                    selectAndNavigate(device, "device_hub") { readyDevice ->
                        formatterViewModel.selectDevice(
                            device = readyDevice,
                            preferredFs = appSettings.defaultFileSystem,
                            preferredQuickFormat = appSettings.defaultQuickFormat
                        )
                    }
                },
                onNavigateToExplorer = { device -> selectAndNavigate(device, "file_explorer") },
                onNavigateToBenchmark = { device -> selectAndNavigate(device, "diagnostic") },
                onNavigateToFakeDetector = { device -> selectAndNavigate(device, "fake_detector") }
            )
        }

        composable("device_hub") {
            RequireDevice(selectedDevice, navController) { dev ->
                DeviceHubScreen(
                    device = dev,
                    onNavigateToFormat = {
                        formatterViewModel.selectDevice(
                            device = dev,
                            preferredFs = appSettings.defaultFileSystem,
                            preferredQuickFormat = appSettings.defaultQuickFormat
                        )
                        navController.navigate("format_wizard") { launchSingleTop = true }
                    },
                    onNavigateToIsoBurner = {
                        navController.navigate("iso_burner") { launchSingleTop = true }
                    },
                    onNavigateToExplorer = {
                        navController.navigate("file_explorer") { launchSingleTop = true }
                    },
                    onNavigateToRetroHub = {
                        navController.navigate("retro_hub") { launchSingleTop = true }
                    },
                    onNavigateToFakeDetector = {
                        navController.navigate("fake_detector") { launchSingleTop = true }
                    },
                    onNavigateToBenchmark = {
                        navController.navigate("diagnostic") { launchSingleTop = true }
                    },
                    onEjectDevice = {
                        val ejected = deviceListViewModel.ejectDevice(dev)
                        if (ejected) selectedDevice = null
                        ejected
                    },
                    onBack = { navController.popBackStack() }
                )
            }
        }

        composable("file_explorer") {
            RequireDevice(selectedDevice, navController) { dev ->
                FileExplorerScreen(
                    device = dev,
                    viewModel = fileExplorerViewModel,
                    onBack = { navController.popBackStack() }
                )
            }
        }

        composable("retro_hub") {
            RequireDevice(selectedDevice, navController) { dev ->
                RetroHubScreen(
                    device = dev,
                    viewModel = retroHubViewModel,
                    onBack = { navController.popBackStack() }
                )
            }
        }

        composable("format_wizard") {
            RequireDevice(selectedDevice, navController) { _ ->
                FormatWizardScreen(
                    viewModel = formatterViewModel,
                    onBack = { navController.popBackStack() },
                    requireStrictConfirmation = appSettings.strictSafetyConfirmation
                )
            }
        }

        composable("iso_burner") {
            RequireDevice(selectedDevice, navController) { dev ->
                IsoBurnerScreen(
                    device = dev,
                    viewModel = isoBurnerViewModel,
                    onBack = { navController.popBackStack() }
                )
            }
        }

        composable("fake_detector") {
            RequireDevice(selectedDevice, navController) { dev ->
                FakeDetectorScreen(
                    device = dev,
                    viewModel = fakeDetectorViewModel,
                    onBack = { navController.popBackStack() }
                )
            }
        }

        composable("diagnostic") {
            RequireDevice(selectedDevice, navController) { dev ->
                DiagnosticScreen(
                    device = dev,
                    viewModel = diagnosticViewModel,
                    onBack = { navController.popBackStack() },
                    ioBlockSizeBytes = appSettings.ioBlockSizeBytes
                )
            }
        }
    }
}
