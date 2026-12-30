package org.usbadvance.core.usb.bot

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

/**
 * State machine handler for the USB Mass Storage Class Bulk-Only Transport (BOT 1.0) protocol.
 * Implements compliant short-packet handling, endpoint STALL clear, and Reset Recovery on Phase Errors.
 */
class BotProtocolHandler(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val inEndpoint: UsbEndpoint,
    private val outEndpoint: UsbEndpoint
) {
    private val tagGenerator = AtomicInteger(1)
    private val defaultTimeoutMs = 20000

    private val reusableCbwBuffer = ByteArray(CommandBlockWrapper.CBW_LENGTH)
    private val reusableChunkBuffer = ByteArray(16384)
    private val reusableCswBuffer = ByteArray(CommandStatusWrapper.CSW_LENGTH)
    private val emptyBuffer = ByteArray(0)

    @Synchronized
    fun executeCommand(
        cdb: ByteArray,
        dataBuffer: ByteBuffer?,
        directionIn: Boolean,
        timeoutMs: Int = defaultTimeoutMs
    ): CommandStatusWrapper {
        val tag = tagGenerator.getAndIncrement()
        val transferLength = dataBuffer?.remaining() ?: 0

        val cbw = CommandBlockWrapper(
            tag = tag,
            dataTransferLength = transferLength,
            directionIn = directionIn,
            cdb = cdb
        )

        try {
            // 1. Command Phase (CBW)
            cbw.serializeTo(reusableCbwBuffer)
            val cbwSent = connection.bulkTransfer(
                outEndpoint,
                reusableCbwBuffer,
                CommandBlockWrapper.CBW_LENGTH,
                timeoutMs
            )
            if (cbwSent != CommandBlockWrapper.CBW_LENGTH) {
                throw IOException("Failed to dispatch Command Block Wrapper (CBW). Bytes sent: $cbwSent")
            }

            // 2. Data Phase (chunked to 16 KB for Android usbfs limits)
            if (dataBuffer != null && transferLength > 0) {
                val maxChunkSize = reusableChunkBuffer.size

                if (!directionIn) {
                    var remaining = transferLength
                    var outStalled = false
                    while (remaining > 0 && !outStalled) {
                        val chunkSize = minOf(remaining, maxChunkSize)
                        dataBuffer.get(reusableChunkBuffer, 0, chunkSize)
                        var chunkSent = 0
                        while (chunkSent < chunkSize) {
                            val sent = connection.bulkTransfer(
                                outEndpoint,
                                reusableChunkBuffer,
                                chunkSent,
                                chunkSize - chunkSent,
                                timeoutMs
                            )
                            if (sent < 0) {
                                // USB BOT 1.0 §6.7.3: Clear Bulk-OUT STALL and proceed to CSW for SCSI status
                                clearEndpointHalt(outEndpoint)
                                outStalled = true
                                break
                            }
                            if (sent == 0) {
                                throw IOException("Zero-byte Bulk OUT transfer stall during SCSI write")
                            }
                            chunkSent += sent
                        }
                        if (!outStalled) {
                            remaining -= chunkSize
                        }
                    }
                } else {
                    var remaining = transferLength
                    while (remaining > 0) {
                        val chunk = minOf(remaining, maxChunkSize)
                        val received = connection.bulkTransfer(inEndpoint, reusableChunkBuffer, 0, chunk, timeoutMs)
                        if (received < 0) {
                            // USB BOT 1.0 §6.7.2: Bulk-IN STALL -> clear HALT and read CSW
                            clearEndpointHalt(inEndpoint)
                            break
                        }
                        if (received == 0) {
                            // Valid Zero-Length Packet terminates Data-IN phase cleanly
                            break
                        }
                        val validBytes = minOf(received, remaining)
                        dataBuffer.put(reusableChunkBuffer, 0, validBytes)
                        remaining -= validBytes
                        // USB BOT 1.0 §6.7.2: A short packet (received < chunk) terminates Data-IN immediately;
                        // continuing would swallow the 13-byte CSW as payload data.
                        if (received < chunk) {
                            break
                        }
                    }
                }
            }

            // 3. Status Phase (CSW): USB BOT 1.0 §5.3.2 specifies up to 2 attempts with CLEAR_FEATURE between them
            var cswReceived = -1
            for (attempt in 1..2) {
                cswReceived = connection.bulkTransfer(
                    inEndpoint,
                    reusableCswBuffer,
                    CommandStatusWrapper.CSW_LENGTH,
                    timeoutMs
                )
                if (cswReceived == CommandStatusWrapper.CSW_LENGTH) {
                    break
                }
                if (attempt == 1) {
                    clearEndpointHalt(inEndpoint)
                }
            }

            if (cswReceived != CommandStatusWrapper.CSW_LENGTH) {
                throw IOException("Failed to receive Command Status Wrapper (CSW). Bytes received: $cswReceived")
            }

            val csw = CommandStatusWrapper.parse(reusableCswBuffer)
            if (csw.tag != tag) {
                throw IOException("Transaction tag mismatch in CSW. Expected: $tag, Received: ${csw.tag}")
            }

            // USB BOT 1.0 §5.3.3 & §6.5: Phase Error (0x02) mandates immediate Reset Recovery
            if (csw.status == CommandStatusWrapper.Status.PHASE_ERROR) {
                resetRecovery()
            }

            return csw
        } catch (e: Exception) {
            resetRecovery()
            throw e
        }
    }

    private fun clearEndpointHalt(endpoint: UsbEndpoint) {
        try {
            connection.controlTransfer(0x02, 0x01, 0, endpoint.address, emptyBuffer, 0, 1000)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun resetRecovery() {
        try {
            connection.controlTransfer(0x21, 0xFF, 0, usbInterface.id, emptyBuffer, 0, 1000)
        } catch (_: Exception) {
        }
        clearEndpointHalt(inEndpoint)
        clearEndpointHalt(outEndpoint)
    }
}
