package com.example.data.model

import java.security.MessageDigest

class MusicLibrary(val tracks: List<AudioTrack>) {

    private val tracksById: Map<Long, AudioTrack> = tracks.associateBy { it.id }

    private val containersById: MutableMap<String, MediaNode.Container> = mutableMapOf()
    private val childrenByContainerId: MutableMap<String, List<MediaNode>> = mutableMapOf()
    private val trackNodesByObjectId: MutableMap<String, MediaNode.TrackItem> = mutableMapOf()

    val artistCount: Int
    val albumCount: Int
    val genreCount: Int

    init {
        val byArtist = tracks.groupBy { it.artist.ifBlank { "Artista desconocido" } }
            .toSortedMap(String.CASE_INSENSITIVE_ORDER)
        val byAlbum = tracks.groupBy { it.albumId to it.album.ifBlank { "Álbum desconocido" } }
            .entries
            .sortedBy { it.key.second.lowercase() }
        val byGenre = tracks.groupBy { it.genre.ifBlank { "Música" } }
            .toSortedMap(String.CASE_INSENSITIVE_ORDER)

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
            .sortedBy { it.title.lowercase() }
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

        // Artists
        val artistContainers = byArtist.map { (artistName, artistTracks) ->
            val containerId = "artist_${stableHash(artistName)}"
            val sortedTracks = artistTracks.sortedWith(
                compareBy<AudioTrack>({ it.album.lowercase() }, { it.trackNumber }, { it.title.lowercase() })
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
        val albumContainers = byAlbum.map { (key, albumTracks) ->
            val (albumId, albumName) = key
            val containerId = "album_${albumId}_${stableHash(albumName)}"
            val sortedTracks = albumTracks.sortedWith(
                compareBy<AudioTrack>({ it.trackNumber }, { it.title.lowercase() })
            )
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
        val genreContainers = byGenre.map { (genreName, genreTracks) ->
            val containerId = "genre_${stableHash(genreName)}"
            val sortedTracks = genreTracks.sortedBy { it.title.lowercase() }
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

        val query = extractSearchTerm(searchCriteria)
        val filtered = if (query.isBlank() || searchCriteria.trim() == "*") {
            pool
        } else {
            pool.filter { node ->
                when (node) {
                    is MediaNode.TrackItem -> {
                        node.track.title.contains(query, ignoreCase = true) ||
                            node.track.artist.contains(query, ignoreCase = true) ||
                            node.track.album.contains(query, ignoreCase = true)
                    }
                    is MediaNode.Container -> node.title.contains(query, ignoreCase = true)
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

    private fun extractSearchTerm(criteria: String): String {
        val quotedRegex = Regex("\"([^\"]+)\"")
        val matches = quotedRegex.findAll(criteria).map { it.groupValues[1] }.toList()
        // Ignore pure class filters like upnp:class derivedfrom "object.item.audioItem"
        val nonClassTerm = matches.firstOrNull { !it.startsWith("object.") }
        return nonClassTerm ?: ""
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

        fun trackObjectId(trackId: Long): String = "track_$trackId"

        private fun stableHash(value: String): String {
            val bytes = MessageDigest.getInstance("SHA-1").digest(value.toByteArray(Charsets.UTF_8))
            return bytes.take(6).joinToString("") { "%02x".format(it) }
        }
    }
}
