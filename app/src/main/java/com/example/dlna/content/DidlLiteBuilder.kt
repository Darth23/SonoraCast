package com.example.dlna.content

import com.example.data.model.MediaNode
import com.example.dlna.xml.XmlEscaper
import java.util.Locale

object DidlLiteBuilder {

    private const val DIDL_HEADER =
        """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" xmlns:dlna="urn:schemas-dlna-org:metadata-1-0/">"""
    private const val DIDL_FOOTER = "</DIDL-Lite>"

    fun buildDidlLite(nodes: List<MediaNode>, baseUrl: String): String {
        val safeBase = XmlEscaper.escape(baseUrl.trimEnd('/'))
        val sb = StringBuilder(nodes.size * 320 + 256)
        sb.append(DIDL_HEADER)
        for (node in nodes) {
            when (node) {
                is MediaNode.Container -> appendContainer(sb, node, safeBase)
                is MediaNode.TrackItem -> appendTrack(sb, node, safeBase)
            }
        }
        sb.append(DIDL_FOOTER)
        return sb.toString()
    }

    private fun appendContainer(
        sb: StringBuilder,
        container: MediaNode.Container,
        safeBaseUrl: String
    ) {
        val id = XmlEscaper.escape(container.id)
        val parentId = XmlEscaper.escape(container.parentId)
        val title = XmlEscaper.escape(container.title)
        val upnpClass = XmlEscaper.escape(container.upnpClass)

        sb.append("""<container id="$id" parentID="$parentId" restricted="1" searchable="1" childCount="${container.childCount}">""")
        sb.append("<dc:title>$title</dc:title>")
        sb.append("<upnp:class>$upnpClass</upnp:class>")
        container.artist?.takeIf { it.isNotBlank() }?.let {
            sb.append("<upnp:artist>${XmlEscaper.escape(it)}</upnp:artist>")
        }
        if (container.albumArtAlbumId != null && container.albumArtAlbumId > 0L) {
            sb.append("""<upnp:albumArtURI dlna:profileID="JPEG_SM">$safeBaseUrl/art/${container.albumArtAlbumId}</upnp:albumArtURI>""")
        }
        sb.append("</container>")
    }

    private fun appendTrack(
        sb: StringBuilder,
        item: MediaNode.TrackItem,
        safeBaseUrl: String
    ) {
        val track = item.track
        val id = XmlEscaper.escape(item.id)
        val parentId = XmlEscaper.escape(item.parentId)
        val title = XmlEscaper.escape(track.title)
        val artist = XmlEscaper.escape(track.artist)
        val album = XmlEscaper.escape(track.album)
        val genre = XmlEscaper.escape(track.genre)
        val duration = formatDuration(track.durationMs)
        val protocolInfo = buildProtocolInfo(track.mimeType, hasKnownLength = track.sizeBytes > 0L)
        val extSuffix = track.fileExtension.takeIf { it.isNotBlank() }?.let { ".${XmlEscaper.escape(it)}" }.orEmpty()
        val mediaUrl = "$safeBaseUrl/media/${track.id}$extSuffix"

        sb.append("""<item id="$id" parentID="$parentId" restricted="1">""")
        sb.append("<dc:title>$title</dc:title>")
        sb.append("<dc:creator>$artist</dc:creator>")
        sb.append("<upnp:class>object.item.audioItem.musicTrack</upnp:class>")
        sb.append("<upnp:artist>$artist</upnp:artist>")
        sb.append("<upnp:album>$album</upnp:album>")
        sb.append("<upnp:genre>$genre</upnp:genre>")
        if (track.trackNumber > 0) {
            sb.append("<upnp:originalTrackNumber>${track.trackNumber}</upnp:originalTrackNumber>")
        }
        if (track.albumId > 0L) {
            sb.append("""<upnp:albumArtURI dlna:profileID="JPEG_SM">$safeBaseUrl/art/${track.albumId}</upnp:albumArtURI>""")
        }
        val sizeAttr = if (track.sizeBytes > 0L) """ size="${track.sizeBytes}"""" else ""
        val durationAttr = if (track.durationMs > 0L) """ duration="$duration"""" else ""
        sb.append("""<res protocolInfo="$protocolInfo"$durationAttr$sizeAttr>$mediaUrl</res>""")
        sb.append("</item>")
    }

    fun formatDuration(durationMs: Long): String {
        val totalSeconds = (durationMs / 1000L).coerceAtLeast(0L)
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return buildString(10) {
            append(hours)
            append(':')
            if (minutes < 10L) append('0')
            append(minutes)
            append(':')
            if (seconds < 10L) append('0')
            append(seconds)
        }
    }

    fun buildProtocolInfo(mimeType: String, hasKnownLength: Boolean = true): String {
        val baseMime = mimeType
            .substringBefore(';')
            .trim()
            .lowercase(Locale.ROOT)
        val safeMime = baseMime.takeIf { SAFE_MIME_REGEX.matches(it) } ?: "audio/mpeg"
        val normalizedMime = when (safeMime) {
            "audio/m4a", "audio/x-m4a", "audio/mp4a-latm" -> "audio/mp4"
            else -> safeMime
        }
        val pn = when (normalizedMime) {
            "audio/mpeg" -> "DLNA.ORG_PN=MP3;"
            else -> ""
        }
        val opFlag = if (hasKnownLength) "01" else "00"
        return "http-get:*:$normalizedMime:${pn}DLNA.ORG_OP=$opFlag;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
    }

    private val SAFE_MIME_REGEX = Regex("^[a-z0-9!#\$&^_.+-]+/[a-z0-9!#\$&^_.+-]+$")
}
