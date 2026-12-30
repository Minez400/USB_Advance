package org.usbadvance.core.retro.ps2

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class UlCfgManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testUlGameEntrySerializationAndAuthenticChunkNaming() {
        val entry = UlGameEntry(
            title = "God of War II",
            gameId = "SCUS_974.81",
            chunkCount = 8,
            mediaType = UlGameEntry.MediaType.DVD
        )

        assertEquals("ul.SCUS_974.81", entry.imagePrefix)
        assertEquals("SCUS_974.81", entry.gameId)

        val expectedCrc = entry.titleCrc32Hex
        assertEquals(8, expectedCrc.length)
        assertEquals("ul.$expectedCrc.SCUS_974.81.00", entry.getChunkFileName(0))
        assertEquals("ul.$expectedCrc.SCUS_974.81.07", entry.getChunkFileName(7))

        val buffer = ByteBuffer.allocate(UlGameEntry.RECORD_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        UlGameEntry.writeTo(buffer, entry)
        buffer.flip()

        assertEquals(UlGameEntry.RECORD_SIZE, buffer.limit())
        assertEquals(UlGameEntry.MAGIC_BYTE, buffer.get(0x35))

        val parsed = UlGameEntry.parseFrom(buffer)
        assertNotNull(parsed)
        assertEquals("God of War II", parsed?.title)
        assertEquals("ul.SCUS_974.81", parsed?.imagePrefix)
        assertEquals("SCUS_974.81", parsed?.gameId)
        assertEquals(8, parsed?.chunkCount)
        assertEquals(UlGameEntry.MediaType.DVD, parsed?.mediaType)
        assertEquals(entry.getChunkFileName(0), parsed?.getChunkFileName(0))
    }

    @Test
    fun testUsbaCrc32DeterministicAndDiffersByTitle() {
        val crcA = UlGameEntry.usbaCrc32("God of War II")
        val crcA2 = UlGameEntry.usbaCrc32("God of War II")
        val crcB = UlGameEntry.usbaCrc32("Resident Evil 4")
        assertEquals(crcA, crcA2)
        assertNotEquals(crcA, crcB)
        assertNotEquals(0, crcA)
    }

    @Test
    fun testParseRejectsMissingMagicByteOrZeroChunks() {
        val valid = UlGameEntry("Valid Game", "SLUS_200.62", 2, UlGameEntry.MediaType.DVD)
        val raw = ByteArray(UlGameEntry.RECORD_SIZE)
        UlGameEntry.writeTo(ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN), valid)

        // Corrupt magic byte at 0x35
        val badMagic = raw.copyOf()
        badMagic[0x35] = 0x00
        val badMagicBuf = ByteBuffer.wrap(badMagic).order(ByteOrder.LITTLE_ENDIAN)
        assertNull(UlGameEntry.parseFrom(badMagicBuf))
        assertEquals(UlGameEntry.RECORD_SIZE, badMagicBuf.position())

        // Zero chunk count at 0x2F
        val zeroChunks = raw.copyOf()
        zeroChunks[0x2F] = 0x00
        val zeroChunksBuf = ByteBuffer.wrap(zeroChunks).order(ByteOrder.LITTLE_ENDIAN)
        assertNull(UlGameEntry.parseFrom(zeroChunksBuf))
        assertEquals(UlGameEntry.RECORD_SIZE, zeroChunksBuf.position())
    }

    @Test
    fun testPrefixLengthSafety() {
        val longPrefix = UlGameEntry.buildPrefix("VERY_LONG_PS2_GAME_SERIAL_12345")
        assertTrue(longPrefix.length <= 14)
        assertTrue(longPrefix.startsWith("ul."))

        val standardPrefix = UlGameEntry.buildPrefix("SLUS_200.62")
        assertEquals("ul.SLUS_200.62", standardPrefix)
        assertEquals(14, standardPrefix.length)
    }

    @Test
    fun testReadAndWriteCatalogAtomic() = runBlocking {
        val ulFile = tempFolder.newFile("ul.cfg")
        val manager = UlCfgManager()

        val entries = listOf(
            UlGameEntry("Resident Evil 4", "SLUS_211.34", 5, UlGameEntry.MediaType.DVD),
            UlGameEntry("Crash Bandicoot", "SCES_003.44", 1, UlGameEntry.MediaType.CD)
        )

        manager.writeCatalog(ulFile, entries)
        assertEquals(128L, ulFile.length())
        assertFalse(File(ulFile.parentFile, "ul.cfg.tmp").exists())

        val loaded = manager.readCatalog(ulFile)
        assertEquals(2, loaded.size)
        assertEquals("Resident Evil 4", loaded[0].title)
        assertEquals("SLUS_211.34", loaded[0].gameId)
        assertEquals(UlGameEntry.MediaType.DVD, loaded[0].mediaType)

        assertEquals("Crash Bandicoot", loaded[1].title)
        assertEquals("SCES_003.44", loaded[1].gameId)
        assertEquals(UlGameEntry.MediaType.CD, loaded[1].mediaType)
    }

    @Test
    fun testExtractGameIdSupportsSubdirectories() = runBlocking {
        val isoFile = tempFolder.newFile("subdir_boot.iso")
        val cnfText = "BOOT2 = cdrom0:\\BIN\\SLES_512.34;1\r\nVER = 1.00\r\n"
        isoFile.writeBytes(cnfText.toByteArray(Charsets.US_ASCII))

        val manager = UlCfgManager()
        assertEquals("SLES_512.34", manager.extractGameIdFromIso(isoFile))
    }

    @Test
    fun testSplitSmallIsoSimulation() = runBlocking {
        val sourceIso = tempFolder.newFile("test_game.iso")
        val targetDir = tempFolder.newFolder("output_ps2")

        val cnfText = "BOOT2 = cdrom0:\\SLUS_200.62;1\r\nVER = 1.00\r\nVMODE = NTSC\r\n"
        sourceIso.writeBytes(cnfText.toByteArray(Charsets.US_ASCII))

        val manager = UlCfgManager()
        val entry = manager.splitIso(
            sourceIso = sourceIso,
            targetDirectory = targetDir,
            customTitle = "Test Game"
        ) { _, _ -> }

        assertEquals("Test Game", entry.title)
        assertEquals("SLUS_200.62", entry.gameId)
        assertEquals(1, entry.chunkCount)
        assertTrue(entry.getChunkFileName(0).matches(Regex("^ul\\.[0-9A-F]{8}\\.SLUS_200\\.62\\.00$")))

        val chunk0 = File(targetDir, entry.getChunkFileName(0))
        assertTrue(chunk0.exists())
        assertEquals(sourceIso.length(), chunk0.length())

        val catalog = manager.readCatalog(File(targetDir, "ul.cfg"))
        assertEquals(1, catalog.size)
        assertEquals("SLUS_200.62", catalog[0].gameId)
    }

    @Test
    fun testSplitIsoCleansUpPartialChunksOnFailure() = runBlocking {
        val sourceIso = tempFolder.newFile("cancel_game.iso")
        sourceIso.writeBytes(ByteArray(1024) { 0x42 })
        val targetDir = tempFolder.newFolder("cancel_out")

        val manager = UlCfgManager()
        var caught = false
        try {
            manager.splitIso(
                sourceIso = sourceIso,
                targetDirectory = targetDir,
                customTitle = "Cancelled Game"
            ) { _, _ ->
                throw CancellationException("User cancelled split")
            }
        } catch (_: CancellationException) {
            caught = true
        }

        assertTrue(caught)
        assertTrue("Partial chunks must be deleted on abort", targetDir.listFiles().orEmpty().isEmpty())
    }
}
