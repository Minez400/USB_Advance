package org.usbadvance.core.vfs.stream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.usbadvance.core.vfs.api.IVirtualFileSystem
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.Closeable
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/**
 * Embedded HTTP/1.1 streaming server bound strictly to 127.0.0.1 with per-session
 * cryptographic token authentication, bounded concurrency, serialized VFS access,
 * and RFC 9110 Range-Request (HTTP 206 Partial Content) support.
 */
class LocalMediaStreamServer(
    private val vfs: IVirtualFileSystem,
    private val requestedPort: Int = 0,
    private val vfsIoMutex: Mutex = Mutex()
) : Closeable {

    companion object {
        private const val MAX_CONCURRENT_CLIENTS = 8
        private const val MAX_HEADER_COUNT = 64
        private const val MAX_HEADER_LINE_LENGTH = 8192
        private const val SOCKET_TIMEOUT_MS = 15_000
        private const val STREAM_CHUNK_BYTES = 128 * 1024
        private val secureRandom = SecureRandom()

        private fun generateSessionToken(): String {
            val bytes = ByteArray(16)
            secureRandom.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
        }
    }

    private val sessionTokenBytes: ByteArray = generateSessionToken().toByteArray(Charsets.US_ASCII)
    private val sessionToken: String = String(sessionTokenBytes, Charsets.US_ASCII)
    private val clientSemaphore = Semaphore(MAX_CONCURRENT_CLIENTS)
    private val activeSockets = ConcurrentHashMap.newKeySet<Socket>()

    private var scope: CoroutineScope? = null
    @Volatile
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null

    val port: Int
        get() = serverSocket?.localPort ?: 0

    val isRunning: Boolean
        get() = serverSocket != null && !(serverSocket?.isClosed ?: true)

    @Synchronized
    fun start() {
        if (isRunning) return

        val server = ServerSocket(requestedPort, 32, InetAddress.getByName("127.0.0.1"))
        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        serverSocket = server
        scope = newScope

        acceptJob = newScope.launch {
            while (isActive && !server.isClosed) {
                try {
                    val clientSocket = server.accept()
                    activeSockets.add(clientSocket)
                    newScope.launch {
                        try {
                            clientSemaphore.withPermit {
                                handleClient(clientSocket)
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Client disconnect or broken pipe; keep server alive
                        } finally {
                            activeSockets.remove(clientSocket)
                            try {
                                clientSocket.close()
                            } catch (_: Exception) {
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    if (server.isClosed) break
                }
            }
        }
    }

    fun getStreamUrl(vfsPath: String): String {
        check(isRunning && port > 0) { "LocalMediaStreamServer is not started" }
        val encodedPath = URLEncoder.encode(vfsPath, Charsets.UTF_8.name())
        return "http://127.0.0.1:$port/stream?token=$sessionToken&path=$encodedPath"
    }

    private suspend fun handleClient(socket: Socket) = withContext(Dispatchers.IO) {
        socket.use { s ->
            s.soTimeout = SOCKET_TIMEOUT_MS
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
            val rawOut = s.getOutputStream()
            val out = BufferedOutputStream(rawOut)

            val requestLine = readBoundedLine(reader) ?: return@withContext
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                sendSimpleResponse(out, 400, "Bad Request")
                return@withContext
            }

            val method = parts[0].uppercase(Locale.ROOT)
            val rawTarget = parts[1]

            var rangeHeader: String? = null
            var headerCount = 0
            while (true) {
                val line = readBoundedLine(reader) ?: break
                if (line.isEmpty()) break
                if (++headerCount > MAX_HEADER_COUNT) {
                    sendSimpleResponse(out, 431, "Request Header Fields Too Large")
                    return@withContext
                }
                if (line.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = line.substringAfter(':').trim()
                }
            }

            if (method != "GET" && method != "HEAD") {
                sendSimpleResponse(out, 405, "Method Not Allowed", "Allow: GET, HEAD\r\n")
                return@withContext
            }

            val parsedUri = try {
                URI(rawTarget)
            } catch (_: Exception) {
                sendSimpleResponse(out, 400, "Bad Request")
                return@withContext
            }

            if (parsedUri.path != "/stream") {
                sendSimpleResponse(out, 404, "Not Found")
                return@withContext
            }

            val queryParams = parseQueryParams(parsedUri.rawQuery) ?: run {
                sendSimpleResponse(out, 400, "Bad Request")
                return@withContext
            }

            val providedToken = queryParams["token"]
            if (providedToken == null || !MessageDigest.isEqual(
                    providedToken.toByteArray(Charsets.US_ASCII),
                    sessionTokenBytes
                )
            ) {
                sendSimpleResponse(out, 403, "Forbidden")
                return@withContext
            }

            val path = queryParams["path"]
            if (path.isNullOrEmpty()) {
                sendSimpleResponse(out, 400, "Bad Request")
                return@withContext
            }

            // Open the file BEFORE sending HTTP headers so open failures yield 404/500 and NTFS size is authoritative
            val handle = try {
                vfsIoMutex.withLock {
                    vfs.openFile(path, writeMode = false)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                sendSimpleResponse(out, 404, "Not Found")
                return@withContext
            }

            handle.use { h ->
                val fileSize = h.sizeBytes
                val mimeType = getMimeType(h.entry.extension)

                val isByteRange = rangeHeader != null &&
                    rangeHeader.regionMatches(0, "bytes=", 0, 6, ignoreCase = true)

                if (isByteRange) {
                    val rangeSpec = rangeHeader!!.substring(6).trim()
                    // Reject multi-range specs or invalid ranges cleanly
                    if (',' in rangeSpec) {
                        sendSimpleResponse(out, 416, "Range Not Satisfiable", "Content-Range: bytes */$fileSize\r\n")
                        return@withContext
                    }
                    val parsedRange = parseByteRange(rangeSpec, fileSize)
                    if (parsedRange == null) {
                        sendSimpleResponse(out, 416, "Range Not Satisfiable", "Content-Range: bytes */$fileSize\r\n")
                        return@withContext
                    }

                    val (start, end) = parsedRange
                    val contentLength = end - start + 1L
                    val headers = buildString {
                        append("HTTP/1.1 206 Partial Content\r\n")
                        append("Content-Type: $mimeType\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("Content-Range: bytes $start-$end/$fileSize\r\n")
                        append("Content-Length: $contentLength\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    out.flush()

                    if (method == "GET") {
                        streamFromHandle(h, start, contentLength, rawOut)
                    }
                } else {
                    val headers = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: $mimeType\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("Content-Length: $fileSize\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.US_ASCII))
                    out.flush()

                    if (method == "GET" && fileSize > 0L) {
                        streamFromHandle(h, 0L, fileSize, rawOut)
                    }
                }
            }
        }
    }

    private fun readBoundedLine(reader: BufferedReader): String? {
        val sb = StringBuilder(128)
        while (true) {
            val ch = reader.read()
            if (ch == -1) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') {
                    sb.setLength(sb.length - 1)
                }
                return sb.toString()
            }
            if (sb.length >= MAX_HEADER_LINE_LENGTH) {
                throw IllegalArgumentException("HTTP header line exceeds $MAX_HEADER_LINE_LENGTH bytes")
            }
            sb.append(ch.toChar())
        }
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String>? {
        if (rawQuery.isNullOrEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in rawQuery.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawVal = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = try {
                URLDecoder.decode(rawKey, Charsets.UTF_8.name())
            } catch (_: IllegalArgumentException) {
                return null
            }
            val value = try {
                URLDecoder.decode(rawVal, Charsets.UTF_8.name())
            } catch (_: IllegalArgumentException) {
                return null
            }
            result[key] = value
        }
        return result
    }

    private fun parseStrictUnsignedLong(text: String): Long? {
        if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
        return text.toLongOrNull()
    }

    private fun parseByteRange(spec: String, fileSize: Long): Pair<Long, Long>? {
        if (fileSize <= 0L) return null
        val dashIdx = spec.indexOf('-')
        if (dashIdx < 0) return null

        val startStr = spec.substring(0, dashIdx).trim()
        val endStr = spec.substring(dashIdx + 1).trim()

        val start: Long
        val end: Long
        if (startStr.isEmpty()) {
            val suffixLen = parseStrictUnsignedLong(endStr) ?: return null
            if (suffixLen <= 0L) return null
            start = maxOf(0L, fileSize - suffixLen)
            end = fileSize - 1L
        } else {
            start = parseStrictUnsignedLong(startStr) ?: return null
            if (start >= fileSize) return null
            val requestedEnd = if (endStr.isEmpty()) {
                fileSize - 1L
            } else {
                parseStrictUnsignedLong(endStr) ?: return null
            }
            end = min(requestedEnd, fileSize - 1L)
        }

        return if (start <= end) start to end else null
    }

    private suspend fun streamFromHandle(
        handle: org.usbadvance.core.vfs.api.IVfsFileHandle,
        startOffset: Long,
        totalBytesToSend: Long,
        rawOut: java.io.OutputStream
    ) {
        val channel = Channels.newChannel(rawOut)
        val buffer = ByteBuffer.allocateDirect(STREAM_CHUNK_BYTES)
        var currentOffset = startOffset
        var remainingBytes = totalBytesToSend

        while (remainingBytes > 0L) {
            val toRead = min(remainingBytes, STREAM_CHUNK_BYTES.toLong()).toInt()
            buffer.clear()
            buffer.limit(toRead)

            val read = vfsIoMutex.withLock {
                handle.read(currentOffset, buffer)
            }
            if (read <= 0) break

            buffer.flip()
            while (buffer.hasRemaining()) {
                channel.write(buffer)
            }

            currentOffset += read
            remainingBytes -= read
        }
        rawOut.flush()
    }

    private fun sendSimpleResponse(
        out: BufferedOutputStream,
        statusCode: Int,
        statusText: String,
        extraHeaders: String = ""
    ) {
        val response = "HTTP/1.1 $statusCode $statusText\r\n${extraHeaders}Content-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(response.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun getMimeType(extension: String): String {
        return when (extension.lowercase(Locale.ROOT)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "ts" -> "video/mp2t"
            "mp3" -> "audio/mpeg"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg", "oga" -> "audio/ogg"
            "aac" -> "audio/aac"
            "iso" -> "application/x-iso9660-image"
            "bin", "img" -> "application/octet-stream"
            "pdf" -> "application/pdf"
            "txt", "log", "cnf", "cfg" -> "text/plain"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            else -> "application/octet-stream"
        }
    }

    @Synchronized
    override fun close() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
        for (sock in activeSockets) {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
        activeSockets.clear()
        scope?.cancel()
        scope = null
    }
}
