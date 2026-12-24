package com.example.data.model

data class AudioTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val albumId: Long,
    val genre: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val mimeType: String,
    val fileExtension: String,
    val trackNumber: Int,
    val contentUriString: String,
    val discNumber: Int = 0,
    val hasArtistMetadata: Boolean = true,
    val hasAlbumMetadata: Boolean = true,
    val hasGenreMetadata: Boolean = true
)

sealed interface MediaNode {
    val id: String
    val parentId: String
    val title: String

    data class Container(
        override val id: String,
        override val parentId: String,
        override val title: String,
        val upnpClass: String,
        val childCount: Int,
        val artist: String? = null,
        val albumArtAlbumId: Long? = null
    ) : MediaNode

    data class TrackItem(
        override val id: String,
        override val parentId: String,
        val track: AudioTrack
    ) : MediaNode {
        override val title: String get() = track.title
    }
}

data class BrowsePage(
    val nodes: List<MediaNode>,
    val totalMatches: Int
)

enum class ServerStatus {
    INACTIVE,
    STARTING,
    ACTIVE,
    ERROR
}

data class DlnaLogEntry(
    val id: Long,
    val timestamp: String,
    val protocol: String,
    val message: String
)
