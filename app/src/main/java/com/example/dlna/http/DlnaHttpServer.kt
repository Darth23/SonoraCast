package com.example.dlna.http

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import com.example.data.model.AudioTrack
import com.example.data.model.MusicLibrary
import com.example.dlna.connection.ConnectionManagerHandler
import com.example.dlna.content.ContentDirectoryHandler
import com.example.dlna.xml.SoapParser
import com.example.dlna.xml.UpnpDescriptors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.xml.sax.SAXException
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean

private data class CachedArt(
    val bytes: ByteArray,
    val contentType: String
)

private sealed interface ArtLoadResult {
    data class Found(val art: CachedArt) : ArtLoadResult
    data object Missing : ArtLoadResult
    data object TransientError : ArtLoadResult
}

private class HttpProtocolException(
    val statusCode: Int,
    val reason: String,
    override val message: String
) : Exception(message)

class DlnaHttpServer(
    private val context: Context,
    private val port: Int,
    private val deviceUuid: String,
    private val localIpProvider: () -> String,
    private val friendlyNameProvider: () -> String,
    private val libraryProvider: () -> MusicLibrary,
    private val contentDirectoryHandler: ContentDirectoryHandler,
    private val connectionManagerHandler: ConnectionManagerHandler,
    private val onActiveStreamsChanged: (Int) -> Unit,
    private val onLog: (protocol: String, message: String) -> Unit
) {
    @Volatile
    private var scope: CoroutineScope? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptJob: Job? = null

    private val lifecycleLock = Any()
    private val activeStreamLock = Any()
    private var activeStreams = 0
    @Volatile
    private var stopped = false
    private val httpDispatcher = Dispatchers.IO.limitedParallelism(MAX_HTTP_WORKERS)
    private val connectionPermits = Semaphore(MAX_CONCURRENT_CONNECTIONS)
    private val rejectionPermits = Semaphore(MAX_CONCURRENT_REJECTIONS)
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    private val albumArtCache = object : LruCache<Long, CachedArt>(ALBUM_ART_CACHE_BYTES) {
        override fun sizeOf(key: Long, value: CachedArt): Int = value.bytes.size
    }
    private val missingArtCache = ConcurrentHashMap<Long, Long>()
    private val artLoadStripes = Array(ART_LOCK_STRIPES) { Any() }

    fun start() {
        val hadPreviousStreams: Boolean
        synchronized(lifecycleLock) {
            hadPreviousStreams = stopLocked()
            synchronized(activeStreamLock) {
                stopped = false
                activeStreams = 0
            }
            val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            scope = serverScope

            val sock = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            serverSocket = sock

            acceptJob = serverScope.launch {
                var consecutiveAcceptErrors = 0
                while (isActive && !sock.isClosed) {
                    try {
                        val client = sock.accept()
                        consecutiveAcceptErrors = 0
                        if (!connectionPermits.tryAcquire()) {
                            if (rejectionPermits.tryAcquire()) {
                                val released = AtomicBoolean(false)
                                val releasePermitAndSocket = {
                                    activeSockets.remove(client)
                                    runCatching { client.close() }
                                    if (released.compareAndSet(false, true)) {
                                        rejectionPermits.release()
                                    }
                                }
                                activeSockets.add(client)
                                val rejectJob = launch(httpDispatcher) {
                                    try {
                                        runCatching {
                                            client.soTimeout = REJECT_TIMEOUT_MS
                                            sendTextResponse(
                                                client.getOutputStream(),
                                                503,
                                                "Service Unavailable",
                                                "text/plain",
                                                "Too many concurrent connections"
                                            )
                                        }
                                    } finally {
                                        releasePermitAndSocket()
                                    }
                                }
                                rejectJob.invokeOnCompletion { cause ->
                                    if (cause != null) {
                                        releasePermitAndSocket()
                                    }
                                }
                            } else {
                                runCatching { client.close() }
                            }
                            continue
                        }

                        val released = AtomicBoolean(false)
                        val releasePermitAndSocket = {
                            activeSockets.remove(client)
                            runCatching { client.close() }
                            if (released.compareAndSet(false, true)) {
                                connectionPermits.release()
                            }
                        }
                        activeSockets.add(client)
                        val clientJob = launch(httpDispatcher) {
                            try {
                                handleClient(client)
                            } finally {
                                releasePermitAndSocket()
                            }
                        }
                        clientJob.invokeOnCompletion { cause ->
                            if (cause != null) {
                                releasePermitAndSocket()
                            }
                        }
                    } catch (_: Exception) {
                        if (!isActive || sock.isClosed) break
                        consecutiveAcceptErrors++
                        delay(minOf(ACCEPT_ERROR_BACKOFF_MS * consecutiveAcceptErrors, MAX_ACCEPT_ERROR_BACKOFF_MS))
                    }
                }
            }
        }
        if (hadPreviousStreams) {
            onActiveStreamsChanged(0)
        }
        onLog("HTTP", "Servidor HTTP iniciado en http://${localIpProvider()}:$port")
    }

    fun clearMissingArtCache() {
        missingArtCache.clear()
    }

    fun clearArtCaches() {
        albumArtCache.evictAll()
        missingArtCache.clear()
    }

    fun stop() {
        val shouldNotify = synchronized(lifecycleLock) {
            stopLocked()
        }
        if (shouldNotify) {
            onActiveStreamsChanged(0)
        }
    }

    private fun stopLocked(): Boolean {
        val currentJob = acceptJob
        val currentSocket = serverSocket
        val currentScope = scope
        acceptJob = null
        serverSocket = null
        scope = null

        val hadResources = currentJob != null || currentSocket != null || currentScope != null
        val hadActiveStreams = synchronized(activeStreamLock) {
            val prev = activeStreams
            stopped = true
            activeStreams = 0
            prev > 0
        }

        currentJob?.cancel()
        runCatching { currentSocket?.close() }
        val openSockets = activeSockets.toList()
        activeSockets.clear()
        for (client in openSockets) {
            runCatching { client.close() }
        }
        currentScope?.cancel()
        albumArtCache.evictAll()
        missingArtCache.clear()

        return hadResources || hadActiveStreams
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.use { client ->
                val deadlineNanos = System.nanoTime() + REQUEST_READ_DEADLINE_NANOS
                fun updateReadTimeout() {
                    val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                    if (remainingMs <= 0L) {
                        throw HttpProtocolException(408, "Request Timeout", "Request read timed out")
                    }
                    client.soTimeout = minOf(remainingMs, STREAM_SO_TIMEOUT_MS.toLong()).toInt().coerceAtLeast(1)
                }

                client.soTimeout = REQUEST_READ_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val out = client.getOutputStream()

                try {
                    updateReadTimeout()
                    val requestLine = readLine(input) ?: return
                    val parts = requestLine.trim().split(WHITESPACE_REGEX, limit = 3)
                    if (parts.size < 2 || parts[0].isBlank() || parts[1].isBlank() ||
                        (parts.size == 3 && !isValidHttpVersion(parts[2]))
                    ) {
                        sendTextResponse(out, 400, "Bad Request", "text/plain", "Malformed request line")
                        return
                    }
                    val method = parts[0].uppercase(Locale.US)
                    val rawPath = extractRequestPath(parts[1])

                    val headers = mutableMapOf<String, String>()
                    var totalHeaderBytes = 0
                    var headerCount = 0
                    while (true) {
                        updateReadTimeout()
                        val line = readLine(input) ?: break
                        if (line.isEmpty()) break
                        headerCount++
                        totalHeaderBytes += line.length + 2
                        if (headerCount > MAX_HEADER_COUNT || totalHeaderBytes > MAX_TOTAL_HEADER_BYTES) {
                            throw HttpProtocolException(431, "Request Header Fields Too Large", "Headers exceed server limit")
                        }
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                            val value = line.substring(colon + 1).trim()
                            val existing = headers[name]
                            when {
                                name == "content-length" && existing != null && existing != value -> {
                                    throw HttpProtocolException(400, "Bad Request", "Conflicting Content-Length headers")
                                }
                                name == "transfer-encoding" && existing != null -> {
                                    headers[name] = "$existing, $value"
                                }
                                name == "host" && existing != null -> {
                                    throw HttpProtocolException(400, "Bad Request", "Duplicate Host header")
                                }
                                else -> headers[name] = value
                            }
                        }
                    }

                    val transferEncoding = headers["transfer-encoding"]
                    val contentLengthHeader = headers["content-length"]
                    val isChunked = isChunkedTransferEncoding(transferEncoding)
                    if (transferEncoding != null && contentLengthHeader != null) {
                        throw HttpProtocolException(400, "Bad Request", "Conflicting Transfer-Encoding and Content-Length")
                    }
                    if (transferEncoding != null && !isChunked) {
                        throw HttpProtocolException(400, "Bad Request", "Unsupported Transfer-Encoding")
                    }
                    val baseUrl = resolveSafeBaseUrl(headers["host"])

                    fun readRequestBodyString(): String {
                        val bodyBytes = when {
                            isChunked -> readChunkedBody(input, MAX_SOAP_BODY_BYTES, ::updateReadTimeout)
                            else -> {
                                val contentLength = if (contentLengthHeader != null) {
                                    if (!isDigitsOnly(contentLengthHeader)) {
                                        throw HttpProtocolException(400, "Bad Request", "Invalid Content-Length")
                                    }
                                    val parsed = contentLengthHeader.toLongOrNull()
                                        ?: throw HttpProtocolException(400, "Bad Request", "Invalid Content-Length")
                                    if (parsed > MAX_SOAP_BODY_BYTES) {
                                        throw HttpProtocolException(413, "Payload Too Large", "Request body exceeds limit")
                                    }
                                    parsed.toInt()
                                } else {
                                    0
                                }
                                if (contentLength > 0) updateReadTimeout()
                                val bytes = if (contentLength > 0) {
                                    readExactBytes(input, contentLength, ::updateReadTimeout)
                                } else {
                                    ByteArray(0)
                                }
                                if (bytes.size != contentLength) {
                                    throw HttpProtocolException(400, "Bad Request", "Truncated request body")
                                }
                                bytes
                            }
                        }
                        return bodyBytes.toString(Charsets.UTF_8)
                    }

                    when {
                        (method == "GET" || method == "HEAD") && rawPath == "/description.xml" -> {
                            val xml = UpnpDescriptors.buildDeviceDescription(
                                udn = deviceUuid,
                                friendlyName = friendlyNameProvider(),
                                baseUrl = baseUrl
                            )
                            sendTextResponse(
                                out,
                                200,
                                "OK",
                                "text/xml; charset=\"utf-8\"",
                                xml,
                                headOnly = method == "HEAD"
                            )
                        }

                        (method == "GET" || method == "HEAD") && rawPath == "/scpd/ContentDirectory.xml" -> {
                            sendTextResponse(
                                out,
                                200,
                                "OK",
                                "text/xml; charset=\"utf-8\"",
                                UpnpDescriptors.CONTENT_DIRECTORY_SCPD,
                                headOnly = method == "HEAD"
                            )
                        }

                        (method == "GET" || method == "HEAD") && rawPath == "/scpd/ConnectionManager.xml" -> {
                            sendTextResponse(
                                out,
                                200,
                                "OK",
                                "text/xml; charset=\"utf-8\"",
                                UpnpDescriptors.CONNECTION_MANAGER_SCPD,
                                headOnly = method == "HEAD"
                            )
                        }

                        method == "POST" && rawPath == "/control/ContentDirectory" -> {
                            val bodyString = readRequestBodyString()
                            handleSoapPost(out, headers["soapaction"], bodyString) { soapReq ->
                                contentDirectoryHandler.handle(soapReq, baseUrl)
                            }
                        }

                        method == "POST" && rawPath == "/control/ConnectionManager" -> {
                            val bodyString = readRequestBodyString()
                            handleSoapPost(out, headers["soapaction"], bodyString) { soapReq ->
                                connectionManagerHandler.handle(soapReq)
                            }
                        }

                        (method == "GET" || method == "HEAD") && rawPath.startsWith("/media/") -> {
                            val mediaSpec = rawPath.removePrefix("/media/")
                            val track = parseMediaTrackId(mediaSpec)?.let { libraryProvider().getTrackById(it) }
                            if (track == null) {
                                sendTextResponse(out, 404, "Not Found", "text/plain", "Track not found")
                            } else {
                                client.soTimeout = STREAM_SO_TIMEOUT_MS
                                serveAudioTrack(
                                    output = out,
                                    track = track,
                                    rangeHeader = headers["range"],
                                    headOnly = method == "HEAD",
                                    clientHost = client.inetAddress?.hostAddress ?: "LAN"
                                )
                            }
                        }

                        (method == "GET" || method == "HEAD") && rawPath.startsWith("/art/") -> {
                            client.soTimeout = STREAM_SO_TIMEOUT_MS
                            val idToken = rawPath.removePrefix("/art/")
                            val albumId = if (isDigitsOnly(idToken)) idToken.toLongOrNull() else null
                            serveAlbumArt(out, albumId, headOnly = method == "HEAD")
                        }

                        method == "SUBSCRIBE" || method == "UNSUBSCRIBE" -> {
                            sendTextResponse(out, 501, "Not Implemented", "text/plain", "GENA eventing not supported")
                        }

                        else -> {
                            sendTextResponse(out, 404, "Not Found", "text/plain", "Not Found")
                        }
                    }
                } catch (e: HttpProtocolException) {
                    runCatching {
                        sendTextResponse(out, e.statusCode, e.reason, "text/plain", e.message)
                    }
                }
            }
        } catch (_: IOException) {
            // Normal client disconnect, timeout, or aborted seek
        } catch (e: Exception) {
            onLog("HTTP", "Error atendiendo cliente: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            activeSockets.remove(socket)
        }
    }

    private inline fun handleSoapPost(
        output: OutputStream,
        soapActionHeader: String?,
        bodyString: String,
        handler: (com.example.dlna.xml.SoapRequest) -> com.example.dlna.content.SoapResult
    ) {
        val soapReq = try {
            SoapParser.parse(soapActionHeader, bodyString)
        } catch (_: SAXException) {
            sendTextResponse(
                output,
                500,
                "Internal Server Error",
                "text/xml; charset=\"utf-8\"",
                SoapParser.buildFault(402, "Malformed SOAP XML")
            )
            return
        }
        val result = handler(soapReq)
        sendTextResponse(
            output,
            if (result.isSuccess) 200 else 500,
            if (result.isSuccess) "OK" else "Internal Server Error",
            "text/xml; charset=\"utf-8\"",
            result.xmlBody
        )
    }

    private fun resolveSafeBaseUrl(hostHeader: String?): String {
        val currentIp = localIpProvider()
        val fallback = "http://$currentIp:$port"
        if (hostHeader.isNullOrBlank()) return fallback
        val trimmed = hostHeader.trim()
        return if (isSafeHostHeader(trimmed) && isAllowedBaseUrlHost(trimmed, currentIp, serverPort = port)) {
            "http://$trimmed"
        } else {
            fallback
        }
    }

    private fun serveAudioTrack(
        output: OutputStream,
        track: AudioTrack,
        rangeHeader: String?,
        headOnly: Boolean,
        clientHost: String
    ) {
        val uri = Uri.parse(track.contentUriString)
        val afd = try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")
        } catch (se: SecurityException) {
            onLog("HTTP", "Sin permiso para abrir '${track.title}': ${se.javaClass.simpleName}")
            sendTextResponse(output, 403, "Forbidden", "text/plain", "Audio access denied")
            return
        } catch (fnf: FileNotFoundException) {
            onLog("HTTP", "Archivo no encontrado para '${track.title}': ${fnf.javaClass.simpleName}")
            sendTextResponse(output, 404, "Not Found", "text/plain", "Audio file unavailable")
            return
        } catch (e: Exception) {
            onLog("HTTP", "Error abriendo '${track.title}': ${e.javaClass.simpleName}")
            sendTextResponse(output, 404, "Not Found", "text/plain", "Audio file unavailable")
            return
        }

        if (afd == null) {
            onLog("HTTP", "Descriptor nulo para '${track.title}'")
            sendTextResponse(output, 404, "Not Found", "text/plain", "Audio file unavailable")
            return
        }

        afd.use { descriptor ->
            val statSize = runCatching { descriptor.parcelFileDescriptor.statSize }.getOrDefault(-1L)
            val adjustedStatSize = if (statSize >= 0L) {
                (statSize - descriptor.startOffset).coerceAtLeast(0L)
            } else {
                -1L
            }
            val totalLength = when {
                descriptor.length >= 0L -> descriptor.length
                adjustedStatSize >= 0L -> adjustedStatSize
                else -> track.sizeBytes.coerceAtLeast(0L)
            }
            val hasKnownLength = totalLength > 0L

            val rangeResult = if (hasKnownLength) {
                parseByteRangeResult(rangeHeader, totalLength)
            } else {
                ByteRangeResult.None
            }
            if (rangeResult is ByteRangeResult.Unsatisfiable) {
                val headers = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    append("Content-Range: bytes */$totalLength\r\n")
                    append("Content-Length: 0\r\n")
                    append("X-Content-Type-Options: nosniff\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(Charsets.UTF_8))
                output.flush()
                return
            }

            val parsedRange = (rangeResult as? ByteRangeResult.Satisfiable)?.let { it.start to it.end }
            val startByte = parsedRange?.first ?: 0L
            val endByte = parsedRange?.second ?: (totalLength - 1L).coerceAtLeast(0L)
            val contentLength = if (hasKnownLength) (endByte - startByte + 1L).coerceAtLeast(0L) else -1L
            val isPartial = parsedRange != null
            val responseContentType = if (track.fileExtension.equals("m4a", ignoreCase = true)) {
                "audio/mp4"
            } else {
                track.mimeType
            }

            val opFlag = if (hasKnownLength) "01" else "00"
            val headerText = buildString {
                if (isPartial) {
                    append("HTTP/1.1 206 Partial Content\r\n")
                    append("Content-Range: bytes $startByte-$endByte/$totalLength\r\n")
                } else {
                    append("HTTP/1.1 200 OK\r\n")
                }
                append("Content-Type: $responseContentType\r\n")
                if (contentLength >= 0L) {
                    append("Content-Length: $contentLength\r\n")
                }
                append("Accept-Ranges: ${if (hasKnownLength) "bytes" else "none"}\r\n")
                append("X-Content-Type-Options: nosniff\r\n")
                append("transferMode.dlna.org: Streaming\r\n")
                append("contentFeatures.dlna.org: DLNA.ORG_OP=$opFlag;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
                append("Connection: close\r\n\r\n")
            }

            output.write(headerText.toByteArray(Charsets.UTF_8))
            output.flush()

            if (headOnly) return

            if (!isPartial || startByte == 0L) {
                onLog("HTTP", "Stream '${track.title}' → $clientHost (${if (isPartial) "$startByte-$endByte" else "completo"})")
            }
            incrementStreams(1)
            try {
                descriptor.createInputStream().use { stream ->
                    if (startByte > 0L) {
                        val seekedViaChannel = (stream as? FileInputStream)?.let { fis ->
                            runCatching {
                                fis.channel.position(descriptor.startOffset + startByte)
                                true
                            }.getOrDefault(false)
                        } ?: false
                        if (!seekedViaChannel) {
                            skipFully(stream, startByte)
                        }
                    }
                    val buffer = ByteArray(64 * 1024)
                    var remaining = if (contentLength >= 0L) contentLength else Long.MAX_VALUE
                    while (remaining > 0L) {
                        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                        val read = stream.read(buffer, 0, toRead)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        remaining -= read
                    }
                    output.flush()
                }
            } catch (_: Exception) {
                // Client disconnected or aborted seek
            } finally {
                incrementStreams(-1)
            }
        }
    }

    private fun serveAlbumArt(output: OutputStream, albumId: Long?, headOnly: Boolean) {
        if (albumId == null || albumId <= 0L) {
            sendTextResponse(output, 404, "Not Found", "text/plain", "No art")
            return
        }

        val cached = getOrLoadAlbumArt(albumId)
        if (cached == null) {
            sendTextResponse(output, 404, "Not Found", "text/plain", "No art")
            return
        }

        val headerText = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: ${cached.contentType}\r\n")
            append("Content-Length: ${cached.bytes.size}\r\n")
            append("Cache-Control: max-age=86400\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headerText.toByteArray(Charsets.UTF_8))
        if (!headOnly) {
            output.write(cached.bytes)
        }
        output.flush()
    }

    private fun getOrLoadAlbumArt(albumId: Long): CachedArt? {
        albumArtCache.get(albumId)?.let { return it }
        val now = System.currentTimeMillis()
        val missingUntil = missingArtCache[albumId]
        if (missingUntil != null && now < missingUntil) {
            return null
        }
        val stripe = artLoadStripes[(albumId.hashCode() and 0x7FFFFFFF) % ART_LOCK_STRIPES]
        return synchronized(stripe) {
            albumArtCache.get(albumId)?.let { return it }
            val refreshedMissing = missingArtCache[albumId]
            if (refreshedMissing != null && System.currentTimeMillis() < refreshedMissing) {
                return null
            }
            when (val result = loadAlbumArt(albumId)) {
                is ArtLoadResult.Found -> {
                    if (!stopped) {
                        missingArtCache.remove(albumId)
                        if (result.art.bytes.size <= MAX_SINGLE_CACHED_ART_BYTES) {
                            albumArtCache.put(albumId, result.art)
                        }
                    }
                    result.art
                }
                ArtLoadResult.Missing -> {
                    if (!stopped) {
                        val nowMs = System.currentTimeMillis()
                        if (missingArtCache.size >= MAX_NEGATIVE_ART_ENTRIES) {
                            missingArtCache.entries.removeIf { it.value <= nowMs }
                        }
                        if (missingArtCache.size >= MAX_NEGATIVE_ART_ENTRIES) {
                            val oldestKey = missingArtCache.entries.minByOrNull { it.value }?.key
                            if (oldestKey != null) {
                                missingArtCache.remove(oldestKey)
                            }
                        }
                        if (missingArtCache.size < MAX_NEGATIVE_ART_ENTRIES) {
                            missingArtCache[albumId] = nowMs + NEGATIVE_ART_CACHE_TTL_MS
                        }
                    }
                    null
                }
                ArtLoadResult.TransientError -> null
            }
        }
    }

    private fun loadAlbumArt(albumId: Long): ArtLoadResult {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val albumUri = ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, albumId)
                val bitmap = context.contentResolver.loadThumbnail(albumUri, Size(ART_MAX_DIMENSION_PX, ART_MAX_DIMENSION_PX), null)
                compressBitmapToJpeg(bitmap)
            } else {
                val artUri = ContentUris.withAppendedId(
                    Uri.parse("content://media/external/audio/albumart"),
                    albumId
                )
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                val openedBounds = context.contentResolver.openInputStream(artUri)?.use { input ->
                    BitmapFactory.decodeStream(input, null, bounds)
                    true
                } ?: false
                if (!openedBounds) return ArtLoadResult.Missing
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return ArtLoadResult.Missing

                val decodeOptions = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, ART_MAX_DIMENSION_PX)
                }
                val bitmap = context.contentResolver.openInputStream(artUri)?.use { input ->
                    BitmapFactory.decodeStream(input, null, decodeOptions)
                } ?: return ArtLoadResult.Missing
                compressBitmapToJpeg(bitmap)
            }
        } catch (_: FileNotFoundException) {
            ArtLoadResult.Missing
        } catch (_: OutOfMemoryError) {
            ArtLoadResult.TransientError
        } catch (_: Exception) {
            ArtLoadResult.TransientError
        }
    }

    private fun compressBitmapToJpeg(bitmap: Bitmap): ArtLoadResult {
        return try {
            ByteArrayOutputStream().use { baos ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, baos)) {
                    ArtLoadResult.TransientError
                } else {
                    ArtLoadResult.Found(CachedArt(baos.toByteArray(), "image/jpeg"))
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun incrementStreams(delta: Int) {
        val updated = synchronized(activeStreamLock) {
            if (stopped) return
            activeStreams = (activeStreams + delta).coerceAtLeast(0)
            activeStreams
        }
        onActiveStreamsChanged(updated)
    }

    private fun sendTextResponse(
        output: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: String,
        headOnly: Boolean = false
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Server: Android UPnP/1.0 SonoraCast/1.0\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.UTF_8))
        if (!headOnly) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun readLine(input: InputStream): String? {
        var b = input.read()
        if (b == -1) return null
        var buffer = ByteArray(128)
        var size = 0
        while (b != -1) {
            if (b == '\n'.code) break
            if (size >= MAX_HEADER_LINE_BYTES) {
                throw HttpProtocolException(431, "Request Header Fields Too Large", "Header line exceeds limit")
            }
            if (size == buffer.size) {
                buffer = buffer.copyOf(minOf(buffer.size * 2, MAX_HEADER_LINE_BYTES))
            }
            buffer[size++] = b.toByte()
            b = input.read()
        }
        val length = if (size > 0 && buffer[size - 1] == '\r'.code.toByte()) size - 1 else size
        return String(buffer, 0, length, Charsets.ISO_8859_1)
    }

    private fun readExactBytes(
        input: InputStream,
        length: Int,
        beforeRead: () -> Unit = {}
    ): ByteArray {
        val out = ByteArrayOutputStream(minOf(length, 8192))
        val buffer = ByteArray(8192)
        var remaining = length
        while (remaining > 0) {
            beforeRead()
            val read = input.read(buffer, 0, minOf(buffer.size, remaining))
            if (read == -1) break
            out.write(buffer, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun readChunkedBody(
        input: InputStream,
        maxBytes: Int,
        beforeRead: () -> Unit = {}
    ): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            beforeRead()
            val sizeLine = readLine(input)?.trim()
                ?: throw HttpProtocolException(400, "Bad Request", "Unexpected EOF in chunked body")
            val sizeToken = sizeLine.substringBefore(';').trim()
            if (!isValidChunkSizeToken(sizeToken)) {
                throw HttpProtocolException(400, "Bad Request", "Invalid chunk size")
            }
            val chunkSize = sizeToken.toIntOrNull(16)
                ?: throw HttpProtocolException(400, "Bad Request", "Invalid chunk size")
            if (chunkSize == 0) {
                // Consume trailing headers with strict count and byte limits
                var trailerCount = 0
                var trailerBytes = 0
                while (true) {
                    beforeRead()
                    val trailer = readLine(input) ?: break
                    if (trailer.isEmpty()) break
                    trailerCount++
                    trailerBytes += trailer.length + 2
                    if (trailerCount > MAX_HEADER_COUNT || trailerBytes > MAX_TOTAL_HEADER_BYTES) {
                        throw HttpProtocolException(431, "Request Header Fields Too Large", "Trailers exceed server limit")
                    }
                }
                break
            }
            if (chunkSize > maxBytes - out.size()) {
                throw HttpProtocolException(413, "Payload Too Large", "Chunked body exceeds limit")
            }
            val chunk = readExactBytes(input, chunkSize, beforeRead)
            if (chunk.size != chunkSize) {
                throw HttpProtocolException(400, "Bad Request", "Truncated chunk")
            }
            out.write(chunk)
            beforeRead()
            val crlf = readLine(input)
            if (crlf == null || crlf.isNotEmpty()) {
                throw HttpProtocolException(400, "Bad Request", "Malformed chunk terminator")
            }
        }
        return out.toByteArray()
    }

    private fun skipFully(stream: InputStream, bytesToSkip: Long) {
        var remaining = bytesToSkip
        val discard = ByteArray(8192)
        while (remaining > 0L) {
            val skipped = stream.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                val read = stream.read(discard, 0, minOf(discard.size.toLong(), remaining).toInt())
                if (read == -1) throw EOFException("Unexpected EOF while seeking")
                remaining -= read
            }
        }
    }

    companion object {
        private const val MAX_CONCURRENT_CONNECTIONS = 32
        private const val MAX_CONCURRENT_REJECTIONS = 8
        private const val MAX_HTTP_WORKERS = MAX_CONCURRENT_CONNECTIONS + MAX_CONCURRENT_REJECTIONS
        private const val REJECT_TIMEOUT_MS = 1_500
        private const val REQUEST_READ_TIMEOUT_MS = 15_000
        private const val REQUEST_READ_DEADLINE_NANOS = 15_000_000_000L
        private const val STREAM_SO_TIMEOUT_MS = 30_000
        private const val ART_LOCK_STRIPES = 16
        private const val MAX_SOAP_BODY_BYTES = 1_048_576
        private const val MAX_HEADER_LINE_BYTES = 8_192
        private const val MAX_HEADER_COUNT = 64
        private const val MAX_TOTAL_HEADER_BYTES = 32_768
        private const val ALBUM_ART_CACHE_BYTES = 6 * 1024 * 1024
        private const val MAX_SINGLE_CACHED_ART_BYTES = 512 * 1024
        private const val ART_MAX_DIMENSION_PX = 400
        private const val NEGATIVE_ART_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val MAX_NEGATIVE_ART_ENTRIES = 512

        internal fun calculateInSampleSize(width: Int, height: Int, maxDimension: Int): Int {
            var sampleSize = 1
            if (width <= 0 || height <= 0 || maxDimension <= 0) return 1
            var halfWidth = width / 2
            var halfHeight = height / 2
            while (halfWidth / sampleSize >= maxDimension || halfHeight / sampleSize >= maxDimension) {
                sampleSize *= 2
            }
            return sampleSize
        }

        private const val ACCEPT_ERROR_BACKOFF_MS = 50L
        private const val MAX_ACCEPT_ERROR_BACKOFF_MS = 500L

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val MEDIA_EXT_REGEX = Regex("^[A-Za-z0-9]{1,8}$")
        private val IPV6_BRACKET_REGEX = Regex("^\\[([0-9A-Fa-f:]+)](?::([0-9]{1,5}))?$")
        private val IPV4_OR_HOST_REGEX = Regex("^[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?(?::([0-9]{1,5}))?$")

        internal fun isChunkedTransferEncoding(headerValue: String?): Boolean {
            if (headerValue.isNullOrBlank()) return false
            val tokens = headerValue.split(',')
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() }
            return tokens.isNotEmpty() && tokens.last() == "chunked" && tokens.dropLast(1).none { it == "chunked" }
        }

        internal fun isSafeHostHeader(host: String?): Boolean {
            if (host.isNullOrBlank()) return false
            val trimmed = host.trim()
            if (trimmed.contains("..")) return false
            val ipv6Match = IPV6_BRACKET_REGEX.matchEntire(trimmed)
            val portStr = if (ipv6Match != null) {
                if (!isValidIpv6Literal(ipv6Match.groupValues[1])) return false
                ipv6Match.groupValues.getOrNull(2)
            } else {
                val hostMatch = IPV4_OR_HOST_REGEX.matchEntire(trimmed) ?: return false
                hostMatch.groupValues.getOrNull(1)
            }
            if (!portStr.isNullOrEmpty()) {
                val p = portStr.toIntOrNull() ?: return false
                if (p !in 1..65535) return false
            }
            return true
        }

        internal fun isAllowedBaseUrlHost(
            host: String,
            activeLocalIp: String,
            serverPort: Int? = null
        ): Boolean {
            val trimmed = host.trim()
            val hostname: String
            val portStr: String?
            if (trimmed.startsWith('[')) {
                val closeBracket = trimmed.indexOf(']')
                if (closeBracket <= 1) return false
                hostname = trimmed.substring(1, closeBracket).lowercase(Locale.ROOT)
                val afterBracket = trimmed.substring(closeBracket + 1)
                portStr = when {
                    afterBracket.isEmpty() -> null
                    afterBracket.startsWith(':') -> afterBracket.substring(1)
                    else -> return false
                }
            } else {
                val colon = trimmed.indexOf(':')
                hostname = (if (colon >= 0) trimmed.substring(0, colon) else trimmed).lowercase(Locale.ROOT)
                portStr = if (colon >= 0) trimmed.substring(colon + 1) else null
            }
            if (hostname == "0.0.0.0") return false
            if (serverPort != null) {
                val parsedPort = portStr?.takeIf { isDigitsOnly(it) }?.toIntOrNull() ?: return false
                if (parsedPort != serverPort) return false
            }
            val normalizedLocalIp = activeLocalIp.lowercase(Locale.ROOT)
            val matchesActiveIp = normalizedLocalIp != "0.0.0.0" && hostname == normalizedLocalIp
            return matchesActiveIp ||
                hostname == "localhost" ||
                hostname == "127.0.0.1" ||
                hostname == "::1"
        }

        private fun isValidIpv6Literal(address: String): Boolean {
            if (address.isEmpty() || address.contains(":::")) return false
            val doubleColonParts = address.split("::")
            if (doubleColonParts.size > 2) return false

            fun isValidGroup(group: String): Boolean {
                if (group.length !in 1..4) return false
                for (ch in group) {
                    val isHex = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
                    if (!isHex) return false
                }
                return true
            }

            return if (doubleColonParts.size == 2) {
                val left = if (doubleColonParts[0].isEmpty()) emptyList() else doubleColonParts[0].split(':')
                val right = if (doubleColonParts[1].isEmpty()) emptyList() else doubleColonParts[1].split(':')
                left.size + right.size < 8 && left.all(::isValidGroup) && right.all(::isValidGroup)
            } else {
                val groups = address.split(':')
                groups.size == 8 && groups.all(::isValidGroup)
            }
        }

        internal sealed interface ByteRangeResult {
            data object None : ByteRangeResult
            data class Satisfiable(val start: Long, val end: Long) : ByteRangeResult
            data object Unsatisfiable : ByteRangeResult
        }

        internal fun isDigitsOnly(value: String): Boolean {
            if (value.isEmpty()) return false
            for (ch in value) {
                if (ch !in '0'..'9') return false
            }
            return true
        }

        internal fun isValidChunkSizeToken(token: String): Boolean {
            if (token.isEmpty()) return false
            for (ch in token) {
                val isHex = (ch in '0'..'9') || (ch in 'a'..'f') || (ch in 'A'..'F')
                if (!isHex) return false
            }
            return true
        }

        internal fun parseMediaTrackId(mediaSpec: String): Long? {
            if (mediaSpec.isEmpty() || mediaSpec.contains('/')) return null
            val dotIndex = mediaSpec.indexOf('.')
            val idToken = if (dotIndex >= 0) mediaSpec.substring(0, dotIndex) else mediaSpec
            if (dotIndex >= 0 && !MEDIA_EXT_REGEX.matches(mediaSpec.substring(dotIndex + 1))) {
                return null
            }
            return if (isDigitsOnly(idToken)) idToken.toLongOrNull() else null
        }

        internal fun extractRequestPath(target: String): String {
            val withoutQuery = target.substringBefore('?').substringBefore('#')
            if (withoutQuery.startsWith("http://", ignoreCase = true) ||
                withoutQuery.startsWith("https://", ignoreCase = true)
            ) {
                val afterScheme = withoutQuery.substringAfter("://")
                val slash = afterScheme.indexOf('/')
                return if (slash >= 0) afterScheme.substring(slash) else "/"
            }
            return withoutQuery
        }

        internal fun isValidHttpVersion(version: String): Boolean {
            if (!version.startsWith("HTTP/")) return false
            val rest = version.substring(5)
            val dot = rest.indexOf('.')
            return if (dot < 0) {
                isDigitsOnly(rest)
            } else {
                isDigitsOnly(rest.substring(0, dot)) && isDigitsOnly(rest.substring(dot + 1))
            }
        }

        internal fun parseByteRangeResult(rangeHeader: String?, totalLength: Long): ByteRangeResult {
            if (rangeHeader.isNullOrBlank() || totalLength <= 0L) return ByteRangeResult.None
            val trimmed = rangeHeader.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return ByteRangeResult.None
            val rangeSpec = trimmed.substringAfter('=')
            if (rangeSpec.contains(',')) return ByteRangeResult.None
            val spec = rangeSpec.trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return ByteRangeResult.None

            val startPart = spec.substring(0, dash).trim()
            val endPart = spec.substring(dash + 1).trim()

            return if (startPart.isEmpty()) {
                if (!isDigitsOnly(endPart)) return ByteRangeResult.None
                val suffixLength = endPart.toLongOrNull() ?: return ByteRangeResult.None
                if (suffixLength <= 0L) return ByteRangeResult.Unsatisfiable
                val start = (totalLength - suffixLength).coerceAtLeast(0L)
                ByteRangeResult.Satisfiable(start, totalLength - 1L)
            } else {
                if (!isDigitsOnly(startPart)) return ByteRangeResult.None
                val start = startPart.toLongOrNull() ?: return ByteRangeResult.None
                if (endPart.isNotEmpty() && !isDigitsOnly(endPart)) return ByteRangeResult.None
                val parsedEnd = if (endPart.isEmpty()) {
                    totalLength - 1L
                } else {
                    endPart.toLongOrNull() ?: return ByteRangeResult.None
                }
                if (start >= totalLength || parsedEnd < start) return ByteRangeResult.Unsatisfiable
                val end = parsedEnd.coerceAtMost(totalLength - 1L)
                ByteRangeResult.Satisfiable(start, end)
            }
        }

        internal fun parseByteRange(rangeHeader: String?, totalLength: Long): Pair<Long, Long>? {
            return (parseByteRangeResult(rangeHeader, totalLength) as? ByteRangeResult.Satisfiable)
                ?.let { it.start to it.end }
        }
    }
}
