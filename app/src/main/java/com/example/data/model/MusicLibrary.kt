package com.example.data.model

import java.security.MessageDigest
import java.text.Collator
import java.util.Locale

class MusicLibrary(val tracks: List<AudioTrack>) {

    private val tracksById: Map<Long, AudioTrack> = tracks.associateBy { it.id }

    private val containersById: MutableMap<String, MediaNode.Container> = mutableMapOf()
    private val containerChildrenById: MutableMap<String, List<MediaNode.Container>> = mutableMapOf()
    private val trackChildrenByContainerId: MutableMap<String, List<AudioTrack>> = mutableMapOf()
    private val trackNodesByObjectId: MutableMap<String, MediaNode.TrackItem> = mutableMapOf()
    private val allSearchableContainers: List<MediaNode.Container>

    val artistCount: Int
    val albumCount: Int
    val genreCount: Int

    init {
        val collator = Collator.getInstance(Locale.getDefault()).apply {
            strength = Collator.PRIMARY
        }
        val textComparator = Comparator<String> { a, b -> collator.compare(a, b) }

        val byArtist = tracks
            .groupBy { it.artist.ifBlank { "Artista desconocido" }.lowercase(Locale.ROOT) }
            .entries
            .map { (key, group) -> Triple(key, group.first().artist.ifBlank { "Artista desconocido" }, group) }
            .sortedWith(compareBy(textComparator) { it.second })
        val byAlbum = tracks
            .groupBy { it.albumId to it.album.ifBlank { "Álbum desconocido" }.lowercase(Locale.ROOT) }
            .entries
            .map { (key, group) ->
                Triple(key.first to key.second, group.first().album.ifBlank { "Álbum desconocido" }, group)
            }
            .sortedWith(compareBy(textComparator) { it.second })
        val byGenre = tracks
            .groupBy { it.genre.ifBlank { "Música" }.lowercase(Locale.ROOT) }
            .entries
            .map { (key, group) -> Triple(key, group.first().genre.ifBlank { "Música" }, group) }
            .sortedWith(compareBy(textComparator) { it.second })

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
        containerChildrenById[ID_ROOT] = rootChildren
        rootChildren.forEach { containersById[it.id] = it }

        // All Tracks: store canonical TrackItem map once for BrowseMetadata; other containers store AudioTrack lists
        val sortedAllTracks = tracks.sortedWith(compareBy(textComparator) { it.title })
        for (track in sortedAllTracks) {
            val id = trackObjectId(track.id)
            trackNodesByObjectId[id] = MediaNode.TrackItem(
                id = id,
                parentId = ID_ALL_TRACKS,
                track = track
            )
        }
        trackChildrenByContainerId[ID_ALL_TRACKS] = sortedAllTracks

        val trackComparator = compareBy<AudioTrack> {
            if (it.discNumber > 0) it.discNumber else Int.MAX_VALUE
        }.thenBy {
            if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE
        }.thenBy(textComparator) {
            it.title
        }

        // Artists
        val artistContainers = byArtist.map { (artistKey, artistName, artistTracks) ->
            val containerId = "artist_${stableHash(artistKey)}"
            val sortedTracks = artistTracks.sortedWith(
                compareBy<AudioTrack, String>(textComparator) { it.album }
                    .then(trackComparator)
            )
            val container = MediaNode.Container(
                id = containerId,
                parentId = ID_ARTISTS,
                title = artistName,
                upnpClass = CLASS_MUSIC_ARTIST,
                childCount = sortedTracks.size,
                artist = artistName,
                albumArtAlbumId = sortedTracks.firstOrNull { it.albumId > 0L }?.albumId
            )
            containersById[containerId] = container
            trackChildrenByContainerId[containerId] = sortedTracks
            container
        }
        containerChildrenById[ID_ARTISTS] = artistContainers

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
            trackChildrenByContainerId[containerId] = sortedTracks
            container
        }
        containerChildrenById[ID_ALBUMS] = albumContainers

