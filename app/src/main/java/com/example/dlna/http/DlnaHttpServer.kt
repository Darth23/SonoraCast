package com.example.dlna.http

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale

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
    private var scope: CoroutineScope? = null
    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private val activeStreamLock = Any()
    private var activeStreams = 0

    fun start() {
        stop()
        val serverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = serverScope

        val sock = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        serverSocket = sock
        onLog("HTTP", "Servidor HTTP iniciado en http://${localIpProvider()}:$port")

        acceptJob = serverScope.launch {
            while (isActive && !sock.isClosed) {
                try {
                    val client = sock.accept()
                    launch { handleClient(client) }
                } catch (_: Exception) {
                    if (!isActive || sock.isClosed) break
                }
            }
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        scope?.cancel()
        scope = null
        synchronized(activeStreamLock) {
            activeStreams = 0
        }
        onActiveStreamsChanged(0)
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.US)
            val rawPath = parts[1].substringBefore('?')

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }

            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 1_048_576) ?: 0
            val bodyBytes = if (contentLength > 0) readExactBytes(input, contentLength) else ByteArray(0)
            val bodyString = bodyBytes.toString(Charsets.UTF_8)

            val hostHeader = headers["host"]
            val baseUrl = if (!hostHeader.isNullOrBlank()) {
                "http://$hostHeader"
            } else {
                "http://${localIpProvider()}:$port"
            }

            when {
                (method == "GET" || method == "HEAD") && rawPath == "/description.xml" -> {
                    val xml = UpnpDescriptors.buildDeviceDescription(
                        udn = deviceUuid,
                        friendlyName = friendlyNameProvider(),
                        baseUrl = baseUrl
                    )
                    sendTextResponse(output, 200, "OK", "text/xml; charset=\"utf-8\"", xml, headOnly = method == "HEAD")
                }

                (method == "GET" || method == "HEAD") && rawPath == "/scpd/ContentDirectory.xml" -> {
                    sendTextResponse(
                        output,
                        200,
                        "OK",
                        "text/xml; charset=\"utf-8\"",
                        UpnpDescriptors.CONTENT_DIRECTORY_SCPD,
                        headOnly = method == "HEAD"
                    )
                }

                (method == "GET" || method == "HEAD") && rawPath == "/scpd/ConnectionManager.xml" -> {
                    sendTextResponse(
                        output,
                        200,
                        "OK",
                        "text/xml; charset=\"utf-8\"",
                        UpnpDescriptors.CONNECTION_MANAGER_SCPD,
                        headOnly = method == "HEAD"
                    )
                }

                method == "POST" && rawPath == "/control/ContentDirectory" -> {
                    val soapReq = SoapParser.parse(headers["soapaction"], bodyString)
                    val result = contentDirectoryHandler.handle(soapReq, baseUrl)
                    sendTextResponse(
                        output,
                        if (result.isSuccess) 200 else 500,
                        if (result.isSuccess) "OK" else "Internal Server Error",
                        "text/xml; charset=\"utf-8\"",
                        result.xmlBody
                    )
                }

                method == "POST" && rawPath == "/control/ConnectionManager" -> {
                    val soapReq = SoapParser.parse(headers["soapaction"], bodyString)
                    val result = connectionManagerHandler.handle(soapReq)
                    sendTextResponse(
                        output,
                        if (result.isSuccess) 200 else 500,
                        if (result.isSuccess) "OK" else "Internal Server Error",
                        "text/xml; charset=\"utf-8\"",
                        result.xmlBody
                    )
                }

                (method == "GET" || method == "HEAD") && rawPath.startsWith("/media/") -> {
                    val idToken = rawPath.removePrefix("/media/").substringBefore('.')
                    val trackId = idToken.toLongOrNull()
                    val track = trackId?.let { libraryProvider().getTrackById(it) }
                    if (track == null) {
                        sendTextResponse(output, 404, "Not Found", "text/plain", "Track not found")
                    } else {
                        serveAudioTrack(
                            output = output,
                            track = track,
                            rangeHeader = headers["range"],
                            headOnly = method == "HEAD",
                            clientHost = client.inetAddress?.hostAddress ?: "LAN"
                        )
                    }
                }

                (method == "GET" || method == "HEAD") && rawPath.startsWith("/art/") -> {
                    val albumId = rawPath.removePrefix("/art/").toLongOrNull()
                    serveAlbumArt(output, albumId, headOnly = method == "HEAD")
                }

                else -> {
                    sendTextResponse(output, 404, "Not Found", "text/plain", "Not Found")
                }
            }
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
        val afd = runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r") }.getOrNull()

        if (afd == null) {
            sendTextResponse(output, 404, "Not Found", "text/plain", "Audio file unavailable")
            return
        }

        afd.use { descriptor ->
            val statSize = runCatching { descriptor.parcelFileDescriptor.statSize }.getOrDefault(-1L)
            val totalLength = descriptor.length.takeIf { it > 0L }
                ?: statSize.takeIf { it > 0L }
                ?: track.sizeBytes

            val parsedRange = if (totalLength > 0L) parseByteRange(rangeHeader, totalLength) else null
            if (rangeHeader != null && totalLength > 0L && parsedRange == null) {
                val headers = buildString {
                    append("HTTP/1.1 416 Range Not Satisfiable\r\n")
                    append("Content-Range: bytes */$totalLength\r\n")
                    append("Connection: close\r\n\r\n")
                }
                output.write(headers.toByteArray(Charsets.UTF_8))
                output.flush()
                return
            }

            val startByte = parsedRange?.first ?: 0L
            val endByte = parsedRange?.second ?: (totalLength - 1L).coerceAtLeast(0L)
            val contentLength = if (totalLength > 0L) (endByte - startByte + 1L).coerceAtLeast(0L) else -1L
            val isPartial = parsedRange != null
            val responseContentType = if (track.fileExtension.equals("m4a", ignoreCase = true)) {
                "audio/mp4"
            } else {
                track.mimeType
            }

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
                append("Accept-Ranges: bytes\r\n")
                append("transferMode.dlna.org: Streaming\r\n")
                append("contentFeatures.dlna.org: DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000\r\n")
                append("Connection: close\r\n\r\n")
            }

            output.write(headerText.toByteArray(Charsets.UTF_8))
            output.flush()

            if (headOnly) return

            onLog("HTTP", "Stream '${track.title}' → $clientHost (${if (isPartial) "$startByte-$endByte" else "completo"})")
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

        val bytes = loadAlbumArtBytes(albumId)
        if (bytes == null) {
            sendTextResponse(output, 404, "Not Found", "text/plain", "No art")
            return
        }

        val headerText = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: image/jpeg\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: max-age=86400\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headerText.toByteArray(Charsets.UTF_8))
        if (!headOnly) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun loadAlbumArtBytes(albumId: Long): ByteArray? {
        return runCatching {
            val artUri = ContentUris.withAppendedId(
                Uri.parse("content://media/external/audio/albumart"),
                albumId
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val albumUri = ContentUris.withAppendedId(MediaStore.Audio.Albums.EXTERNAL_CONTENT_URI, albumId)
                val bitmap = context.contentResolver.loadThumbnail(albumUri, Size(400, 400), null)
                ByteArrayOutputStream().use { baos ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, baos)
                    bitmap.recycle()
                    baos.toByteArray()
                }
            } else {
                context.contentResolver.openInputStream(artUri)?.use { it.readBytes() }
            }
        }.getOrNull()
    }

    private fun incrementStreams(delta: Int) {
        val updated = synchronized(activeStreamLock) {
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
            append("Server: Android UPnP/1.0 SonoraCast/1.0\r\n")
            append("EXT:\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(Charsets.UTF_8))
        if (!headOnly) {
            output.write(bytes)
        }
        output.flush()
    }

    private fun readLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        var b = input.read()
        if (b == -1) return null
        while (b != -1) {
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                baos.write(b)
            }
            if (baos.size() > 8192) break
            b = input.read()
        }
        return baos.toString("UTF-8")
    }

    private fun readExactBytes(input: InputStream, length: Int): ByteArray {
        val result = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(result, offset, length - offset)
            if (read == -1) break
            offset += read
        }
        return if (offset == length) result else result.copyOf(offset)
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
        internal fun parseByteRange(rangeHeader: String?, totalLength: Long): Pair<Long, Long>? {
            if (rangeHeader.isNullOrBlank() || totalLength <= 0L) return null
            val trimmed = rangeHeader.trim()
            if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
            val spec = trimmed.substringAfter('=').substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null

            val startPart = spec.substring(0, dash).trim()
            val endPart = spec.substring(dash + 1).trim()

            return if (startPart.isEmpty()) {
                val suffixLength = endPart.toLongOrNull() ?: return null
                if (suffixLength <= 0L) return null
                val start = (totalLength - suffixLength).coerceAtLeast(0L)
                start to (totalLength - 1L)
            } else {
                val start = startPart.toLongOrNull() ?: return null
                if (start < 0L || start >= totalLength) return null
                val end = if (endPart.isEmpty()) {
                    totalLength - 1L
                } else {
                    (endPart.toLongOrNull() ?: return null).coerceAtMost(totalLength - 1L)
                }
                if (end < start) return null
                start to end
            }
        }
    }
}
