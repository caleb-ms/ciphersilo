package com.calebms.ciphersilo.core.storage

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.time.Instant
import java.time.format.DateTimeFormatter
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

data class WebDavEntry(
    val href: String,
    val decodedPath: String,
    val isCollection: Boolean,
    val contentLength: Long,
    val etag: String?,
    val lastModifiedEpochMs: Long?
)

/**
 * XXE-safe WebDAV `PROPFIND` Multi-Status (HTTP 207) XML parser supporting default (`<response>`),
 * lowercase (`<d:response>`), uppercase (`<D:response>`), and arbitrary namespace prefixes.
 */
object WebDavXmlParser {

    fun parsePropfindMultiStatus(
        xml: String,
        requestPath: String
    ): List<WebDavEntry> {
        if (xml.isBlank()) return emptyList()
        val doc = parseDocument(xml)
        val normalizedRequestPath = normalizeComparablePath(requestPath)
        val entries = mutableListOf<WebDavEntry>()

        val responseElements = collectElementsByLocalName(doc.documentElement, "response")
        for (responseEl in responseElements) {
            val hrefRaw = firstChildText(responseEl, "href")?.trim() ?: continue
            val decodedPath = extractDecodedPathFromHref(hrefRaw)
            val normalizedEntryPath = normalizeComparablePath(decodedPath)

            // Ignore the queried directory entry itself so callers only see children.
            if (normalizedEntryPath == normalizedRequestPath) {
                continue
            }

            val propEl = selectBestPropElement(responseEl)
            val resourceTypeEl = propEl?.let { firstDescendantByLocalName(it, "resourcetype") }
            val isCollection = resourceTypeEl?.let {
                firstDescendantByLocalName(it, "collection") != null
            } ?: hrefRaw.endsWith('/')

            val contentLength = propEl
                ?.let { firstDescendantText(it, "getcontentlength") }
                ?.trim()
                ?.toLongOrNull()
                ?.coerceAtLeast(0L)
                ?: 0L

            val etag = propEl
                ?.let { firstDescendantText(it, "getetag") }
                ?.trim()
                ?.removePrefix("W/")
                ?.trim('"')
                ?.takeIf { it.isNotEmpty() }

            val lastModified = propEl
                ?.let { firstDescendantText(it, "getlastmodified") }
                ?.trim()
                ?.let(::parseDavDate)

            entries.add(
                WebDavEntry(
                    href = hrefRaw,
                    decodedPath = decodedPath,
                    isCollection = isCollection,
                    contentLength = contentLength,
                    etag = etag,
                    lastModifiedEpochMs = lastModified
                )
            )
        }
        return entries
    }

    /**
     * Converts a decoded WebDAV entry path back into a vault-relative key matching S3 layout
     * (e.g. `"/remote.php/dav/files/alice/CipherSilo/blobs/aa/file.enc"` with root
     * `"/remote.php/dav/files/alice/CipherSilo"` → `"blobs/aa/file.enc"`).
     */
    fun resolveRelativeVaultKey(decodedEntryPath: String, vaultRootPath: String): String? {
        val entryNorm = normalizeComparablePath(decodedEntryPath)
        val rootNorm = normalizeComparablePath(vaultRootPath)

        val relative = when {
            rootNorm == "/" -> entryNorm.removePrefix("/")
            entryNorm == rootNorm -> ""
            entryNorm.startsWith("$rootNorm/") -> entryNorm.removePrefix("$rootNorm/")
            else -> return null
        }
        return relative.trim('/').takeIf { it.isNotEmpty() }
    }

    internal fun extractDecodedPathFromHref(href: String): String {
        val pathPart = if (href.startsWith("http://", ignoreCase = true) ||
            href.startsWith("https://", ignoreCase = true)
        ) {
            href.toHttpUrlOrNull()?.encodedPath ?: href
        } else {
            href.substringBefore('?').substringBefore('#')
        }
        val decoded = WebDavUrlHelper.percentDecodePath(pathPart)
        return normalizeComparablePath(decoded)
    }

    internal fun normalizeComparablePath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        val withLeading = if (trimmed.startsWith('/')) trimmed else "/$trimmed"
        val collapsed = withLeading.replace(Regex("/+"), "/")
        return collapsed.trimEnd('/').ifEmpty { "/" }
    }

    private fun selectBestPropElement(responseEl: Element): Element? {
        val propStats = collectElementsByLocalName(responseEl, "propstat")
        if (propStats.isEmpty()) {
            return firstDescendantByLocalName(responseEl, "prop")
        }
        // Prefer the 2xx propstat when multiple propstat blocks exist (e.g. 200 OK + 404 Not Found).
        val okPropStat = propStats.firstOrNull { ps ->
            val status = firstDescendantText(ps, "status").orEmpty()
            status.contains(" 200") || status.contains(" 2")
        } ?: propStats.first()
        return firstDescendantByLocalName(okPropStat, "prop")
    }

    private fun collectElementsByLocalName(root: Element, localName: String): List<Element> {
        val matches = mutableListOf<Element>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) {
                val el = node as Element
                if (elementLocalName(el).equals(localName, ignoreCase = true)) {
                    matches.add(el)
                }
            }
        }
        // If root itself matches, include it only when no child matched.
        if (matches.isEmpty() && elementLocalName(root).equals(localName, ignoreCase = true)) {
            matches.add(root)
        }
        return matches
    }

    private fun firstDescendantByLocalName(root: Element, localName: String): Element? {
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) {
                val el = node as Element
                if (elementLocalName(el).equals(localName, ignoreCase = true)) {
                    return el
                }
                firstDescendantByLocalName(el, localName)?.let { return it }
            }
        }
        return null
    }

    private fun firstChildText(root: Element, localName: String): String? {
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            if (node.nodeType == Node.ELEMENT_NODE) {
                val el = node as Element
                if (elementLocalName(el).equals(localName, ignoreCase = true)) {
                    return el.textContent
                }
            }
        }
        return null
    }

    private fun firstDescendantText(root: Element, localName: String): String? =
        firstDescendantByLocalName(root, localName)?.textContent

    private fun elementLocalName(el: Element): String {
        val local = el.localName
        if (!local.isNullOrBlank()) return local
        return el.tagName.substringAfter(':')
    }

    private fun parseDavDate(value: String): Long? {
        runCatching {
            return DateTimeFormatter.RFC_1123_DATE_TIME.parse(value, Instant::from).toEpochMilli()
        }
        runCatching {
            return Instant.parse(value).toEpochMilli()
        }
        return null
    }

    private fun parseDocument(xml: String): Document {
        val upper = xml.uppercase()
        if (upper.contains("<!DOCTYPE") || upper.contains("<!ENTITY")) {
            throw IllegalArgumentException("XML DOCTYPE/ENTITY declarations are forbidden")
        }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            trySetFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            trySetFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            trySetFeature("http://xml.org/sax/features/external-general-entities", false)
            trySetFeature("http://xml.org/sax/features/external-parameter-entities", false)
            trySetFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            runCatching { isExpandEntityReferences = false }
        }
        return factory.newDocumentBuilder().parse(InputSource(StringReader(xml)))
    }

    private fun DocumentBuilderFactory.trySetFeature(name: String, value: Boolean) {
        try {
            setFeature(name, value)
        } catch (_: Throwable) {
            // Android's Expat/XMLPull-backed factory may not expose Apache-specific feature URIs.
        }
    }
}
