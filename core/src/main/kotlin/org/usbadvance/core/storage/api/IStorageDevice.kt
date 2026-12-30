package org.usbadvance.core.storage.api

import org.usbadvance.core.storage.model.DiskGeometry
import org.usbadvance.core.storage.model.PartitionTableType

enum class StorageBusType {
    USB,
    SD_MMC,
    NVME,
    SATA,
    VIRTUAL
}

/**
 * High-level abstraction for an attached storage drive in the system.
 */
interface IStorageDevice {
    val id: String
    val name: String
    val vendor: String
    val product: String
    val revision: String
    val serialNumber: String
    val busType: StorageBusType
    val geometry: DiskGeometry
    val partitionTableType: PartitionTableType
    val partitions: List<IPartition>
    val isRemovable: Boolean
    val isWriteProtected: Boolean

    suspend fun openBlockDevice(): IBlockDevice
}

/**
 * Value-comparable storage device model.
 * Excludes [blockDeviceProvider] from [equals]/[hashCode] so StateFlow deduplication
 * and Jetpack Compose stability work properly across refreshes.
 */
class GenericStorageDevice(
    override val id: String,
    override val name: String,
    override val vendor: String,
    override val product: String,
    override val revision: String,
    override val serialNumber: String,
    override val busType: StorageBusType,
    override val geometry: DiskGeometry,
    override val partitionTableType: PartitionTableType,
    override val partitions: List<IPartition>,
    override val isRemovable: Boolean = true,
    override val isWriteProtected: Boolean = false,
    private val blockDeviceProvider: (suspend () -> IBlockDevice)? = null
) : IStorageDevice {

    override suspend fun openBlockDevice(): IBlockDevice {
        return blockDeviceProvider?.invoke()
            ?: throw UnsupportedOperationException("IBlockDevice provider not configured for $name")
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GenericStorageDevice) return false
        return id == other.id &&
            name == other.name &&
            vendor == other.vendor &&
            product == other.product &&
            revision == other.revision &&
            serialNumber == other.serialNumber &&
            busType == other.busType &&
            geometry == other.geometry &&
            partitionTableType == other.partitionTableType &&
            partitions == other.partitions &&
            isRemovable == other.isRemovable &&
            isWriteProtected == other.isWriteProtected
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + vendor.hashCode()
        result = 31 * result + product.hashCode()
        result = 31 * result + revision.hashCode()
        result = 31 * result + serialNumber.hashCode()
        result = 31 * result + busType.hashCode()
        result = 31 * result + geometry.hashCode()
        result = 31 * result + partitionTableType.hashCode()
        result = 31 * result + partitions.hashCode()
        result = 31 * result + isRemovable.hashCode()
        result = 31 * result + isWriteProtected.hashCode()
        return result
    }

    override fun toString(): String =
        "GenericStorageDevice(id=$id, name=$name, capacity=${geometry.getFormattedCapacity()}, partitions=${partitions.size})"
}
