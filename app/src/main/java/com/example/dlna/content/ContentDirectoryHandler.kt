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
                    "<SearchCaps>dc:title,upnp:artist,dc:creator,upnp:album,upnp:genre,upnp:class</SearchCaps>"
                )
            )
            "GetSortCapabilities" -> SoapResult(
                true,
                SoapParser.wrapResponse(
                    UpnpDescriptors.SERVICE_TYPE_CONTENT_DIRECTORY,
                    "GetSortCapabilities",
                    "<SortCaps></SortCaps>"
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
        val startingIndex = parseNonNegativeIntArg(args["StartingIndex"])
            ?: return SoapResult(false, SoapParser.buildFault(402, "Invalid StartingIndex"))
        val requestedCount = parseNonNegativeIntArg(args["RequestedCount"])
            ?: return SoapResult(false, SoapParser.buildFault(402, "Invalid RequestedCount"))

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
                val effectiveCount = effectiveRequestedCount(requestedCount)
                library.getChildren(objectId, startingIndex, effectiveCount)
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
        val startingIndex = parseNonNegativeIntArg(args["StartingIndex"])
            ?: return SoapResult(false, SoapParser.buildFault(402, "Invalid StartingIndex"))
        val requestedCount = parseNonNegativeIntArg(args["RequestedCount"])
            ?: return SoapResult(false, SoapParser.buildFault(402, "Invalid RequestedCount"))

        val library = libraryProvider()
        if (!library.hasContainer(containerId)) {
            return SoapResult(false, SoapParser.buildFault(710, "No such container: $containerId"))
        }
        val effectiveCount = effectiveRequestedCount(requestedCount)
        val page = library.searchOrNull(containerId, searchCriteria, startingIndex, effectiveCount)
            ?: return SoapResult(false, SoapParser.buildFault(708, "Unsupported or invalid search criteria"))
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

    private fun effectiveRequestedCount(requestedCount: Int): Int {
        return if (requestedCount == 0 || requestedCount > MAX_PAGE_SIZE) MAX_PAGE_SIZE else requestedCount
    }

    private fun parseNonNegativeIntArg(raw: String?): Int? {
        if (raw.isNullOrBlank()) return 0
        val trimmed = raw.trim()
        for (ch in trimmed) {
            if (ch !in '0'..'9') return null
        }
        return trimmed.toIntOrNull()
    }

    companion object {
        internal const val MAX_PAGE_SIZE = 500
    }
}
