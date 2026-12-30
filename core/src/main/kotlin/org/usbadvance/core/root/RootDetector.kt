package org.usbadvance.core.root

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Superuser (Root) detection and shell privilege elevation utility via libsu.
 */
object RootDetector {

    suspend fun isRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            val cached = Shell.isAppGrantedRoot()
            if (cached != null) return@withContext cached
            Shell.getShell()
            Shell.isAppGrantedRoot() == true
        } catch (_: Exception) {
            false
        }
    }
}
