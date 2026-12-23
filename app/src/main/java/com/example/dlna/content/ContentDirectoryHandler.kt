package com.example.dlna.content

import com.example.data.model.MusicLibrary
import com.example.dlna.xml.SoapParser
import com.example.dlna.xml.SoapRequest
import com.example.dlna.xml.UpnpDescriptors
import com.example.dlna.xml.XmlEscaper

data class SoapResult(
    val isSuccess: Boolean,
    val xmlBody: String
)

class ContentDirectoryHandler(
    private val libraryProvider: () -> MusicLibrary,
    private val systemUpdateIdProvider: () -> Int = { 1 },
    private val onLog: (protocol: String, message: String) -> Unit
) {

    fun handle(request: SoapRequest, baseUrl: String): SoapResult {
        return when (request.actionName) {
            "Browse" -> handleBrowse(request.arguments, baseUrl)
            "Search" -> handleSearch(request.arguments, baseUrl)
            "GetSearchCapabilities" -> SoapResult(
                true,
                SoapParser.wrapResponse(
                    UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY,
                    "GetSearchCapabilities",
                    "<SearchCaps>dc:title,upnp:artist,upnp:album,upnp:genre</SearchCaps>"
                )
            )
            "GetSortCapabilities" -> SoapResult(
                true,
                SoapParser.wrapResponse(
                    UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY,
                    "GetSortCapabilities",
                    "<SortCaps>dc:title,upnp:artist,upnp:album</SortCaps>"
                )
            )
            "GetSystemUpdateID" -> SoapResult(
                true,
                SoapParser.wrapResponse(
                    UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY,
                    "GetSystemUpdateID",
                    "<Id>${systemUpdateIdProvider()}</Id>"
                )
            )
            else -> SoapResult(
                false,
                SoapParser.buildFault(401, "Invalid Action: ${request.actionName}")
            )
        }
    }

    private fun handleBrowse(args: Map<String, String>, baseUrl: String): SoapResult {
        val objectId = args["ObjectID"] ?: MusicLibrary.ID_ROOT
        val browseFlag = args["BrowseFlag"] ?: "BrowseDirectChildren"
        val startingIndex = args["StartingIndex"]?.toIntOrNull() ?: 0
        val requestedCount = args["RequestedCount"]?.toIntOrNull() ?: 0
        if (startingIndex < 0 || requestedCount < 0) {
            return SoapResult(false, SoapParser.buildFault(402, "Invalid StartingIndex or RequestedCount"))
        }

        val library = libraryProvider()
        val page = when (browseFlag) {
            "BrowseMetadata" -> {
                val node = library.getNode(objectId)
                    ?: return SoapResult(false, SoapParser.buildFault(701, "No such object: $objectId"))
                com.example.data.model.BrowsePage(listOf(node), 1)
            }
            "BrowseDirectChildren" -> {
                if (!library.hasContainer(objectId)) {
                    return SoapResult(false, SoapParser.buildFault(701, "No such container: $objectId"))
                }
                library.getChildren(objectId, startingIndex, requestedCount)
            }
            else -> return SoapResult(false, SoapParser.buildFault(402, "Invalid BrowseFlag: $browseFlag"))
        }

        val didl = DidlLiteBuilder.buildDidlLite(page.nodes, baseUrl)
        val escapedDidl = XmlEscaper.escape(didl)
        val updateId = systemUpdateIdProvider()

        onLog(
            "Browse",
            "$browseFlag id='$objectId' [${startingIndex}..+${page.nodes.size}/${page.totalMatches}]"
        )

        val responseBody = """
            <Result>$escapedDidl</Result>
            <NumberReturned>${page.nodes.size}</NumberReturned>
            <TotalMatches>${page.totalMatches}</TotalMatches>
            <UpdateID>$updateId</UpdateID>
        """.trimIndent()

        return SoapResult(
            true,
            SoapParser.wrapResponse(
                UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY,
                "Browse",
                responseBody
            )
        )
    }

    private fun handleSearch(args: Map<String, String>, baseUrl: String): SoapResult {
        val containerId = args["ContainerID"] ?: MusicLibrary.ID_ROOT
        val searchCriteria = args["SearchCriteria"] ?: "*"
        val startingIndex = args["StartingIndex"]?.toIntOrNull() ?: 0
        val requestedCount = args["RequestedCount"]?.toIntOrNull() ?: 0
        if (startingIndex < 0 || requestedCount < 0) {
            return SoapResult(false, SoapParser.buildFault(402, "Invalid StartingIndex or RequestedCount"))
        }

        val library = libraryProvider()
        if (!library.hasContainer(containerId)) {
            return SoapResult(false, SoapParser.buildFault(710, "No such container: $containerId"))
        }
        val page = library.search(containerId, searchCriteria, startingIndex, requestedCount)
        val didl = DidlLiteBuilder.buildDidlLite(page.nodes, baseUrl)
        val escapedDidl = XmlEscaper.escape(didl)
        val updateId = systemUpdateIdProvider()

        val logQuery = if (searchCriteria.length > 120) {
            searchCriteria.take(120) + "…"
        } else {
            searchCriteria
        }
        onLog("Search", "id='$containerId' query='$logQuery' (${page.nodes.size}/${page.totalMatches})")

        val responseBody = """
            <Result>$escapedDidl</Result>
            <NumberReturned>${page.nodes.size}</NumberReturned>
            <TotalMatches>${page.totalMatches}</TotalMatches>
            <UpdateID>$updateId</UpdateID>
        """.trimIndent()

        return SoapResult(
            true,
            SoapParser.wrapResponse(
                UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY,
                "Search",
                responseBody
            )
        )
    }
}
