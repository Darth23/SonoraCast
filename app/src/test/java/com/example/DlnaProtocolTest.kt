package com.example

import com.example.data.model.AudioTrack
import com.example.data.model.MusicLibrary
import com.example.dlna.connection.ConnectionManagerHandler
import com.example.dlna.content.ContentDirectoryHandler
import com.example.dlna.content.DidlLiteBuilder
import com.example.dlna.http.DlnaHttpServer
import com.example.dlna.ssdp.SsdpServer
import com.example.dlna.xml.SoapParser
import com.example.dlna.xml.UpnpDescriptors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.SAXException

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
    fun didlLiteFormatsTrackDurationAndEscapesBaseUrl() {
        assertEquals("0:00:00", DidlLiteBuilder.formatDuration(-500L))
        assertEquals("0:05:54", DidlLiteBuilder.formatDuration(354_000L))
        assertEquals("1:01:05", DidlLiteBuilder.formatDuration(3_665_000L))
        assertEquals("10:00:00", DidlLiteBuilder.formatDuration(36_000_000L))
        val page = sampleLibrary().getChildren(MusicLibrary.ID_ALL_TRACKS, 0, 10)
        val didl = DidlLiteBuilder.buildDidlLite(page.nodes, "http://192.168.1.50:8200/<bad>&x")
        assertTrue(didl.contains("duration=\"0:05:54\""))
        assertTrue(didl.contains("http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;"))
        assertTrue(didl.contains("http-get:*:audio/flac:"))
        assertTrue(didl.contains("&lt;bad&gt;&amp;x/media/101.mp3"))
        assertFalse(didl.contains("<bad>"))
    }

    @Test
    fun hostHeaderValidationRejectsInjection() {
        assertTrue(DlnaHttpServer.isSafeHostHeader("192.168.1.50:8200"))
        assertTrue(DlnaHttpServer.isSafeHostHeader("my-phone.local:8200"))
        assertTrue(DlnaHttpServer.isSafeHostHeader("[::1]:8200"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("192.168.1.50:8200/<evil>"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("192.168.1.50:8200\" onclick=\"x"))
        assertFalse(DlnaHttpServer.isSafeHostHeader(""))
    }

    @Test(expected = SAXException::class)
    fun soapParserRejectsMalformedXml() {
        SoapParser.parse("\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"", "<s:Envelope><broken")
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

        val genreResult = lib.search(
            MusicLibrary.ID_ROOT,
            "upnp:genre contains \"Progressive\"",
            0,
            10
        )
        assertEquals(1, genreResult.totalMatches)
        assertEquals("Time", genreResult.nodes.first().title)
    }

    @Test
    fun ssdpBuildsValidResponsesWithoutMainThreadDns() {
        val ssdp = SsdpServer(
            deviceUuid = "test-uuid",
            localIp = "192.168.1.50",
            httpPort = 8200,
            networkInterface = null,
            onLog = { _, _ -> }
        )
        val response = ssdp.buildSearchResponse(
            st = UpnpDescriptors.DEVICE_TYPE_MEDIA_SERVER,
            usn = "uuid:test-uuid::${UpnpDescriptors.DEVICE_TYPE_MEDIA_SERVER}"
        )
        assertTrue(response.contains("HTTP/1.1 200 OK"))
        assertTrue(response.contains("LOCATION: http://192.168.1.50:8200/description.xml"))
        assertTrue(response.contains("ST: urn:schemas-upnp-org:device:MediaServer:1"))
        val byebye = ssdp.buildNotifyMessage(
            nt = UpnpDescriptors.DEVICE_TYPE_MEDIA_SERVER,
            usn = "uuid:test-uuid::${UpnpDescriptors.DEVICE_TYPE_MEDIA_SERVER}",
            nts = "ssdp:byebye",
            includeLocation = false
        )
        assertTrue(byebye.contains("NTS: ssdp:byebye"))
        assertFalse(byebye.contains("LOCATION:"))
    }

    @Test
    fun musicLibraryMergesArtistsAndGenresCaseInsensitivelyWithoutDroppingTracks() {
        val lib = MusicLibrary(
            listOf(
                AudioTrack(1L, "Song A", "Queen", "Album 1", 1L, "Rock", 100_000L, 1000L, "audio/mpeg", "mp3", 1, "content://1"),
                AudioTrack(2L, "Song B", "queen", "Album 2", 2L, "rock", 120_000L, 1200L, "audio/mpeg", "mp3", 1, "content://2")
            )
        )
        assertEquals(1, lib.artistCount)
        assertEquals(1, lib.genreCount)
        val artists = lib.getChildren(MusicLibrary.ID_ARTISTS, 0, 10).nodes
        val artistId = artists.first().id
        assertEquals(2, lib.getChildren(artistId, 0, 10).totalMatches)
        val genres = lib.getChildren(MusicLibrary.ID_GENRES, 0, 10).nodes
        val genreId = genres.first().id
        assertEquals(2, lib.getChildren(genreId, 0, 10).totalMatches)
    }

    @Test
    fun hostHeaderValidationRejectsMalformedHostsAndPorts() {
        assertTrue(DlnaHttpServer.isSafeHostHeader("192.168.1.50"))
        assertTrue(DlnaHttpServer.isSafeHostHeader("192.168.1.50:65535"))
        assertTrue(DlnaHttpServer.isSafeHostHeader("[fe80::1]:8200"))
        assertTrue(DlnaHttpServer.isSafeHostHeader("[::1]:8200"))
        assertTrue(DlnaHttpServer.isSafeHostHeader("[::]"))
        assertTrue(DlnaHttpServer.isSafeHostHeader("[2001:0db8:85a3:0000:0000:8a2e:0370:7334]:8200"))
        assertFalse(DlnaHttpServer.isSafeHostHeader(":::"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("[:::]"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("[1::2::3]"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("[2001:db8:1:2:3:4:5:6:7]"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("[fe80::1:]:8200"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("host:notaport"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("192.168.1.50:0"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("192.168.1.50:70000"))
        assertFalse(DlnaHttpServer.isSafeHostHeader("bad..host:8200"))
    }

    @Test
    fun contentDirectoryAndConnectionManagerReturnSpecFaults() {
        val lib = sampleLibrary()
        val cd = ContentDirectoryHandler(libraryProvider = { lib }, onLog = { _, _ -> })

        val caps = cd.handle(SoapParser.parse("\"urn:schemas-upnp-org:service:ContentDirectory:1#GetSearchCapabilities\"", ""), "http://192.168.1.50:8200")
        assertTrue(caps.xmlBody.contains("upnp:genre"))

        val negIndex = cd.handle(
            com.example.dlna.xml.SoapRequest("Browse", mapOf("ObjectID" to "0", "BrowseFlag" to "BrowseDirectChildren", "StartingIndex" to "-1")),
            "http://192.168.1.50:8200"
        )
        assertFalse(negIndex.isSuccess)
        assertTrue(negIndex.xmlBody.contains("<errorCode>402</errorCode>"))

        val browseTrackChildren = cd.handle(
            com.example.dlna.xml.SoapRequest("Browse", mapOf("ObjectID" to "track_101", "BrowseFlag" to "BrowseDirectChildren")),
            "http://192.168.1.50:8200"
        )
        assertFalse(browseTrackChildren.isSuccess)
        assertTrue(browseTrackChildren.xmlBody.contains("<errorCode>701</errorCode>"))

        val badSearchContainer = cd.handle(
            com.example.dlna.xml.SoapRequest("Search", mapOf("ContainerID" to "nonexistent", "SearchCriteria" to "*")),
            "http://192.168.1.50:8200"
        )
        assertFalse(badSearchContainer.isSuccess)
        assertTrue(badSearchContainer.xmlBody.contains("<errorCode>710</errorCode>"))

        val cm = ConnectionManagerHandler(onLog = { _, _ -> })
        val badConn = cm.handle(com.example.dlna.xml.SoapRequest("GetCurrentConnectionInfo", mapOf("ConnectionID" to "99")))
        assertFalse(badConn.isSuccess)
        assertTrue(badConn.xmlBody.contains("<errorCode>706</errorCode>"))
    }

    @Test
    fun protocolInfoUsesOp00WhenLengthUnknownAndMSearchMatchesMethodBoundary() {
        val info = DidlLiteBuilder.buildProtocolInfo("audio/mp4", hasKnownLength = false)
        assertTrue(info.contains("DLNA.ORG_OP=00;"))
        assertTrue(SsdpServer.isMSearchRequest("M-SEARCH * HTTP/1.1\r\n"))
        assertFalse(SsdpServer.isMSearchRequest("M-SEARCHED * HTTP/1.1\r\n"))
        assertFalse(SsdpServer.isMSearchRequest("NOTIFY * HTTP/1.1\r\n"))
    }

    @Test
    fun containerIdsStayStableAcrossCasingAndAlbumsMergeCaseInsensitively() {
        val libA = MusicLibrary(
            listOf(
                AudioTrack(1L, "Alpha", "Queen", "Greatest Hits", 10L, "Rock", 100_000L, 1000L, "audio/mpeg", "mp3", 1, "content://1"),
                AudioTrack(2L, "Beta", "queen", "greatest hits", 10L, "rock", 100_000L, 1000L, "audio/mpeg", "mp3", 2, "content://2")
            )
        )
        val libB = MusicLibrary(
            listOf(
                AudioTrack(1L, "Alpha", "QUEEN", "GREATEST HITS", 10L, "ROCK", 100_000L, 1000L, "audio/mpeg", "mp3", 1, "content://1"),
                AudioTrack(2L, "Beta", "Queen", "Greatest Hits", 10L, "Rock", 100_000L, 1000L, "audio/mpeg", "mp3", 2, "content://2")
            )
        )
        assertEquals(1, libA.albumCount)
        assertEquals(1, libB.albumCount)
        assertEquals(
            libA.getChildren(MusicLibrary.ID_ARTISTS, 0, 10).nodes.first().id,
            libB.getChildren(MusicLibrary.ID_ARTISTS, 0, 10).nodes.first().id
        )
        assertEquals(
            libA.getChildren(MusicLibrary.ID_ALBUMS, 0, 10).nodes.first().id,
            libB.getChildren(MusicLibrary.ID_ALBUMS, 0, 10).nodes.first().id
        )
        assertEquals(
            libA.getChildren(MusicLibrary.ID_GENRES, 0, 10).nodes.first().id,
            libB.getChildren(MusicLibrary.ID_GENRES, 0, 10).nodes.first().id
        )
    }

    @Test
    fun albumTracksSortByDiscThenTrackWithUnknownLast() {
        val lib = MusicLibrary(
            listOf(
                AudioTrack(1L, "Unknown", "Artist", "Double", 20L, "Pop", 100_000L, 1000L, "audio/mpeg", "mp3", 0, "content://1", discNumber = 0),
                AudioTrack(2L, "Disc 2 Track 1", "Artist", "Double", 20L, "Pop", 100_000L, 1000L, "audio/mpeg", "mp3", 1, "content://2", discNumber = 2),
                AudioTrack(3L, "Disc 1 Track 2", "Artist", "Double", 20L, "Pop", 100_000L, 1000L, "audio/mpeg", "mp3", 2, "content://3", discNumber = 1),
                AudioTrack(4L, "Disc 1 Track 1", "Artist", "Double", 20L, "Pop", 100_000L, 1000L, "audio/mpeg", "mp3", 1, "content://4", discNumber = 1)
            )
        )
        val albumId = lib.getChildren(MusicLibrary.ID_ALBUMS, 0, 10).nodes.first().id
        val titles = lib.getChildren(albumId, 0, 10).nodes.map { it.title }
        assertEquals(listOf("Disc 1 Track 1", "Disc 1 Track 2", "Disc 2 Track 1", "Unknown"), titles)
    }

    @Test
    fun chunkedTransferEncodingParserAndMissingConnectionIdAreStrict() {
        assertTrue(DlnaHttpServer.isChunkedTransferEncoding("chunked"))
        assertTrue(DlnaHttpServer.isChunkedTransferEncoding("gzip, Chunked"))
        assertFalse(DlnaHttpServer.isChunkedTransferEncoding("xchunked"))
        assertFalse(DlnaHttpServer.isChunkedTransferEncoding("chunked, gzip"))
        assertFalse(DlnaHttpServer.isChunkedTransferEncoding("chunked, chunked"))

        val cm = ConnectionManagerHandler(onLog = { _, _ -> })
        val missingId = cm.handle(com.example.dlna.xml.SoapRequest("GetCurrentConnectionInfo", emptyMap()))
        assertFalse(missingId.isSuccess)
        assertTrue(missingId.xmlBody.contains("<errorCode>402</errorCode>"))
    }

    @Test(expected = SAXException::class)
    fun soapParserRejectsDeeplyNestedXmlBeforeDomStackOverflow() {
        val depth = 500
        val deepXml = "<a>".repeat(depth) + "x" + "</a>".repeat(depth)
        SoapParser.parse(null, deepXml)
    }

    @Test
    fun xmlDepthValidatorHandlesCommentsCdataAndQuotedAttributes() {
        val validXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <!-- <a><b><c><d><e>ignored</e></d></c></b></a> -->
            <s:Envelope attr="a>b">
              <s:Body>
                <u:Browse><![CDATA[<x><y><z></z></y></x>]]><Empty/></u:Browse>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        SoapParser.validateMaxXmlDepth(validXml, maxDepth = 4)
    }

    @Test
    fun ssdpNotifyUsesPositiveBootIdAndIncrementsConfigIdOnRename() {
        val ssdp = SsdpServer(
            deviceUuid = "12345678-1234-1234-1234-1234567890ab",
            localIp = "192.168.1.50",
            httpPort = 8200,
            networkInterface = null,
            onLog = { _, _ -> }
        )
        val initial = ssdp.buildNotifyMessage("upnp:rootdevice", "uuid:test", "ssdp:alive", true)
        assertTrue(initial.contains("CONFIGID.UPNP.ORG: 1\r\n"))
        val bootMatch = Regex("BOOTID\\.UPNP\\.ORG: (\\d+)\r\n").find(initial)
        assertTrue((bootMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0) >= 1)

        ssdp.reannounce(incrementConfigId = true)
        val updated = ssdp.buildNotifyMessage("upnp:rootdevice", "uuid:test", "ssdp:alive", true)
        assertTrue(updated.contains("CONFIGID.UPNP.ORG: 2\r\n"))
    }
}
