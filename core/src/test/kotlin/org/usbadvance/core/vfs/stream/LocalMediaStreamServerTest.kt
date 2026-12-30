package org.usbadvance.core.vfs.stream

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.usbadvance.core.storage.api.IBlockDevice
import org.usbadvance.core.storage.model.FilesystemType
import org.usbadvance.core.vfs.api.IVfsFileHandle
import org.usbadvance.core.vfs.api.IVirtualFileSystem
import org.usbadvance.core.vfs.model.ContiguityInfo
import org.usbadvance.core.vfs.model.FsEntry
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import kotlin.math.min

class LocalMediaStreamServerTest {

    private class FakeVfs(val fileData: ByteArray) : IVirtualFileSystem {
        override val filesystemType: FilesystemType = FilesystemType.EXFAT
        override val volumeLabel: String = "TEST_USB"
        override val totalSpaceBytes: Long = 1000000L
        override val freeSpaceBytes: Long = 500000L
        override val clusterSizeBytes: Int = 32768
        override val isReadOnly: Boolean = true

        override suspend fun mount(blockDevice: IBlockDevice, startLba: Long, sectorCount: Long): Boolean = true

        override suspend fun listEntries(directoryPath: String): List<FsEntry> = listOf(
            FsEntry(name = "test.mp4", fullPath = "/test.mp4", sizeBytes = fileData.size.toLong(), isDirectory = false)
        )

        override suspend fun getEntry(path: String): FsEntry? = if (path == "/test.mp4") {
            FsEntry(name = "test.mp4", fullPath = "/test.mp4", sizeBytes = fileData.size.toLong(), isDirectory = false)
        } else null

        override suspend fun openFile(path: String, writeMode: Boolean): IVfsFileHandle {
            val resolvedEntry = getEntry(path)!!
            return object : IVfsFileHandle {
                override val entry: FsEntry = resolvedEntry

                override suspend fun read(fileOffset: Long, destination: ByteBuffer): Int {
                    if (fileOffset >= fileData.size) return -1
                    val remaining = destination.remaining()
                    val toRead = min(remaining, fileData.size - fileOffset.toInt())
                    destination.put(fileData, fileOffset.toInt(), toRead)
                    return toRead
                }

                override suspend fun write(fileOffset: Long, source: ByteBuffer): Int = 0
                override suspend fun sync() {}
                override fun close() {}
            }
        }

        override suspend fun createDirectory(path: String): Boolean = false
        override suspend fun deleteEntry(path: String): Boolean = false
        override suspend fun renameEntry(oldPath: String, newPath: String): Boolean = false
        override suspend fun checkContiguity(path: String): ContiguityInfo = ContiguityInfo("test.mp4", 1, 1)
        override suspend fun unmount() {}
        override fun close() {}
    }

    @Test
    fun testHttpRangeRequestPartialContent() = runBlocking {
        val testData = ByteArray(10000) { (it % 256).toByte() }
        val server = LocalMediaStreamServer(FakeVfs(testData))
        server.start()

        try {
            assertTrue("Server should be running", server.isRunning)
            assertTrue("Server should be assigned an ephemeral port", server.port > 0)

            val streamUrl = server.getStreamUrl("/test.mp4")
            assertTrue("Stream URL must include per-session token", streamUrl.contains("token="))

            val conn = URL(streamUrl).openConnection() as HttpURLConnection
            conn.setRequestProperty("Range", "bytes=500-999")
            conn.connect()

            assertEquals(206, conn.responseCode)
            assertEquals("bytes 500-999/10000", conn.getHeaderField("Content-Range"))
            assertEquals(500, conn.contentLength)

            val receivedBytes = conn.inputStream.readBytes()
            assertEquals(500, receivedBytes.size)
            for (i in 0 until 500) {
                assertEquals(testData[500 + i], receivedBytes[i])
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun testRejectsUnauthorizedMalformedAndMultiRangeRequestsAndRestarts() = runBlocking {
        val testData = ByteArray(1024) { it.toByte() }
        val server = LocalMediaStreamServer(FakeVfs(testData))
        server.start()

        try {
            val port = server.port

            // 1. Missing token => 403 Forbidden
            val noTokenConn = URL("http://127.0.0.1:$port/stream?path=%2Ftest.mp4").openConnection() as HttpURLConnection
            assertEquals(403, noTokenConn.responseCode)

            // 2. Wrong token => 403 Forbidden
            val wrongTokenConn = URL("http://127.0.0.1:$port/stream?path=%2Ftest.mp4&token=deadbeef").openConnection() as HttpURLConnection
            assertEquals(403, wrongTokenConn.responseCode)

            // 3. Valid token but malformed percent-encoding => 400 Bad Request
            val validUrl = server.getStreamUrl("/test.mp4")
            val token = validUrl.substringAfter("token=").substringBefore("&")
            val badEncConn = URL("http://127.0.0.1:$port/stream?token=$token&path=%ZZ").openConnection() as HttpURLConnection
            assertEquals(400, badEncConn.responseCode)

            // 4. Multi-range header => 416 Range Not Satisfiable
            val multiRangeConn = URL(validUrl).openConnection() as HttpURLConnection
            multiRangeConn.setRequestProperty("Range", "bytes=0-10,20-30")
            assertEquals(416, multiRangeConn.responseCode)
        } finally {
            server.close()
        }

        assertFalse(server.isRunning)

        // 5. Server supports clean restart after close()
        server.start()
        try {
            assertTrue(server.isRunning)
            val conn = URL(server.getStreamUrl("/test.mp4")).openConnection() as HttpURLConnection
            assertEquals(200, conn.responseCode)
            assertEquals(1024, conn.inputStream.readBytes().size)
        } finally {
            server.close()
        }
    }
}
