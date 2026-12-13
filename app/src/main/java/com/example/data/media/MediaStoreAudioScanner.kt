package com.example.data.media

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.example.data.model.AudioTrack
import com.example.data.model.MusicLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MediaStoreAudioScanner(private val context: Context) {

    suspend fun scanMusicLibrary(): MusicLibrary = withContext(Dispatchers.IO) {
        val tracks = mutableListOf<AudioTrack>()
        val contentUri = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI

        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.TITLE)
            add(MediaStore.Audio.Media.ARTIST)
            add(MediaStore.Audio.Media.ALBUM)
            add(MediaStore.Audio.Media.ALBUM_ID)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.SIZE)
            add(MediaStore.Audio.Media.MIME_TYPE)
            add(MediaStore.Audio.Media.TRACK)
            add(MediaStore.Audio.Media.DISPLAY_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.Audio.Media.GENRE)
            }
        }.toTypedArray()

        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0 AND ${MediaStore.Audio.Media.DURATION} > 0"
        val sortOrder = "${MediaStore.Audio.Media.TITLE} ASC"

        try {
            context.contentResolver.query(
                contentUri,
                projection,
                selection,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val durationCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                val displayNameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val genreCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.GENRE)
                } else {
                    -1
                }

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val displayName = cursor.getString(displayNameCol).orEmpty()
                    val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() }
                        ?: displayName.substringBeforeLast('.').ifBlank { "Pista $id" }
                    val rawArtist = cursor.getString(artistCol).orEmpty()
                    val artist = if (rawArtist.isBlank() || rawArtist == "<unknown>") {
                        "Artista desconocido"
                    } else {
                        rawArtist
                    }
                    val rawAlbum = cursor.getString(albumCol).orEmpty()
                    val album = if (rawAlbum.isBlank() || rawAlbum == "<unknown>") {
                        "Álbum desconocido"
                    } else {
                        rawAlbum
                    }
                    val albumId = cursor.getLong(albumIdCol)
                    val durationMs = cursor.getLong(durationCol).coerceAtLeast(0L)
                    val sizeBytes = cursor.getLong(sizeCol).coerceAtLeast(0L)
                    val mimeType = normalizeAudioMime(
                        cursor.getString(mimeCol),
                        displayName
                    )
                    val ext = resolveExtension(mimeType, displayName)
                    val rawTrackNum = cursor.getInt(trackCol)
                    val trackNum = if (rawTrackNum > 1000) rawTrackNum % 1000 else rawTrackNum
                    val genre = if (genreCol >= 0) {
                        cursor.getString(genreCol)?.takeIf { it.isNotBlank() } ?: "Música"
                    } else {
                        "Música"
                    }

                    val itemUri = ContentUris.withAppendedId(contentUri, id).toString()
                    tracks.add(
                        AudioTrack(
                            id = id,
                            title = title,
                            artist = artist,
                            album = album,
                            albumId = albumId,
                            genre = genre,
                            durationMs = durationMs,
                            sizeBytes = sizeBytes,
                            mimeType = mimeType,
                            fileExtension = ext,
                            trackNumber = trackNum.coerceAtLeast(0),
                            contentUriString = itemUri
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
            return@withContext MusicLibrary(emptyList())
        }

        MusicLibrary(tracks)
    }

    private fun normalizeAudioMime(rawMime: String?, displayName: String): String {
        val ext = displayName.substringAfterLast('.', "").lowercase()
        if (ext == "m4a") {
            return "audio/mp4"
        }
        if (!rawMime.isNullOrBlank() && rawMime.startsWith("audio/")) {
            return when (rawMime.lowercase()) {
                "audio/x-wav" -> "audio/wav"
                "audio/x-flac" -> "audio/flac"
                "audio/mp3" -> "audio/mpeg"
                "audio/m4a", "audio/x-m4a", "audio/mp4a-latm" -> "audio/mp4"
                else -> rawMime.lowercase()
            }
        }
        val mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        return when (mapped?.lowercase()) {
            "audio/m4a", "audio/x-m4a", "audio/mp4a-latm" -> "audio/mp4"
            null -> "audio/mpeg"
            else -> mapped.lowercase()
        }
    }

    private fun resolveExtension(mimeType: String, displayName: String): String {
        val fromName = displayName.substringAfterLast('.', "").lowercase()
        if (fromName.isNotBlank() && fromName.length <= 5) return fromName
        return when (mimeType) {
            "audio/mpeg" -> "mp3"
            "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/mp4a-latm" -> "m4a"
            "audio/flac" -> "flac"
            "audio/ogg" -> "ogg"
            "audio/wav" -> "wav"
            "audio/aac" -> "aac"
            else -> "mp3"
        }
    }
}
