package com.example.data.model

import java.security.MessageDigest
import java.util.Locale

class MusicLibrary(val tracks: List<AudioTrack>) {

    private val tracksById: Map<Long, AudioTrack> = tracks.associateBy { it.id }

    private val containersById: MutableMap<String, MediaNode.Container> = mutableMapOf()
    private val childrenByContainerId: MutableMap<String, List<MediaNode>> = mutableMapOf()
    private val trackNodesByObjectId: MutableMap<String, MediaNode.TrackItem> = mutableMapOf()

    val artistCount: Int
    val albumCount: Int
    val genreCount: Int

    init {
        val byArtist = tracks
            .groupBy { it.artist.ifBlank { "Artista desconocido" }.lowercase(Locale.ROOT) }
            .entries
            .map { (key, group) -> Triple(key, group.first().artist.ifBlank { "Artista desconocido" }, group) }
            .sortedBy { it.first }
        val byAlbum = tracks
            .groupBy { it.albumId to it.album.ifBlank { "Álbum desconocido" }.lowercase(Locale.ROOT) }
            .entries
            .map { (key, group) ->
                Triple(key.first to key.second, group.first().album.ifBlank { "Álbum desconocido" }, group)
            }
            .sortedBy { it.first.second }
        val byGenre = tracks
            .groupBy { it.genre.ifBlank { "Música" }.lowercase(Locale.ROOT) }
            .entries
            .map { (key, group) -> Triple(key, group.first().genre.ifBlank { "Música" }, group) }
            .sortedBy { it.first }

        artistCount = byArtist.size
        albumCount = byAlbum.size
        genreCount = byGenre.size

        val rootChildren = listOf(
            MediaNode.Container(
                id = ID_ALL_TRACKS,
                parentId = ID_ROOT,
                title = "Todas las canciones",
                upnpClass = CLASS_STORAGE_FOLDER,
                childCount = tracks.size
            ),
            MediaNode.Container(
                id = ID_ARTISTS,
                parentId = ID_ROOT,
                title = "Artistas",
                upnpClass = CLASS_STORAGE_FOLDER,
                childCount = byArtist.size
            ),
            MediaNode.Container(
                id = ID_ALBUMS,
                parentId = ID_ROOT,
                title = "Álbumes",
                upnpClass = CLASS_STORAGE_FOLDER,
                childCount = byAlbum.size
            ),
            MediaNode.Container(
                id = ID_GENRES,
                parentId = ID_ROOT,
                title = "Géneros",
                upnpClass = CLASS_STORAGE_FOLDER,
                childCount = byGenre.size
            )
        )

        containersById[ID_ROOT] = MediaNode.Container(
            id = ID_ROOT,
            parentId = "-1",
            title = "Biblioteca Musical",
            upnpClass = CLASS_STORAGE_FOLDER,
            childCount = rootChildren.size
        )
        childrenByContainerId[ID_ROOT] = rootChildren
        rootChildren.forEach { containersById[it.id] = it }

        // All Tracks
        val allTrackNodes = tracks
            .sortedBy { it.title.lowercase(Locale.ROOT) }
            .map { track ->
                val node = MediaNode.TrackItem(
                    id = trackObjectId(track.id),
                    parentId = ID_ALL_TRACKS,
                    track = track
                )
                trackNodesByObjectId[node.id] = node
                node
            }
        childrenByContainerId[ID_ALL_TRACKS] = allTrackNodes

        val trackComparator = compareBy<AudioTrack>(
            { if (it.discNumber > 0) it.discNumber else Int.MAX_VALUE },
            { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE },
            { it.title.lowercase(Locale.ROOT) }
        )

        // Artists
        val artistContainers = byArtist.map { (artistKey, artistName, artistTracks) ->
            val containerId = "artist_${stableHash(artistKey)}"
            val sortedTracks = artistTracks.sortedWith(
                compareBy<AudioTrack> { it.album.lowercase(Locale.ROOT) }.then(trackComparator)
            )
            val container = MediaNode.Container(
                id = containerId,
                parentId = ID_ARTISTS,
                title = artistName,
                upnpClass = CLASS_MUSIC_ARTIST,
                childCount = sortedTracks.size,
                artist = artistName,
                albumArtAlbumId = sortedTracks.firstOrNull()?.albumId
            )
            containersById[containerId] = container
            childrenByContainerId[containerId] = sortedTracks.map { track ->
                MediaNode.TrackItem(
                    id = trackObjectId(track.id),
                    parentId = containerId,
                    track = track
                )
            }
            container
        }
        childrenByContainerId[ID_ARTISTS] = artistContainers

        // Albums
        val albumContainers = byAlbum.map { (key, albumName, albumTracks) ->
            val (albumId, albumKey) = key
            val containerId = "album_${albumId}_${stableHash(albumKey)}"
            val sortedTracks = albumTracks.sortedWith(trackComparator)
            val mainArtist = sortedTracks.firstOrNull()?.artist
            val container = MediaNode.Container(
                id = containerId,
                parentId = ID_ALBUMS,
                title = albumName,
                upnpClass = CLASS_MUSIC_ALBUM,
                childCount = sortedTracks.size,
                artist = mainArtist,
                albumArtAlbumId = albumId
            )
            containersById[containerId] = container
            childrenByContainerId[containerId] = sortedTracks.map { track ->
                MediaNode.TrackItem(
                    id = trackObjectId(track.id),
                    parentId = containerId,
                    track = track
                )
            }
            container
        }
        childrenByContainerId[ID_ALBUMS] = albumContainers

        // Genres
        val genreContainers = byGenre.map { (genreKey, genreName, genreTracks) ->
            val containerId = "genre_${stableHash(genreKey)}"
            val sortedTracks = genreTracks.sortedBy { it.title.lowercase(Locale.ROOT) }
            val container = MediaNode.Container(
                id = containerId,
                parentId = ID_GENRES,
                title = genreName,
                upnpClass = CLASS_MUSIC_GENRE,
                childCount = sortedTracks.size
            )
            containersById[containerId] = container
            childrenByContainerId[containerId] = sortedTracks.map { track ->
                MediaNode.TrackItem(
                    id = trackObjectId(track.id),
                    parentId = containerId,
                    track = track
                )
            }
            container
        }
        childrenByContainerId[ID_GENRES] = genreContainers
    }

