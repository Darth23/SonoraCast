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

    @Test
    fun allowedBaseUrlHostAcceptsLocalOrActiveIpAndRejectsForeignHosts() {
        assertTrue(DlnaHttpServer.isAllowedBaseUrlHost("192.168.1.50:8200", "192.168.1.50"))
        assertTrue(DlnaHttpServer.isAllowedBaseUrlHost("localhost:8200", "192.168.1.50"))
        assertTrue(DlnaHttpServer.isAllowedBaseUrlHost("127.0.0.1:8200", "192.168.1.50"))
        assertTrue(DlnaHttpServer.isAllowedBaseUrlHost("[::1]:8200", "192.168.1.50"))
        assertFalse(DlnaHttpServer.isAllowedBaseUrlHost("evil.com:8200", "192.168.1.50"))
        assertFalse(DlnaHttpServer.isAllowedBaseUrlHost("10.0.0.99:8200", "192.168.1.50"))
    }

    @Test
    fun musicLibrarySearchEvaluatesAndOrAndFieldScope() {
        val lib = MusicLibrary(
            listOf(
                AudioTrack(1L, "Love of My Life", "Queen", "A Night at the Opera", 10L, "Rock", 218_000L, 1000L, "audio/mpeg", "mp3", 9, "content://1"),
                AudioTrack(2L, "Love Song", "The Cure", "Disintegration", 11L, "Rock", 208_000L, 1000L, "audio/mpeg", "mp3", 5, "content://2"),
                AudioTrack(3L, "Queen of Hearts", "Juice Newton", "Juice", 12L, "Country", 205_000L, 1000L, "audio/mpeg", "mp3", 2, "content://3")
            )
        )

        val andMatch = lib.search(
            MusicLibrary.ID_ROOT,
            "dc:title contains \"Love\" and upnp:artist contains \"Queen\"",
            0,
            10
        )
        assertEquals(1, andMatch.totalMatches)
        assertEquals("Love of My Life", andMatch.nodes.first().title)

        val fieldScoped = lib.search(
            MusicLibrary.ID_ROOT,
            "upnp:artist contains \"Queen\"",
            0,
            10
        )
        assertEquals(1, fieldScoped.totalMatches)
        assertEquals("Love of My Life", fieldScoped.nodes.first().title)

        val orMatch = lib.search(
            MusicLibrary.ID_ROOT,
            "upnp:artist contains \"Queen\" or upnp:artist contains \"Cure\"",
            0,
            10
        )
        assertEquals(2, orMatch.totalMatches)
    }

    @Test
    fun chunkSizeTokensDigitsRangesAndExtensionsValidateStrictly() {
        assertTrue(DlnaHttpServer.isValidChunkSizeToken("0"))
        assertTrue(DlnaHttpServer.isValidChunkSizeToken("1aF"))
        assertFalse(DlnaHttpServer.isValidChunkSizeToken("+5"))
        assertFalse(DlnaHttpServer.isValidChunkSizeToken("-1"))
        assertFalse(DlnaHttpServer.isValidChunkSizeToken(""))
        assertFalse(DlnaHttpServer.isValidChunkSizeToken("1g"))

        assertTrue(DlnaHttpServer.isDigitsOnly("101"))
        assertFalse(DlnaHttpServer.isDigitsOnly("+101"))
        assertFalse(DlnaHttpServer.isDigitsOnly("-1"))
        assertFalse(DlnaHttpServer.isDigitsOnly(""))

        assertEquals(
            DlnaHttpServer.Companion.ByteRangeResult.None,
            DlnaHttpServer.parseByteRangeResult("bytes=0-abc", 1000L)
        )
        assertEquals(
            DlnaHttpServer.Companion.ByteRangeResult.Unsatisfiable,
            DlnaHttpServer.parseByteRangeResult("bytes=1500-2000", 1000L)
        )
        assertEquals(
            DlnaHttpServer.Companion.ByteRangeResult.Satisfiable(0L, 99L),
            DlnaHttpServer.parseByteRangeResult("bytes=0-99", 1000L)
        )
        assertEquals(
            DlnaHttpServer.Companion.ByteRangeResult.None,
            DlnaHttpServer.parseByteRangeResult("bytes=0-99, 200-299", 1000L)
        )

        assertTrue(DlnaHttpServer.isValidHttpVersion("HTTP/1.1"))
        assertTrue(DlnaHttpServer.isValidHttpVersion("HTTP/1.0"))
        assertTrue(DlnaHttpServer.isValidHttpVersion("HTTP/2"))
        assertFalse(DlnaHttpServer.isValidHttpVersion("HTTP/1.1 EXTRA"))
        assertFalse(DlnaHttpServer.isValidHttpVersion("FOO/1.1"))
        assertFalse(DlnaHttpServer.isValidHttpVersion("HTTP/a.b"))

        assertTrue(com.example.data.media.MediaStoreAudioScanner.isAlphanumericExtension("m4a"))
        assertFalse(com.example.data.media.MediaStoreAudioScanner.isAlphanumericExtension("mp3!"))
        assertFalse(com.example.data.media.MediaStoreAudioScanner.isAlphanumericExtension("a-b"))
        assertFalse(com.example.data.media.MediaStoreAudioScanner.isAlphanumericExtension("mp3 "))
    }

    @Test
    fun musicLibrarySearchHandlesNegationParenthesesEscapedQuotesAndInvalidQueries() {
        val lib = MusicLibrary(
            listOf(
                AudioTrack(1L, "Time", "Pink Floyd", "Dark Side", 10L, "Rock", 413_000L, 1000L, "audio/mpeg", "mp3", 4, "content://1"),
                AudioTrack(2L, "Money", "Pink Floyd", "Dark Side", 10L, "Rock", 382_000L, 1000L, "audio/mpeg", "mp3", 6, "content://2"),
                AudioTrack(3L, "Rock \"Roll\"", "Led Zeppelin", "IV", 11L, "Rock", 220_000L, 1000L, "audio/mpeg", "mp3", 2, "content://3"),
                AudioTrack(4L, "Blue in Green", "Miles Davis", "Kind of Blue", 12L, "Jazz", 327_000L, 1000L, "audio/mpeg", "mp3", 3, "content://4")
            )
        )

        val negated = lib.search(
            MusicLibrary.ID_ROOT,
            "upnp:genre doesNotContain \"Rock\"",
            0,
            10
        )
        assertEquals(1, negated.totalMatches)
        assertEquals("Blue in Green", negated.nodes.first().title)

        val notEqual = lib.search(
            MusicLibrary.ID_ROOT,
            "upnp:artist != \"Pink Floyd\"",
            0,
            10
        )
        assertEquals(2, notEqual.totalMatches)

        val parenthesized = lib.search(
            MusicLibrary.ID_ROOT,
            "upnp:class derivedfrom \"object.item.audioItem\" and (dc:title contains \"Time\" or dc:title contains \"Money\")",
            0,
            10
        )
        assertEquals(2, parenthesized.totalMatches)

        val escapedQuote = lib.search(
            MusicLibrary.ID_ROOT,
            "dc:title contains \"Rock \\\"Roll\\\"\"",
            0,
            10
        )
        assertEquals(1, escapedQuote.totalMatches)
        assertEquals("Rock \"Roll\"", escapedQuote.nodes.first().title)

        val invalidUnparseable = lib.search(MusicLibrary.ID_ROOT, "foobar", 0, 10)
        assertEquals(0, invalidUnparseable.totalMatches)

        val incompleteClause = lib.search(MusicLibrary.ID_ROOT, "dc:title contains", 0, 10)
        assertEquals(0, incompleteClause.totalMatches)

        // Deep nesting must fail closed without StackOverflowError
        val deeplyNested = "(".repeat(80) + "dc:title contains \"Time\"" + ")".repeat(80)
        assertEquals(0, lib.search(MusicLibrary.ID_ROOT, deeplyNested, 0, 10).totalMatches)

        // derivedfrom must respect dot segment boundaries
        val badPrefix = lib.search(MusicLibrary.ID_ROOT, "upnp:class derivedfrom \"object.item.audio\"", 0, 10)
        assertEquals(0, badPrefix.totalMatches)
        val exactClass = lib.search(MusicLibrary.ID_ROOT, "upnp:class derivedfrom \"object.item.audioItem.musicTrack\"", 0, 10)
        assertEquals(4, exactClass.totalMatches)

        // Unspaced = and != operators
        val unspacedEq = lib.search(MusicLibrary.ID_ROOT, "dc:title=\"Time\"", 0, 10)
        assertEquals(1, unspacedEq.totalMatches)
        assertEquals("Time", unspacedEq.nodes.first().title)
        val unspacedNeq = lib.search(MusicLibrary.ID_ROOT, "upnp:artist!=\"Pink Floyd\"", 0, 10)
        assertEquals(2, unspacedNeq.totalMatches)

        // UPnP exists operator
        val genreExists = lib.search(MusicLibrary.ID_ROOT, "upnp:genre exists true", 0, 10)
        assertEquals(4, genreExists.totalMatches)
        val genreMissing = lib.search(MusicLibrary.ID_ROOT, "upnp:genre exists false", 0, 10)
        assertEquals(0, genreMissing.totalMatches)
    }

    @Test
    fun requestPathExtractionBootIdAndPaginationValidationWorkStrictly() {
        assertEquals("/media/12.mp3", DlnaHttpServer.extractRequestPath("/media/12.mp3?foo=bar"))
        assertEquals("/media/12.mp3", DlnaHttpServer.extractRequestPath("http://192.168.1.50:8200/media/12.mp3?foo=bar"))
        assertEquals("/", DlnaHttpServer.extractRequestPath("http://192.168.1.50:8200"))
        assertEquals("/description.xml", DlnaHttpServer.extractRequestPath("http://192.168.1.50:8200/description.xml#top"))

        val boot1 = SsdpServer.nextBootId()
        val boot2 = SsdpServer.nextBootId()
        assertTrue(boot2 > boot1 || (boot1 == 0x7FFFFFFF && boot2 == 1))

        val handler = ContentDirectoryHandler(
            libraryProvider = { MusicLibrary(emptyList()) },
            onLog = { _, _ -> }
        )
        val badIndex = handler.handle(
            com.example.dlna.xml.SoapRequest(
                actionName = "Browse",
                arguments = mapOf("ObjectID" to MusicLibrary.ID_ROOT, "StartingIndex" to "abc")
            ),
            "http://192.168.1.50:8200"
        )
        assertFalse(badIndex.isSuccess)
        assertTrue(badIndex.xmlBody.contains("<errorCode>402</errorCode>"))

        val signedCount = handler.handle(
            com.example.dlna.xml.SoapRequest(
                actionName = "Search",
                arguments = mapOf("ContainerID" to MusicLibrary.ID_ROOT, "RequestedCount" to "+10")
            ),
            "http://192.168.1.50:8200"
        )
        assertFalse(signedCount.isSuccess)
        assertTrue(signedCount.xmlBody.contains("<errorCode>402</errorCode>"))

        val overflowIndex = handler.handle(
            com.example.dlna.xml.SoapRequest(
                actionName = "Browse",
                arguments = mapOf("ObjectID" to MusicLibrary.ID_ROOT, "StartingIndex" to "999999999999")
            ),
            "http://192.168.1.50:8200"
        )
        assertFalse(overflowIndex.isSuccess)
        assertTrue(overflowIndex.xmlBody.contains("<errorCode>402</errorCode>"))

        val invalidSearch = handler.handle(
            com.example.dlna.xml.SoapRequest(
                actionName = "Search",
                arguments = mapOf("ContainerID" to MusicLibrary.ID_ROOT, "SearchCriteria" to "foobar")
            ),
            "http://192.168.1.50:8200"
        )
        assertFalse(invalidSearch.isSuccess)
        assertTrue(invalidSearch.xmlBody.contains("<errorCode>708</errorCode>"))

        val flatChain = (1..80).joinToString(" or ") { "\"x\"" }
        val lib = MusicLibrary(emptyList())
        assertNull(lib.searchOrNull(MusicLibrary.ID_ROOT, flatChain, 0, 10))
        val tooManyClauses = handler.handle(
            com.example.dlna.xml.SoapRequest(
                actionName = "Search",
                arguments = mapOf("ContainerID" to MusicLibrary.ID_ROOT, "SearchCriteria" to flatChain)
            ),
            "http://192.168.1.50:8200"
        )
        assertFalse(tooManyClauses.isSuccess)
        assertTrue(tooManyClauses.xmlBody.contains("<errorCode>708</errorCode>"))

        assertEquals(12L, DlnaHttpServer.parseMediaTrackId("12"))
        assertEquals(12L, DlnaHttpServer.parseMediaTrackId("12.mp3"))
        assertEquals(12L, DlnaHttpServer.parseMediaTrackId("12.m4a"))
        assertNull(DlnaHttpServer.parseMediaTrackId("12."))
        assertNull(DlnaHttpServer.parseMediaTrackId("12.mp3.bak"))
        assertNull(DlnaHttpServer.parseMediaTrackId("12/34.mp3"))
        assertNull(DlnaHttpServer.parseMediaTrackId(""))
    }

    @Test
    fun hostPortValidationArtistCoverAndPageSizeCapWorkCorrectly() {
        assertTrue(DlnaHttpServer.isAllowedBaseUrlHost("192.168.1.50:8200", "192.168.1.50", serverPort = 8200))
        assertTrue(DlnaHttpServer.isAllowedBaseUrlHost("localhost:8200", "192.168.1.50", serverPort = 8200))
        assertTrue(DlnaHttpServer.isAllowedBaseUrlHost("[::1]:8200", "192.168.1.50", serverPort = 8200))
        assertFalse(DlnaHttpServer.isAllowedBaseUrlHost("192.168.1.50:9999", "192.168.1.50", serverPort = 8200))
        assertFalse(DlnaHttpServer.isAllowedBaseUrlHost("192.168.1.50", "192.168.1.50", serverPort = 8200))
        assertFalse(DlnaHttpServer.isAllowedBaseUrlHost("0.0.0.0:8200", "0.0.0.0", serverPort = 8200))

        val artistTracks = listOf(
            AudioTrack(1L, "Intro", "Daft Punk", "A", 0L, "Electronic", 100_000L, 1000L, "audio/mpeg", "mp3", 1, "content://1"),
            AudioTrack(2L, "One More Time", "Daft Punk", "Discovery", 42L, "Electronic", 320_000L, 1000L, "audio/mpeg", "mp3", 1, "content://2")
        )
        val artistLib = MusicLibrary(artistTracks)
        val artistNode = artistLib.getChildren(MusicLibrary.ID_ARTISTS, 0, 10).nodes.first() as com.example.data.model.MediaNode.Container
        assertEquals(42L, artistNode.albumArtAlbumId)

        val largeTracks = (1L..600L).map { idx ->
            AudioTrack(idx, "Track $idx", "Artist", "Album", 10L, "Rock", 180_000L, 1000L, "audio/mpeg", "mp3", idx.toInt(), "content://$idx")
        }
        val handler = ContentDirectoryHandler(
            libraryProvider = { MusicLibrary(largeTracks) },
            onLog = { _, _ -> }
        )
        val browseAll = handler.handle(
            com.example.dlna.xml.SoapRequest(
                actionName = "Browse",
                arguments = mapOf("ObjectID" to MusicLibrary.ID_ALL_TRACKS, "RequestedCount" to "0")
            ),
            "http://192.168.1.50:8200"
        )
        assertTrue(browseAll.isSuccess)
        assertTrue(browseAll.xmlBody.contains("<NumberReturned>${ContentDirectoryHandler.MAX_PAGE_SIZE}</NumberReturned>"))
        assertTrue(browseAll.xmlBody.contains("<TotalMatches>600</TotalMatches>"))

        val searchHuge = handler.handle(
            com.example.dlna.xml.SoapRequest(
                actionName = "Search",
                arguments = mapOf("ContainerID" to MusicLibrary.ID_ROOT, "SearchCriteria" to "*", "RequestedCount" to "5000")
            ),
            "http://192.168.1.50:8200"
        )
        assertTrue(searchHuge.isSuccess)
        assertTrue(searchHuge.xmlBody.contains("<NumberReturned>${ContentDirectoryHandler.MAX_PAGE_SIZE}</NumberReturned>"))
        assertTrue(searchHuge.xmlBody.contains("<TotalMatches>600</TotalMatches>"))
    }

    @Test
    fun capabilitiesIpv4PriorityEmptyExtensionAndSoapEntityGuardWorkCorrectly() {
        val handler = ContentDirectoryHandler(
            libraryProvider = { MusicLibrary(emptyList()) },
            onLog = { _, _ -> }
        )
        val searchCaps = handler.handle(
            com.example.dlna.xml.SoapRequest("GetSearchCapabilities", emptyMap()),
            "http://192.168.1.50:8200"
        )
        assertTrue(searchCaps.isSuccess)
        assertTrue(searchCaps.xmlBody.contains("upnp:class"))
        assertTrue(searchCaps.xmlBody.contains("dc:creator"))

        val sortCaps = handler.handle(
            com.example.dlna.xml.SoapRequest("GetSortCapabilities", emptyMap()),
            "http://192.168.1.50:8200"
        )
        assertTrue(sortCaps.isSuccess)
        assertTrue(sortCaps.xmlBody.contains("<SortCaps></SortCaps>"))

        assertEquals(0, com.example.dlna.network.NetworkAddressProvider.ipv4Priority("wlan0", isPointToPoint = false, supportsMulticast = true, isSiteLocal = true))
        assertEquals(1, com.example.dlna.network.NetworkAddressProvider.ipv4Priority("eth0", isPointToPoint = false, supportsMulticast = true, isSiteLocal = true))
        assertEquals(2, com.example.dlna.network.NetworkAddressProvider.ipv4Priority("ap0", isPointToPoint = false, supportsMulticast = true, isSiteLocal = true))
        assertEquals(3, com.example.dlna.network.NetworkAddressProvider.ipv4Priority("rndis0", isPointToPoint = false, supportsMulticast = true, isSiteLocal = true))
        assertEquals(5, com.example.dlna.network.NetworkAddressProvider.ipv4Priority("wlan0", isPointToPoint = false, supportsMulticast = false, isSiteLocal = true))
        assertEquals(6, com.example.dlna.network.NetworkAddressProvider.ipv4Priority("tun0", isPointToPoint = true, supportsMulticast = true, isSiteLocal = true))
        assertEquals(10, com.example.dlna.network.NetworkAddressProvider.ipv4Priority("wlan0", isPointToPoint = false, supportsMulticast = true, isSiteLocal = false))

        val extTracks = listOf(
            AudioTrack(99L, "No Ext", "Artist", "Album", 1L, "Rock", 120_000L, 1000L, "audio/mpeg", "", 1, "content://99"),
            AudioTrack(100L, "M4A", "Artist", "Album", 1L, "Rock", 120_000L, 1000L, "audio/mp4", "m4a", 2, "content://100")
        )
        val didl = DidlLiteBuilder.buildDidlLite(
            MusicLibrary(extTracks).getChildren(MusicLibrary.ID_ALL_TRACKS, 0, 10).nodes,
            "http://192.168.1.50:8200"
        )
        assertTrue(didl.contains("/media/99</res>"))
        assertFalse(didl.contains("/media/99.</res>"))
        assertTrue(didl.contains("/media/100.m4a</res>"))

        val validSoap = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <u:Browse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
                  <ObjectID>0</ObjectID>
                </u:Browse>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        val parsed = SoapParser.parse(null, validSoap)
        assertEquals("Browse", parsed.actionName)
        assertEquals("0", parsed.arguments["ObjectID"])
    }

    @Test(expected = SAXException::class)
    fun soapParserRejectsDoctypeDeclaration() {
        val xxeXml = """
            <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body><u:Browse><ObjectID>&xxe;</ObjectID></u:Browse></s:Body>
            </s:Envelope>
        """.trimIndent()
        SoapParser.parse(null, xxeXml)
    }

    @Test(expected = SAXException::class)
    fun soapParserRejectsMismatchedHeaderAndBodyAction() {
        val bodyXml = """
            <?xml version="1.0" encoding="utf-8"?>
            <s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/">
              <s:Body>
                <u:Search xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
                  <ContainerID>0</ContainerID>
                </u:Search>
              </s:Body>
            </s:Envelope>
        """.trimIndent()
        SoapParser.parse("\"urn:schemas-upnp-org:service:ContentDirectory:1#Browse\"", bodyXml)
    }

    @Test
    fun highAndMediumAuditFixesWorkWithoutRegressions() {
        // MIME parameter stripping keeps audio/mp4 without restrictive profile
        val m4aExpected = "http-get:*:audio/mp4:DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
        assertEquals(m4aExpected, DidlLiteBuilder.buildProtocolInfo("audio/mp4; codecs=mp4a.40.2"))
        assertTrue(DidlLiteBuilder.buildProtocolInfo("audio/mpeg\r\nX-Evil: 1").startsWith("http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;"))

        // GENA sendEvents="no" in SCPDs
        assertFalse(UpnpDescriptors.CONTENT_DIRECTORY_SCPD.contains("sendEvents=\"yes\""))
        assertFalse(UpnpDescriptors.CONNECTION_MANAGER_SCPD.contains("sendEvents=\"yes\""))

        // Album art inSampleSize calculation
        assertEquals(1, DlnaHttpServer.calculateInSampleSize(400, 400, 400))
        assertEquals(4, DlnaHttpServer.calculateInSampleSize(1600, 1200, 400))
        assertEquals(8, DlnaHttpServer.calculateInSampleSize(3200, 3200, 400))

        // Explicit persistent bootId in SsdpServer
        val ssdp = SsdpServer(
            deviceUuid = "12345678-1234-1234-1234-1234567890ab",
            localIp = "192.168.1.50",
            httpPort = 8200,
            networkInterface = null,
            onLog = { _, _ -> },
            bootId = 4242
        )
        assertTrue(ssdp.buildNotifyMessage("upnp:rootdevice", "uuid:test", "ssdp:alive", true).contains("BOOTID.UPNP.ORG: 4242\r\n"))

        // MusicLibrary: Collator sorting, exists flags, parentId on container browse, root container search, JPEG_SM
        val lib = MusicLibrary(
            listOf(
                AudioTrack(
                    id = 1L,
                    title = "Barco",
                    artist = "Zebra",
                    album = "Segundo",
                    albumId = 20L,
                    genre = "Música",
                    durationMs = 120_000L,
                    sizeBytes = 1000L,
                    mimeType = "audio/mpeg",
                    fileExtension = "mp3",
                    trackNumber = 1,
                    contentUriString = "content://1",
                    hasArtistMetadata = true,
                    hasAlbumMetadata = true,
                    hasGenreMetadata = false
                ),
                AudioTrack(
                    id = 2L,
                    title = "África",
                    artist = "Artista desconocido",
                    album = "Álbum desconocido",
                    albumId = 21L,
                    genre = "Rock",
                    durationMs = 120_000L,
                    sizeBytes = 1000L,
                    mimeType = "audio/mp4",
                    fileExtension = "m4a",
                    trackNumber = 1,
                    contentUriString = "content://2",
                    hasArtistMetadata = false,
                    hasAlbumMetadata = false,
                    hasGenreMetadata = true
                )
            )
        )

        val allTitles = lib.getChildren(MusicLibrary.ID_ALL_TRACKS, 0, 10).nodes.map { it.title }
        assertEquals(listOf("África", "Barco"), allTitles)

        assertEquals(1, lib.search(MusicLibrary.ID_ROOT, "upnp:genre exists true", 0, 10).totalMatches)
        assertEquals(1, lib.search(MusicLibrary.ID_ROOT, "upnp:genre exists false", 0, 10).totalMatches)
        assertEquals(1, lib.search(MusicLibrary.ID_ROOT, "upnp:artist exists false", 0, 10).totalMatches)

        val albumContainer = lib.getChildren(MusicLibrary.ID_ALBUMS, 0, 10).nodes.first() as com.example.data.model.MediaNode.Container
        val albumChild = lib.getChildren(albumContainer.id, 0, 10).nodes.first()
        assertEquals(albumContainer.id, albumChild.parentId)

        val albumSearch = lib.search(
            MusicLibrary.ID_ROOT,
            "upnp:class derivedfrom \"object.container.album.musicAlbum\" and dc:title contains \"Segundo\"",
            0,
            10
        )
        assertEquals(1, albumSearch.totalMatches)
        assertEquals("Segundo", albumSearch.nodes.first().title)

        val didl = DidlLiteBuilder.buildDidlLite(listOf(albumContainer), "http://192.168.1.50:8200")
        assertTrue(didl.contains("dlna:profileID=\"JPEG_SM\""))
        assertFalse(didl.contains("dlna:profileID=\"JPEG_TN\""))
    }
}
