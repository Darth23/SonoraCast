package com.example.data.media

import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.example.data.model.AudioTrack
import com.example.data.model.MusicLibrary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.util.Locale

class MediaStoreAudioScanner(private val context: Context) {

    suspend fun scanMusicLibrary(): MusicLibrary = scanMusicLibraryOrNull() ?: MusicLibrary(emptyList())

    suspend fun scanMusicLibraryOrNull(): MusicLibrary? = withContext(Dispatchers.IO) {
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

        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.TITLE} ASC"

        try {
            val cursor = context.contentResolver.query(
                contentUri,
                projection,
                selection,
                null,
                sortOrder
            ) ?: return@withContext null

            cursor.use {
                val idCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val albumIdCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val durationCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val sizeCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val mimeCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val trackCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                val displayNameCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val genreCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    it.getColumnIndex(MediaStore.Audio.Media.GENRE)
                } else {
                    -1
                }

                while (it.moveToNext()) {
                    currentCoroutineContext().ensureActive()
                    val id = it.getLong(idCol)
                    val displayName = it.getString(displayNameCol).orEmpty()
                    val title = it.getString(titleCol)?.takeIf { s -> s.isNotBlank() }
                        ?: displayName.substringBeforeLast('.').ifBlank { "Pista $id" }
                    val rawArtist = it.getString(artistCol).orEmpty()
                    val artist = if (rawArtist.isBlank() || rawArtist == "<unknown>") {
                        "Artista desconocido"
                    } else {
                        rawArtist
                    }
                    val rawAlbum = it.getString(albumCol).orEmpty()
                    val album = if (rawAlbum.isBlank() || rawAlbum == "<unknown>") {
                        "Álbum desconocido"
                    } else {
                        rawAlbum
                    }
                    val albumId = it.getLong(albumIdCol)
                    val durationMs = it.getLong(durationCol).coerceAtLeast(0L)
                    val sizeBytes = it.getLong(sizeCol).coerceAtLeast(0L)
                    val mimeType = normalizeAudioMime(
                        it.getString(mimeCol),
                        displayName
                    )
                    val ext = resolveExtension(mimeType, displayName)
                    val rawTrackNum = it.getInt(trackCol)
                    val discNumber = if (rawTrackNum >= 1000) rawTrackNum / 1000 else 0
                    val trackNum = if (rawTrackNum >= 1000) rawTrackNum % 1000 else rawTrackNum
                    val genre = if (genreCol >= 0) {
                        it.getString(genreCol)?.takeIf { s -> s.isNotBlank() } ?: "Música"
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
                            contentUriString = itemUri,
                            discNumber = discNumber.coerceAtLeast(0)
                        )
                    )
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return@withContext null
        }

        MusicLibrary(tracks)
    }

    private fun normalizeAudioMime(rawMime: String?, displayName: String): String {
        val ext = if (displayName.contains('.')) {
            displayName.substringAfterLast('.').lowercase(Locale.ROOT)
        } else {
            ""
        }
        if (ext == "m4a" || ext == "m4b" || ext == "m4p") {
            return "audio/mp4"
        }
        if (!rawMime.isNullOrBlank()) {
            val lowerRaw = rawMime.lowercase(Locale.ROOT)
            if (lowerRaw.startsWith("audio/")) {
                return when (lowerRaw) {
                    "audio/x-wav" -> "audio/wav"
                    "audio/x-flac" -> "audio/flac"
                    "audio/mp3" -> "audio/mpeg"
                    "audio/m4a", "audio/x-m4a", "audio/mp4a-latm" -> "audio/mp4"
                    else -> lowerRaw
                }
            }
            when (lowerRaw) {
                "application/ogg" -> return "audio/ogg"
                "video/mp4" -> return "audio/mp4"
            }
        }
        val mapped = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.lowercase(Locale.ROOT)
        return when {
            mapped == "audio/m4a" || mapped == "audio/x-m4a" || mapped == "audio/mp4a-latm" || mapped == "video/mp4" -> "audio/mp4"
            mapped == "application/ogg" -> "audio/ogg"
            mapped != null && mapped.startsWith("audio/") -> mapped
            else -> when (ext) {
                "mp3" -> "audio/mpeg"
                "flac" -> "audio/flac"
                "ogg", "opus" -> "audio/ogg"
                "wav" -> "audio/wav"
                "aac" -> "audio/aac"
                "mp4" -> "audio/mp4"
                else -> "audio/mpeg"
            }
        }
    }

    private fun resolveExtension(mimeType: String, displayName: String): String {
        if (displayName.contains('.')) {
            val fromName = displayName.substringAfterLast('.').lowercase(Locale.ROOT)
            if (fromName.isNotBlank() && fromName.length <= 5) return fromName
        }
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
