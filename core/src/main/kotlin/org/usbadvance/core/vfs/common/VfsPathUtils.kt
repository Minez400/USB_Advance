package org.usbadvance.core.vfs.common

/**
 * Shared path normalization utilities for all userspace VFS implementations (FAT32, NTFS, exFAT).
 * Collapses repeated slashes, resolves `.` and `..` safely without escaping root, and rejects NUL bytes.
 */
object VfsPathUtils {

    fun normalize(rawPath: String): String {
        if (rawPath.isEmpty() || rawPath == "/") return "/"
        require('\u0000' !in rawPath) { "Path contains NUL character" }

        val stack = ArrayDeque<String>()
        for (segment in rawPath.replace('\\', '/').split('/')) {
            when {
                segment.isEmpty() || segment == "." -> continue
                segment == ".." -> if (stack.isNotEmpty()) stack.removeLast()
                else -> stack.addLast(segment)
            }
        }
        return if (stack.isEmpty()) "/" else "/" + stack.joinToString("/")
    }

    fun splitParentAndName(rawPath: String): Pair<String, String> {
        val normalized = normalize(rawPath)
        if (normalized == "/") return "/" to ""
        val lastSlash = normalized.lastIndexOf('/')
        val parent = if (lastSlash <= 0) "/" else normalized.substring(0, lastSlash)
        val name = normalized.substring(lastSlash + 1)
        return parent to name
    }

    fun join(parentPath: String, childName: String): String {
        val normParent = normalize(parentPath)
        val cleanChild = childName.trim('/')
        if (cleanChild.isEmpty()) return normParent
        return if (normParent == "/") "/$cleanChild" else "$normParent/$cleanChild"
    }
}
