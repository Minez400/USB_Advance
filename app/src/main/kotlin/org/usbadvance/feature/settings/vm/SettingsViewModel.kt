package org.usbadvance.feature.settings.vm

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.StateFlow
import org.usbadvance.feature.settings.data.SettingsManager
import org.usbadvance.feature.settings.model.AppSettings

class SettingsViewModel(private val settingsManager: SettingsManager) : ViewModel() {

    val settings: StateFlow<AppSettings> = settingsManager.settings

    fun setLanguage(tag: String) = settingsManager.setLanguage(tag)

    fun setDefaultFileSystem(fs: String) = settingsManager.setDefaultFileSystem(fs)

    fun setDefaultQuickFormat(enabled: Boolean) = settingsManager.setDefaultQuickFormat(enabled)

    fun setStrictSafetyConfirmation(enabled: Boolean) = settingsManager.setStrictSafetyConfirmation(enabled)

    fun setDeveloperMode(enabled: Boolean) = settingsManager.setDeveloperMode(enabled)
}
