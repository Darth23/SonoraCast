package com.example.dlna.xml

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

data class SoapRequest(
    val actionName: String,
    val arguments: Map<String, String>
)

object SoapParser {

    fun parse(soapActionHeader: String?, bodyXml: String): SoapRequest {
        val headerAction = soapActionHeader
            ?.trim()
            ?.trim('"')
            ?.substringAfter('#', "")
            ?.takeIf { it.isNotBlank() }

        var parsedAction = headerAction.orEmpty()
        val args = mutableMapOf<String, String>()

        if (bodyXml.isNotBlank()) {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            val builder = factory.newDocumentBuilder()
            val document = builder.parse(InputSource(StringReader(bodyXml)))
            val root = document.documentElement

            val bodyElement = findFirstChildByLocalName(root, "Body")
            val actionElement = bodyElement?.let { firstElementChild(it) }
            if (actionElement != null) {
                if (parsedAction.isBlank()) {
                    parsedAction = actionElement.localName ?: actionElement.tagName.substringAfter(':')
                }
                var child = actionElement.firstChild
                while (child != null) {
                    if (child.nodeType == Node.ELEMENT_NODE) {
                        val el = child as Element
                        val name = el.localName ?: el.tagName.substringAfter(':')
                        args[name] = el.textContent?.trim().orEmpty()
                    }
                    child = child.nextSibling
                }
            }
        }

        return SoapRequest(actionName = parsedAction, arguments = args)
    }

    private fun findFirstChildByLocalName(parent: Element, localName: String): Element? {
        var child = parent.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) {
                val el = child as Element
                val name = el.localName ?: el.tagName.substringAfter(':')
                if (name.equals(localName, ignoreCase = true)) {
                    return el
                }
            }
            child = child.nextSibling
        }
        return null
    }

    private fun firstElementChild(parent: Element): Element? {
        var child = parent.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) {
                return child as Element
            }
            child = child.nextSibling
        }
        return null
    }

    fun wrapResponse(
        serviceType: String,
        actionName: String,
        bodyContent: String
    ): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:${actionName}Response xmlns:u="$serviceType">
      $bodyContent
    </u:${actionName}Response>
  </s:Body>
</s:Envelope>"""
    }

    fun buildFault(errorCode: Int, errorDescription: String): String {
        val safeDesc = XmlEscaper.escape(errorDescription)
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <s:Fault>
      <faultcode>s:Client</faultcode>
      <faultstring>UPnPError</faultstring>
      <detail>
        <UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
          <errorCode>$errorCode</errorCode>
          <errorDescription>$safeDesc</errorDescription>
        </UPnPError>
      </detail>
    </s:Fault>
  </s:Body>
</s:Envelope>"""
    }
}
