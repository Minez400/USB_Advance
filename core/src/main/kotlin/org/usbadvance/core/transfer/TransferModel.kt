package org.usbadvance.core.transfer

import java.util.UUID

enum class TransferDirection {
    IMPORT,
    EXPORT
}

enum class TransferStatus {
    IN_PROGRESS,
    COMPLETED,
    FAILED,
    CANCELLED
}

data class TransferItem(
    val id: String = UUID.randomUUID().toString(),
    val direction: TransferDirection = TransferDirection.IMPORT,
    val sourceName: String,
    val destinationPath: String,
    val totalBytes: Long,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val status: TransferStatus = TransferStatus.IN_PROGRESS,
    val errorMessage: String? = null
) {
    val progress: Float
        get() = when {
            totalBytes > 0L -> (transferredBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
            status == TransferStatus.COMPLETED -> 1f
            else -> 0f
        }
}
