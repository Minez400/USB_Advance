package org.usbadvance.core.vfs.model

import java.util.Locale

/**
 * Represents a file, directory, or special entry in a mounted virtual file system.
 */
data class FsEntry(
    val name: String,
    val fullPath: String,
    val sizeBytes: Long,
    val isDirectory: Boolean,
    val modifiedTimestamp: Long = 0L,
    val isContiguous: Boolean = false,
    val isContiguityKnown: Boolean = false,
    val firstCluster: Long = 0L,
    val isReadOnly: Boolean = false,
    val isHidden: Boolean = false,
    val isSystem: Boolean = false
) {
    val extension: String
        get() {
            if (isDirectory) return ""
            val dot = name.lastIndexOf('.')
            return if (dot <= 0 || dot == name.lastIndex) "" else name.substring(dot + 1)
        }

    val isDiscImage: Boolean
        get() = extension.lowercase(Locale.ROOT) in DISC_IMAGE_EXTENSIONS

    val isAudioFile: Boolean
        get() = extension.lowercase(Locale.ROOT) in AUDIO_EXTENSIONS

    val isVideoFile: Boolean
        get() = extension.lowercase(Locale.ROOT) in VIDEO_EXTENSIONS

    val isMediaFile: Boolean
        get() = isVideoFile || isAudioFile

    companion object {
        private val DISC_IMAGE_EXTENSIONS = setOf("iso", "bin", "cue", "img", "cso", "chd", "mdf", "nrg")
        private val VIDEO_EXTENSIONS = setOf("mp4", "m4v", "mkv", "avi", "mov", "webm", "ts")
        private val AUDIO_EXTENSIONS = setOf("mp3", "flac", "wav", "aac", "ogg", "oga")
    }
}
