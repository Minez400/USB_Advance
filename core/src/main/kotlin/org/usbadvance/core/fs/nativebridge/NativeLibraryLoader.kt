package org.usbadvance.core.fs.nativebridge

/**
 * Loads the shared native `fsnative` library at most once across all JNI bridges.
 */
internal object NativeLibraryLoader {
    @Volatile
    private var loadAttempted = false

    @Volatile
    private var loaded = false

    fun ensureLoaded(): Boolean {
        if (loadAttempted) return loaded
        synchronized(this) {
            if (!loadAttempted) {
                loaded = try {
                    System.loadLibrary("fsnative")
                    true
                } catch (e: UnsatisfiedLinkError) {
                    // In pure JVM unit test environments without Android NDK, native lib may not be present
                    System.err.println("Warning: fsnative library not loaded: ${e.message}")
                    false
                }
                loadAttempted = true
            }
        }
        return loaded
    }
}