    fun getTrackById(id: Long): AudioTrack? = tracksById[id]

    fun getNode(objectId: String): MediaNode? {
        return containersById[objectId] ?: trackNodesByObjectId[objectId]
    }

    fun hasContainer(objectId: String): Boolean = containersById.containsKey(objectId)

    fun getChildren(objectId: String, startingIndex: Int, requestedCount: Int): BrowsePage {
        val all = childrenByContainerId[objectId].orEmpty()
        return paginate(all, startingIndex, requestedCount)
    }

    fun search(
        containerId: String,
        searchCriteria: String,
        startingIndex: Int,
        requestedCount: Int
    ): BrowsePage {
        val pool: List<MediaNode> = if (containerId == ID_ROOT || containerId == ID_ALL_TRACKS) {
            childrenByContainerId[ID_ALL_TRACKS].orEmpty()
        } else {
            childrenByContainerId[containerId].orEmpty()
        }

        val terms = extractSearchTerms(searchCriteria)
        val filtered = if (terms.isEmpty() || searchCriteria.trim() == "*") {
            pool
        } else {
            pool.filter { node ->
                when (node) {
                    is MediaNode.TrackItem -> terms.any { query ->
                        node.track.title.contains(query, ignoreCase = true) ||
                            node.track.artist.contains(query, ignoreCase = true) ||
                            node.track.album.contains(query, ignoreCase = true) ||
                            node.track.genre.contains(query, ignoreCase = true)
                    }
                    is MediaNode.Container -> terms.any { query ->
                        node.title.contains(query, ignoreCase = true)
                    }
                }
            }
        }
        return paginate(filtered, startingIndex, requestedCount)
    }

    private fun paginate(items: List<MediaNode>, startingIndex: Int, requestedCount: Int): BrowsePage {
        val total = items.size
        val start = startingIndex.coerceAtLeast(0).coerceAtMost(total)
        val count = if (requestedCount <= 0) total - start else requestedCount.coerceAtMost(total - start)
        val slice = if (start < total && count > 0) items.subList(start, start + count) else emptyList()
        return BrowsePage(nodes = slice, totalMatches = total)
    }

    private fun extractSearchTerms(criteria: String): List<String> {
        return QUOTED_TERM_REGEX.findAll(criteria)
            .map { it.groupValues[1] }
            .filter { it.isNotBlank() && !it.startsWith("object.") }
            .toList()
    }

    companion object {
        const val ID_ROOT = "0"
        const val ID_ALL_TRACKS = "all_tracks"
        const val ID_ARTISTS = "artists"
        const val ID_ALBUMS = "albums"
        const val ID_GENRES = "genres"

        const val CLASS_STORAGE_FOLDER = "object.container.storageFolder"
        const val CLASS_MUSIC_ARTIST = "object.container.person.musicArtist"
        const val CLASS_MUSIC_ALBUM = "object.container.album.musicAlbum"
        const val CLASS_MUSIC_GENRE = "object.container.genre.musicGenre"
        const val CLASS_MUSIC_TRACK = "object.item.audioItem.musicTrack"

        private val QUOTED_TERM_REGEX = Regex("\"([^\"]+)\"")
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        private val SHA1_LOCAL = object : ThreadLocal<MessageDigest>() {
            override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-1")
        }

        fun trackObjectId(trackId: Long): String = "track_$trackId"

        private fun stableHash(value: String): String {
            val md = checkNotNull(SHA1_LOCAL.get()) { "SHA-1 digest unavailable" }
            md.reset()
            val bytes = md.digest(value.toByteArray(Charsets.UTF_8))
            val out = CharArray(12)
            for (i in 0 until 6) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }
    }
}
