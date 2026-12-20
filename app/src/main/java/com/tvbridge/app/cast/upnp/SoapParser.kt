package com.tvbridge.app.cast.upnp

import java.io.StringReader
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory

data class SoapRequest(
    val service: UpnpService,
    val action: String,
    val args: Map<String, String>,
)

object SoapParser {

    private data class ParsedBody(
        val service: UpnpService?,
        val action: String?,
        val args: Map<String, String>,
    )

    fun parse(soapActionHeader: String?, body: String): SoapRequest? = try {
        val headerRoute = soapActionHeader?.let { routeFromHeader(it) }
        val parsedBody = parseBody(body)
        when {
            headerRoute != null -> SoapRequest(
                service = headerRoute.first,
                action = headerRoute.second,
                args = parsedBody?.args ?: emptyMap(),
            )
            parsedBody?.service != null && parsedBody.action != null -> SoapRequest(
                service = parsedBody.service,
                action = parsedBody.action,
                args = parsedBody.args,
            )
            else -> null
        }
    } catch (_: XmlPullParserException) {
        null
    } catch (_: Exception) {
        null
    }

    private fun routeFromHeader(header: String): Pair<UpnpService, String>? {
        val cleaned = header.trim().trim('"')
        val idx = cleaned.lastIndexOf('#')
        if (idx <= 0) return null
        val service = UpnpService.fromUrn(cleaned.substring(0, idx)) ?: return null
        val action = cleaned.substring(idx + 1).trim()
        if (action.isEmpty()) return null
        return service to action
    }

    private fun parseBody(body: String): ParsedBody? {
        val xml = body.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (xml.isBlank()) return null
        val parser = newParser(xml)
        var inBody = false
        var actionDepth = -1
        var action: String? = null
        var service: UpnpService? = null
        val args = mutableMapOf<String, String>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            val evt = parser.eventType
            val name = parser.name ?: continue
            when {
                evt == XmlPullParser.START_TAG && name == "Body" -> inBody = true
                evt == XmlPullParser.END_TAG && name == "Body" -> break
                inBody && evt == XmlPullParser.START_TAG && action == null -> {
                    action = name.substringAfterLast(':')
                    service = UpnpService.fromUrn(parser.namespace)
                    actionDepth = parser.depth
                }
                inBody && evt == XmlPullParser.START_TAG && action != null &&
                    parser.depth == actionDepth + 1 -> {
                    args[name.substringAfterLast(':')] = captureArgText(parser)
                }
            }
        }
        return if (action != null) ParsedBody(service, action, args) else null
    }

    private fun captureArgText(parser: XmlPullParser): String {
        val depth = parser.depth
        val out = StringBuilder()
        val declared = mutableSetOf<String>()
        fun qualifiedName(): String {
            val prefix = parser.prefix
            val name = parser.name ?: return ""
            return if (!prefix.isNullOrEmpty()) "$prefix:$name" else name
        }
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.TEXT -> {
                    val text = parser.text
                    if (parser.depth > depth) {
                        out.append(XmlUtil.escape(text))
                    } else {
                        out.append(text)
                    }
                }
                XmlPullParser.START_TAG -> {
                    out.append('<').append(qualifiedName())
                    for (i in 0 until parser.getNamespaceCount(parser.depth)) {
                        val prefix = parser.getNamespacePrefix(i) ?: ""
                        val uri = parser.getNamespaceUri(i) ?: ""
                        if (declared.add("$prefix\u0000$uri")) {
                            out.append(" xmlns")
                            if (prefix.isNotEmpty()) out.append(':').append(prefix)
                            out.append("=\"").append(XmlUtil.escape(uri)).append('"')
                        }
                    }
                    for (i in 0 until parser.attributeCount) {
                        val attrPrefix = parser.getAttributePrefix(i)
                        val attrName = parser.getAttributeName(i)
                        val qualifiedAttr = if (!attrPrefix.isNullOrEmpty()) "$attrPrefix:$attrName" else attrName
                        out.append(' ').append(qualifiedAttr)
                            .append("=\"").append(XmlUtil.escape(parser.getAttributeValue(i))).append('"')
                    }
                    out.append('>')
                }
                XmlPullParser.END_TAG -> {
                    if (parser.depth == depth) return out.toString()
                    out.append("</").append(qualifiedName()).append('>')
                }
            }
        }
        return out.toString()
    }

    private fun newParser(xml: String): XmlPullParser {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(xml))
        return parser
    }
}

object DidlParser {

    fun extractManifestMime(metadata: String?, uri: String? = null, senderHost: String? = null): String? {
        if (metadata.isNullOrBlank()) return null
        return runCatching {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(metadata))
            var count = 0
            var onlyMime: String? = null
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && parser.name.substringAfter(':') == "res") {
                    val protocol = parser.getAttributeValue(null, "protocolInfo").orEmpty().split(':', limit=4)
                    val mime = MimeInference.manifestMime(protocol.getOrNull(2))
                    val resource = parser.nextText().trim()
                    if (uri != null && (resource == uri || com.tvbridge.app.cast.LoopbackUriRewriter.rewrite(resource, senderHost) == uri)) return mime
                    count++
                    onlyMime = mime
                }
            }
            onlyMime.takeIf { count == 1 }
        }.getOrNull()
    }

    fun extractTitle(metadata: String?): String? {
        if (metadata.isNullOrBlank()) return null
        return try {
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(StringReader(metadata))
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                if (parser.eventType == XmlPullParser.START_TAG && isDcTitle(parser)) {
                    val text = parser.nextText().trim()
                    if (text.isNotEmpty()) return text
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun isDcTitle(parser: XmlPullParser): Boolean {
        val raw = parser.name ?: return false
        val ns = parser.namespace ?: ""
        val nameMatches = raw == "title" || raw.endsWith(":title")
        return nameMatches && (ns.isEmpty() || ns.startsWith("http://purl.org/dc/"))
    }
}
