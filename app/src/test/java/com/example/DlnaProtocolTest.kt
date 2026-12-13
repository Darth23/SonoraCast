package com.example

import com.example.data.model.AudioTrack
import com.example.data.model.MusicLibrary
import com.example.dlna.connection.ConnectionManagerHandler
import com.example.dlna.content.ContentDirectoryHandler
import com.example.dlna.content.DidlLiteBuilder
import com.example.dlna.http.DlnaHttpServer
import com.example.dlna.xml.SoapParser
import com.example.dlna.xml.UpnpDescriptors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DlnaProtocolTest {

    private fun sampleLibrary(): MusicLibrary {
        val tracks = listOf(
            AudioTrack(
                id = 101L,
                title = "Bohemian Rhapsody & Live",
                artist = "Queen",
                album = "A Night at the Opera",
                albumId = 55L,
                genre = "Rock",
                durationMs = 354_000L,
                sizeBytes = 8_500_000L,
                mimeType = "audio/mpeg",
                fileExtension = "mp3",
                trackNumber = 11,
                contentUriString = "content://media/external/audio/media/101"
            ),
            AudioTrack(
                id = 102L,
                title = "Time",
                artist = "Pink Floyd",
                album = "The Dark Side of the Moon",
                albumId = 56L,
                genre = "Progressive Rock",
                durationMs = 413_000L,
                sizeBytes = 24_000_000L,
                mimeType = "audio/flac",
                fileExtension = "flac",
                trackNumber = 4,
                contentUriString = "content://media/external/audio/media/102"
            )
        )
        return MusicLibrary(tracks)
    }

    @Test
    fun deviceDescriptionXmlContainsMediaServerAndServices() {
        val xml = UpnpDescriptors.buildDeviceDescription(
            udn = "12345678-1234-1234-1234-1234567890ab",
            friendlyName = "SonoraCast & Estudio",
            baseUrl = "http://192.168.1.50:8200"
        )
        assertTrue(xml.contains("<deviceType>urn:schemas-upnp-org:device:MediaServer:1</deviceType>"))
        assertTrue(xml.contains("SonoraCast &amp; Estudio"))
        assertTrue(xml.contains("urn:schemas-upnp-org:service:ContentDirectory:1"))
        assertTrue(xml.contains("urn:schemas-upnp-org:service:ConnectionManager:1"))
        assertTrue(xml.contains("<UDN>uuid:12345678-1234-1234-1234-1234567890ab</UDN>"))
    }

    @Test
    fun soapBrowseRootAndAllTracksReturnsEscapedDidlLite() {
        val library = sampleLibrary()
        val handler = ContentDirectoryHandler(
            libraryProvider = { library },
            systemUpdateIdProvider = { 3 },
            onLog = { _, _ -> }
        )

        val browseRootXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
                  <ObjectID>0</ObjectID>
                  <BrowseFlag>BrowseDirectChildren</BrowseFlag>
                  <Filter>*</Filter>
                  <StartingIndex>0</StartingIndex>
                  <RequestedCount>10</RequestedCount>
                  <SortCriteria></SortCriteria>
                </u:Browse>
              </s:Body>
            </s:Envelope>
        """.trimIndent()

        val rootReq = SoapParser.parse("\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"", browseRootXml)
        assertEquals("Browse", rootReq.actionName)

        val rootRes = handler.handle(rootReq, "http://192.168.1.50:8200")
        assertTrue(rootRes.isSuccess)
        assertTrue(rootRes.xmlBody.contains("<NumberReturned>4</NumberReturned>"))
        assertTrue(rootRes.xmlBody.contains("<TotalMatches>4</TotalMatches>"))

        val browseTracksReq = SoapParser.parse(
            "\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"",
            browseRootXml.replace("<ObjectID>0</ObjectID>", "<ObjectID>all_tracks</ObjectID>")
        )
        val tracksRes = handler.handle(browseTracksReq, "http://192.168.1.50:8200")
        assertTrue(tracksRes.isSuccess)
        assertTrue(tracksRes.xmlBody.contains("http://192.168.1.50:8200/media/101.mp3"))
        assertTrue(tracksRes.xmlBody.contains("Bohemian Rhapsody &amp;amp; Live"))
        assertTrue(tracksRes.xmlBody.contains("<NumberReturned>2</NumberReturned>"))
    }

    @Test
    fun didlLiteFormatsTrackDurationAndProtocolInfo() {
        assertEquals("0:05:54", DidlLiteBuilder.formatDuration(354_000L))
        assertEquals("1:01:05", DidlLiteBuilder.formatDuration(3_665_000L))
        val page = sampleLibrary().getChildren(MusicLibrary.ID_ALL_TRACKS, 0, 10)
        val didl = DidlLiteBuilder.buildDidlLite(page.nodes, "http://192.168.1.50:8200")
        assertTrue(didl.contains("duration=\"0:05:54\""))
        assertTrue(didl.contains("http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;"))
        assertTrue(didl.contains("http-get:*:audio/flac:"))
    }

    @Test
    fun connectionManagerReturnsGetProtocolInfo() {
        val handler = ConnectionManagerHandler(onLog = { _, _ -> })
        val req = SoapParser.parse(
            "\"urn:schemas-upnp-org:service:ConnectionManager:1#GetProtocolInfo\"",
            ""
        )
        val res = handler.handle(req)
        assertTrue(res.isSuccess)
        assertTrue(res.xmlBody.contains("http-get:*:audio/mpeg:"))
        assertTrue(res.xmlBody.contains("http-get:*:audio/mp4:"))
        assertTrue(res.xmlBody.contains("http-get:*:audio/flac:"))
    }

    @Test
    fun m4aProtocolInfoNormalizesToStandardAudioMp4WithoutRestrictiveProfile() {
        val expected = "http-get:*:audio/mp4:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        assertEquals(expected, DidlLiteBuilder.buildProtocolInfo("audio/mp4"))
        assertEquals(expected, DidlLiteBuilder.buildProtocolInfo("audio/m4a"))
        assertEquals(expected, DidlLiteBuilder.buildProtocolInfo("audio/x-m4a"))
        assertEquals(expected, DidlLiteBuilder.buildProtocolInfo("audio/mp4a-latm"))
    }

    @Test
    fun httpByteRangeParserHandlesStandardAndOpenRanges() {
        assertEquals(0L to 99L, DlnaHttpServer.parseByteRange("bytes=0-99", 1000L))
        assertEquals(500L to 999L, DlnaHttpServer.parseByteRange("bytes=500-", 1000L))
        assertEquals(900L to 999L, DlnaHttpServer.parseByteRange("bytes=-100", 1000L))
        assertNull(DlnaHttpServer.parseByteRange("bytes=1500-2000", 1000L))
    }

    @Test
    fun musicLibrarySupportsArtistAlbumGenreAndSearch() {
        val lib = sampleLibrary()
        assertEquals(2, lib.artistCount)
        assertEquals(2, lib.albumCount)
        assertEquals(2, lib.genreCount)
        val searchResult = lib.search(
            MusicLibrary.ID_ROOT,
            "upnp:class derivedfrom \"object.item.audioItem\" and dc:title contains \"Bohemian\"",
            0,
            10
        )
        assertEquals(1, searchResult.totalMatches)
        assertEquals("Bohemian Rhapsody & Live", searchResult.nodes.first().title)
    }
}