        // Genres
        val genreContainers = byGenre.map { (genreKey, genreName, genreTracks) ->
            val containerId = "genre_${stableHash(genreKey)}"
            val sortedTracks = genreTracks.sortedWith(compareBy(textComparator) { it.title })
            val container = MediaNode.Container(
                id = containerId,
                parentId = ID_GENRES,
                title = genreName,
                upnpClass = CLASS_MUSIC_GENRE,
                childCount = sortedTracks.size
            )
            containersById[containerId] = container
            trackChildrenByContainerId[containerId] = sortedTracks
            container
        }
        containerChildrenById[ID_GENRES] = genreContainers

        allSearchableContainers = buildList(rootChildren.size + artistContainers.size + albumContainers.size + genreContainers.size) {
            addAll(rootChildren)
            addAll(artistContainers)
            addAll(albumContainers)
            addAll(genreContainers)
        }
    }

    fun getTrackById(id: Long): AudioTrack? = tracksById[id]

    fun getNode(objectId: String): MediaNode? {
        return containersById[objectId] ?: trackNodesByObjectId[objectId]
    }

    fun hasContainer(objectId: String): Boolean = containersById.containsKey(objectId)

    fun getChildren(objectId: String, startingIndex: Int, requestedCount: Int): BrowsePage {
        containerChildrenById[objectId]?.let { containers ->
            return paginate(containers, startingIndex, requestedCount)
        }
        val tracksInContainer = trackChildrenByContainerId[objectId].orEmpty()
        return paginateTracks(tracksInContainer, objectId, startingIndex, requestedCount)
    }

    fun search(
        containerId: String,
        searchCriteria: String,
        startingIndex: Int,
        requestedCount: Int
    ): BrowsePage = searchOrNull(containerId, searchCriteria, startingIndex, requestedCount)
        ?: BrowsePage(emptyList(), 0)

    fun searchOrNull(
        containerId: String,
        searchCriteria: String,
        startingIndex: Int,
        requestedCount: Int
    ): BrowsePage? {
        val trimmed = searchCriteria.trim()
        if (trimmed.isEmpty() || trimmed == "*") {
            return if (containerId == ID_ROOT || containerId == ID_ALL_TRACKS) {
                paginateTracks(trackChildrenByContainerId[ID_ALL_TRACKS].orEmpty(), ID_ALL_TRACKS, startingIndex, requestedCount)
            } else {
                getChildren(containerId, startingIndex, requestedCount)
            }
        }

        val expr = SearchCriteriaParser(trimmed).parse() ?: return null

        val containerPool = containerChildrenById[containerId]
        if (containerId == ID_ROOT) {
            val includeContainers = exprTargetsContainerClass(expr)
            val matchingTracks = trackChildrenByContainerId[ID_ALL_TRACKS].orEmpty()
                .filter { track -> matchesTrackExpr(track, expr) }
            if (!includeContainers) {
                return paginateTracks(matchingTracks, ID_ALL_TRACKS, startingIndex, requestedCount)
            }
            val matchingContainers = allSearchableContainers.filter { matchesExpr(it, expr) }
            val total = matchingContainers.size + matchingTracks.size
            val start = startingIndex.coerceAtLeast(0).coerceAtMost(total)
            val count = if (requestedCount <= 0) total - start else requestedCount.coerceAtMost(total - start)
            val nodes = ArrayList<MediaNode>(count)
            for (idx in start until (start + count)) {
                if (idx < matchingContainers.size) {
                    nodes.add(matchingContainers[idx])
                } else {
                    val track = matchingTracks[idx - matchingContainers.size]
                    nodes.add(buildTrackItem(track, ID_ALL_TRACKS))
                }
            }
            return BrowsePage(nodes = nodes, totalMatches = total)
        }

        if (containerPool != null) {
            val filtered = containerPool.filter { matchesExpr(it, expr) }
            return paginate(filtered, startingIndex, requestedCount)
        }

        val filteredTracks = trackChildrenByContainerId[containerId].orEmpty()
            .filter { track -> matchesTrackExpr(track, expr) }
        return paginateTracks(filteredTracks, containerId, startingIndex, requestedCount)
    }

    private fun exprTargetsContainerClass(expr: SearchExpr): Boolean {
        return when (expr) {
            is SearchExpr.And -> exprTargetsContainerClass(expr.left) || exprTargetsContainerClass(expr.right)
            is SearchExpr.Or -> exprTargetsContainerClass(expr.left) || exprTargetsContainerClass(expr.right)
            is SearchExpr.Clause -> expr.field == "upnp:class" &&
                expr.value.contains("object.container", ignoreCase = true)
        }
    }

    private fun buildTrackItem(track: AudioTrack, parentId: String): MediaNode.TrackItem {
        return if (parentId == ID_ALL_TRACKS) {
            trackNodesByObjectId[trackObjectId(track.id)]
                ?: MediaNode.TrackItem(id = trackObjectId(track.id), parentId = parentId, track = track)
        } else {
            MediaNode.TrackItem(id = trackObjectId(track.id), parentId = parentId, track = track)
        }
    }

    private sealed interface SearchExpr {
        data class Clause(val field: String, val operator: String, val value: String) : SearchExpr
        data class And(val left: SearchExpr, val right: SearchExpr) : SearchExpr
        data class Or(val left: SearchExpr, val right: SearchExpr) : SearchExpr
    }

    private class SearchCriteriaParser(private val input: String) {
        private var pos = 0
        private var clauseCount = 0

        fun parse(): SearchExpr? {
            skipWhitespace()
            if (pos >= input.length) return null
            val expr = parseOr(depth = 0) ?: return null
            skipWhitespace()
            return if (pos == input.length) expr else null
        }

        private fun parseOr(depth: Int): SearchExpr? {
            if (depth > MAX_SEARCH_DEPTH) return null
            var left = parseAnd(depth) ?: return null
            while (consumeKeyword("or")) {
                val right = parseAnd(depth) ?: return null
                left = SearchExpr.Or(left, right)
            }
            return left
        }

        private fun parseAnd(depth: Int): SearchExpr? {
            if (depth > MAX_SEARCH_DEPTH) return null
            var left = parsePrimary(depth) ?: return null
            while (consumeKeyword("and")) {
                val right = parsePrimary(depth) ?: return null
                left = SearchExpr.And(left, right)
            }
            return left
        }

        private fun parsePrimary(depth: Int): SearchExpr? {
            if (depth > MAX_SEARCH_DEPTH) return null
            skipWhitespace()
            if (pos >= input.length) return null
            if (input[pos] == '(') {
                pos++
                val inner = parseOr(depth + 1) ?: return null
                skipWhitespace()
                if (pos >= input.length || input[pos] != ')') return null
                pos++
                return inner
            }
            if (input[pos] == '"') {
                if (++clauseCount > MAX_SEARCH_CLAUSES) return null
                val quoted = readQuotedString() ?: return null
                return SearchExpr.Clause("*", "contains", quoted)
            }
            if (++clauseCount > MAX_SEARCH_CLAUSES) return null
            val field = readToken() ?: return null
            val op = readOperator()?.lowercase(Locale.ROOT) ?: return null
            if (op !in SUPPORTED_OPERATORS) return null
            skipWhitespace()
            val value = if (op == "exists") {
                val boolToken = readToken()?.lowercase(Locale.ROOT) ?: return null
                if (boolToken != "true" && boolToken != "false") return null
                boolToken
            } else {
                readQuotedString() ?: return null
            }
            return SearchExpr.Clause(field.lowercase(Locale.ROOT), op, value)
        }

        private fun consumeKeyword(keyword: String): Boolean {
            skipWhitespace()
            val kwLen = keyword.length
            if (pos + kwLen > input.length) return false
            if (!input.regionMatches(pos, keyword, 0, kwLen, ignoreCase = true)) return false
            val end = pos + kwLen
            val boundary = end == input.length || input[end].isWhitespace() || input[end] == '(' || input[end] == ')'
            if (!boundary) return false
            pos = end
            return true
        }

        private fun readOperator(): String? {
            skipWhitespace()
            if (pos >= input.length) return null
            if (input[pos] == '=') {
                pos++
                return "="
            }
            if (input[pos] == '!' && pos + 1 < input.length && input[pos + 1] == '=') {
                pos += 2
                return "!="
            }
            return readToken()
        }

        private fun readToken(): String? {
            skipWhitespace()
            val start = pos
            while (pos < input.length) {
                val ch = input[pos]
                if (ch.isWhitespace() || ch == '(' || ch == ')' || ch == '"' || ch == '=' ||
                    (ch == '!' && pos + 1 < input.length && input[pos + 1] == '=')
                ) break
                pos++
            }
            return if (pos > start) input.substring(start, pos) else null
        }

        private fun readQuotedString(): String? {
            skipWhitespace()
            if (pos >= input.length || input[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                if (ch == '\\') {
                    if (pos >= input.length) return null
                    sb.append(input[pos++])
                } else if (ch == '"') {
                    return sb.toString()
                } else {
                    sb.append(ch)
                }
            }
            return null
        }

        private fun skipWhitespace() {
            while (pos < input.length && input[pos].isWhitespace()) {
                pos++
            }
        }
    }

    private fun matchesExpr(node: MediaNode, expr: SearchExpr): Boolean {
        return when (expr) {
            is SearchExpr.And -> matchesExpr(node, expr.left) && matchesExpr(node, expr.right)
            is SearchExpr.Or -> matchesExpr(node, expr.left) || matchesExpr(node, expr.right)
            is SearchExpr.Clause -> matchesClause(node, expr)
        }
    }

    private fun matchesTrackExpr(track: AudioTrack, expr: SearchExpr): Boolean {
        return when (expr) {
            is SearchExpr.And -> matchesTrackExpr(track, expr.left) && matchesTrackExpr(track, expr.right)
            is SearchExpr.Or -> matchesTrackExpr(track, expr.left) || matchesTrackExpr(track, expr.right)
            is SearchExpr.Clause -> matchesTrackClause(track, expr)
        }
    }

    private fun matchesClause(node: MediaNode, clause: SearchExpr.Clause): Boolean {
        return when (node) {
            is MediaNode.TrackItem -> matchesTrackClause(node.track, clause)
            is MediaNode.Container -> matchesContainerClause(node, clause)
        }
    }

    private fun matchesTrackClause(track: AudioTrack, clause: SearchExpr.Clause): Boolean {
        val value = clause.value
        if (clause.operator == "exists") {
            val expectPresent = value == "true"
            val isPresent = when (clause.field) {
                "dc:title" -> track.title.isNotBlank()
                "upnp:artist", "dc:creator" -> track.hasArtistMetadata && track.artist.isNotBlank()
                "upnp:album" -> track.hasAlbumMetadata && track.album.isNotBlank()
                "upnp:genre" -> track.hasGenreMetadata && track.genre.isNotBlank()
                "upnp:class" -> true
                else -> false
            }
            return isPresent == expectPresent
        }
        if (clause.field == "upnp:class") {
            return compareUpnpClass(CLASS_MUSIC_TRACK, clause.operator, value)
        }
        return when (clause.field) {
            "dc:title" -> compareField(track.title, clause.operator, value)
            "upnp:artist", "dc:creator" -> compareField(track.artist, clause.operator, value)
            "upnp:album" -> compareField(track.album, clause.operator, value)
            "upnp:genre" -> compareField(track.genre, clause.operator, value)
            else -> {
                val isNegative = clause.operator == "doesnotcontain" || clause.operator == "!="
                if (isNegative) {
                    compareField(track.title, clause.operator, value) &&
                        compareField(track.artist, clause.operator, value) &&
                        compareField(track.album, clause.operator, value) &&
                        compareField(track.genre, clause.operator, value)
                } else {
                    compareField(track.title, clause.operator, value) ||
                        compareField(track.artist, clause.operator, value) ||
                        compareField(track.album, clause.operator, value) ||
                        compareField(track.genre, clause.operator, value)
                }
            }
        }
    }

    private fun matchesContainerClause(node: MediaNode.Container, clause: SearchExpr.Clause): Boolean {
        val value = clause.value
        if (clause.operator == "exists") {
            val expectPresent = value == "true"
            val isPresent = when (clause.field) {
                "dc:title" -> node.title.isNotBlank()
                "upnp:artist", "dc:creator" -> !node.artist.isNullOrBlank()
                "upnp:class" -> node.upnpClass.isNotBlank()
                else -> false
            }
            return isPresent == expectPresent
        }
        if (clause.field == "upnp:class") {
            return compareUpnpClass(node.upnpClass, clause.operator, value)
        }
        return when (clause.field) {
            "dc:title" -> compareField(node.title, clause.operator, value)
            "upnp:artist", "dc:creator" -> node.artist?.let { compareField(it, clause.operator, value) }
                ?: (clause.operator == "doesnotcontain" || clause.operator == "!=")
            else -> {
                val isNegative = clause.operator == "doesnotcontain" || clause.operator == "!="
                val titleMatch = compareField(node.title, clause.operator, value)
                val artistMatch = node.artist?.let { compareField(it, clause.operator, value) } ?: isNegative
                if (isNegative) titleMatch && artistMatch else titleMatch || artistMatch
            }
        }
    }

    private fun compareUpnpClass(nodeClass: String, operator: String, value: String): Boolean {
        return when (operator) {
            "derivedfrom" -> nodeClass.equals(value, ignoreCase = true) ||
                nodeClass.startsWith("$value.", ignoreCase = true)
            "=" -> nodeClass.equals(value, ignoreCase = true)
            "!=" -> !nodeClass.equals(value, ignoreCase = true)
            "doesnotcontain" -> !nodeClass.contains(value, ignoreCase = true)
            else -> nodeClass.contains(value, ignoreCase = true)
        }
    }

    private fun compareField(candidate: String, operator: String, value: String): Boolean {
        return when (operator) {
            "=" -> candidate.equals(value, ignoreCase = true)
            "!=" -> !candidate.equals(value, ignoreCase = true)
            "doesnotcontain" -> !candidate.contains(value, ignoreCase = true)
            "derivedfrom" -> false
            else -> candidate.contains(value, ignoreCase = true)
        }
    }

    private fun paginate(items: List<MediaNode>, startingIndex: Int, requestedCount: Int): BrowsePage {
        val total = items.size
        val start = startingIndex.coerceAtLeast(0).coerceAtMost(total)
        val count = if (requestedCount <= 0) total - start else requestedCount.coerceAtMost(total - start)
        val slice = if (start < total && count > 0) items.subList(start, start + count) else emptyList()
        return BrowsePage(nodes = slice, totalMatches = total)
    }

    private fun paginateTracks(
        tracks: List<AudioTrack>,
        parentId: String,
        startingIndex: Int,
        requestedCount: Int
    ): BrowsePage {
        val total = tracks.size
        val start = startingIndex.coerceAtLeast(0).coerceAtMost(total)
        val count = if (requestedCount <= 0) total - start else requestedCount.coerceAtMost(total - start)
        if (start >= total || count <= 0) {
            return BrowsePage(nodes = emptyList(), totalMatches = total)
        }
        val slice = ArrayList<MediaNode.TrackItem>(count)
        for (i in start until (start + count)) {
            slice.add(buildTrackItem(tracks[i], parentId))
        }
        return BrowsePage(nodes = slice, totalMatches = total)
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

        private const val MAX_SEARCH_DEPTH = 32
        private const val MAX_SEARCH_CLAUSES = 64
        private val SUPPORTED_OPERATORS = setOf("contains", "doesnotcontain", "=", "!=", "derivedfrom", "exists")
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
