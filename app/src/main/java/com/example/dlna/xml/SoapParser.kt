package com.example.dlna.xml

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.EntityResolver
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilder
import javax.xml.parsers.DocumentBuilderFactory

data class SoapRequest(
    val actionName: String,
    val arguments: Map<String, String>
)

object SoapParser {

    private val documentBuilderLocal: ThreadLocal<DocumentBuilder> = object : ThreadLocal<DocumentBuilder>() {
        override fun initialValue(): DocumentBuilder {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
                runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }
            return factory.newDocumentBuilder().apply {
                setEntityResolver(EMPTY_ENTITY_RESOLVER)
            }
        }
    }

    private val EMPTY_ENTITY_RESOLVER = EntityResolver { _, _ ->
        InputSource(StringReader(""))
    }

    fun parse(soapActionHeader: String?, bodyXml: String): SoapRequest {
        val headerAction = soapActionHeader
            ?.trim()
            ?.trim('"')
            ?.substringAfter('#', "")
            ?.takeIf { it.isNotBlank() }

        var parsedAction = headerAction.orEmpty()
        val args = mutableMapOf<String, String>()

        if (bodyXml.isNotBlank()) {
            validateMaxXmlDepth(bodyXml, MAX_XML_DEPTH)
            val builder = checkNotNull(documentBuilderLocal.get()) { "DocumentBuilder unavailable" }
            builder.reset()
            builder.setEntityResolver(EMPTY_ENTITY_RESOLVER)
            val document = builder.parse(InputSource(StringReader(bodyXml)))
            val root = document.documentElement

            val bodyElement = findFirstChildByLocalName(root, "Body")
            val actionElement = bodyElement?.let { firstElementChild(it) }
            if (actionElement != null) {
                val bodyAction = (actionElement.localName ?: actionElement.tagName.substringAfter(':')).trim()
                if (headerAction != null && bodyAction.isNotEmpty() && headerAction != bodyAction) {
                    throw SAXException("SOAPACTION '$headerAction' does not match body action '$bodyAction'")
                }
                if (parsedAction.isBlank()) {
                    parsedAction = bodyAction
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
        val safeService = XmlEscaper.escape(serviceType)
        val safeAction = XmlEscaper.escape(actionName)
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
  <s:Body>
    <u:${safeAction}Response xmlns:u="$safeService">
      $bodyContent
    </u:${safeAction}Response>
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
    private const val MAX_XML_DEPTH = 32

    internal fun validateMaxXmlDepth(xml: String, maxDepth: Int = MAX_XML_DEPTH) {
        var depth = 0
        var i = 0
        val len = xml.length
        while (i < len) {
            if (xml[i] != '<') {
                i++
                continue
            }
            if (i + 3 < len && xml[i + 1] == '!' && xml[i + 2] == '-' && xml[i + 3] == '-') {
                val end = xml.indexOf("-->", i + 4)
                if (end < 0) return
                i = end + 3
                continue
            }
            if (i + 8 < len && xml.startsWith("<![CDATA[", i)) {
                val end = xml.indexOf("]]>", i + 9)
                if (end < 0) return
                i = end + 3
                continue
            }
            if (i + 1 < len && (xml[i + 1] == '?' || xml[i + 1] == '!')) {
                val end = xml.indexOf('>', i + 2)
                if (end < 0) return
                i = end + 1
                continue
            }
            val isClosing = i + 1 < len && xml[i + 1] == '/'
            var j = if (isClosing) i + 2 else i + 1
            var quote: Char = '\u0000'
            var selfClosing = false
            while (j < len) {
                val ch = xml[j]
                if (quote != '\u0000') {
                    if (ch == quote) quote = '\u0000'
                } else {
                    if (ch == '"' || ch == '\'') {
                        quote = ch
                    } else if (ch == '>') {
                        var k = j - 1
                        while (k > i && xml[k].isWhitespace()) k--
                        selfClosing = !isClosing && k > i && xml[k] == '/'
                        break
                    }
                }
                j++
            }
            if (j >= len) return
            if (isClosing) {
                if (depth > 0) depth--
            } else if (!selfClosing) {
                depth++
                if (depth > maxDepth) {
                    throw SAXException("XML nesting depth exceeds limit ($maxDepth)")
                }
            }
            i = j + 1
        }
    }
}
