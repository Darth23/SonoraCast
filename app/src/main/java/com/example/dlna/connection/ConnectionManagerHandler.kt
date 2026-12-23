package com.example.dlna.connection

import com.example.dlna.content.SoapResult
import com.example.dlna.xml.SoapParser
import com.example.dlna.xml.SoapRequest
import com.example.dlna.xml.UpnpDescriptors
import com.example.dlna.xml.XmlEscaper

class ConnectionManagerHandler(
    private val onLog: (protocol: String, message: String) -> Unit
) {

    fun handle(request: SoapRequest): SoapResult {
        return when (request.actionName) {
            "GetProtocolInfo" -> {
                onLog("ConnMgr", "GetProtocolInfo solicitado")
                val body = """
                    <Source>${XmlEscaper.escape(SOURCE_PROTOCOLS)}</Source>
                    <Sink></Sink>
                """.trimIndent()
                SoapResult(
                    true,
                    SoapParser.wrapResponse(
                        UpnpDescriptors.SERVICE_TYPE_CONNECTION_MANAGER,
                        "GetProtocolInfo",
                        body
                    )
                )
            }

            "GetCurrentConnectionIDs" -> {
                val body = "<ConnectionIDs>0</ConnectionIDs>"
                SoapResult(
                    true,
                    SoapParser.wrapResponse(
                        UpnpDescriptors.SERVICE_TYPE_CONNECTION_MANAGER,
                        "GetCurrentConnectionIDs",
                        body
                    )
                )
            }

            "GetCurrentConnectionInfo" -> {
                val connectionId = request.arguments["ConnectionID"]?.trim()
                if (connectionId.isNullOrEmpty()) {
                    return SoapResult(
                        false,
                        SoapParser.buildFault(402, "Missing ConnectionID")
                    )
                }
                if (connectionId != "0") {
                    return SoapResult(
                        false,
                        SoapParser.buildFault(706, "Invalid connection reference: $connectionId")
                    )
                }
                val body = """
                    <RcsID>-1</RcsID>
                    <AVTransportID>-1</AVTransportID>
                    <ProtocolInfo></ProtocolInfo>
                    <PeerConnectionManager></PeerConnectionManager>
                    <PeerConnectionID>-1</PeerConnectionID>
                    <Direction>Output</Direction>
                    <Status>OK</Status>
                """.trimIndent()
                SoapResult(
                    true,
                    SoapParser.wrapResponse(
                        UpnpDescriptors.SERVICE_TYPE_CONNECTION_MANAGER,
                        "GetCurrentConnectionInfo",
                        body
                    )
                )
            }

            else -> SoapResult(
                false,
                SoapParser.buildFault(401, "Invalid Action: ${request.actionName}")
            )
        }
    }

    companion object {
        val SOURCE_PROTOCOLS = listOf(
            "http-get:*:audio/mpeg:DLNA.ORG_PN=MP3;DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            "http-get:*:audio/mp4:DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            "http-get:*:audio/mp4:*",
            "http-get:*:audio/m4a:*",
            "http-get:*:audio/x-m4a:*",
            "http-get:*:audio/aac:DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            "http-get:*:audio/flac:DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            "http-get:*:audio/ogg:DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            "http-get:*:audio/wav:DLNA.ORG_OP=01;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            "http-get:*:audio/*:*"
        ).joinToString(",")
    }
}
