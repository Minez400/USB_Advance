package org.usbadvance.session

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class UsbSessionCoordinatorTest {

    @Test
    fun testRunExclusiveReleasesReadersBeforeExecutionAndInvalidatesWhenRequested() = runBlocking {
        val events = mutableListOf<String>()
        val coordinator = UsbSessionCoordinator(
            onPartitionsInvalidated = { id -> events.add("invalidate:$id") }
        )
        coordinator.registerReaderReleaser { id -> events.add("release:$id") }

        val res1 = coordinator.runExclusive("usb-1", invalidatesPartitions = true) {
            events.add("work:1")
            42
        }
        assertEquals(42, res1)
        assertEquals(listOf("release:usb-1", "work:1", "invalidate:usb-1"), events)

        events.clear()
        coordinator.runExclusive("usb-2", invalidatesPartitions = false) {
            events.add("work:2")
        }
        assertEquals(listOf("release:usb-2", "work:2"), events)
    }
}
