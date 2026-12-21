package com.calebms.ciphersilo.core.storage

import com.calebms.ciphersilo.core.model.CompletedPart
import com.calebms.ciphersilo.core.model.ObjectListPage
import com.calebms.ciphersilo.core.model.ObjectMetadata
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.time.Instant
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/**
 * XXE-safe S3 XML parser and serializer for ListObjectsV2, Multipart Upload, DeleteObjects, and errors.
 */
object S3XmlParser {
    fun parseListObjectsV2(xml: String): ObjectListPage {
        val doc = parseDocument(xml)
        val contents = doc.getElementsByTagName("Contents")
        val objects = ArrayList<ObjectMetadata>(contents.length)

        for (i in 0 until contents.length) {
            val node = contents.item(i) as? Element ?: continue
            val key = childText(node, "Key") ?: continue
            val size = childText(node, "Size")?.toLongOrNull() ?: 0L
            val etag = childText(node, "ETag")?.trim('"')
            val lastModified = childText(node, "LastModified")?.let { parseIsoInstant(it) }
            objects.add(
                ObjectMetadata(
                    key = key,
                    contentLength = size,
                    etag = etag,
                    lastModifiedEpochMs = lastModified
                )
            )
        }

        val isTruncated = childText(doc.documentElement, "IsTruncated")
            ?.equals("true", ignoreCase = true) == true
        val nextToken = childText(doc.documentElement, "NextContinuationToken")
            ?.takeIf { it.isNotEmpty() }

        return ObjectListPage(
            objects = objects,
            nextContinuationToken = nextToken,
            isTruncated = isTruncated
        )
    }

    fun parseInitiateMultipartUpload(xml: String): String {
        val doc = parseDocument(xml)
        return childText(doc.documentElement, "UploadId")
            ?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("Missing UploadId in InitiateMultipartUpload response")
    }

    fun parseCompleteMultipartUpload(xml: String): String? {
        val doc = parseDocument(xml)
        return childText(doc.documentElement, "ETag")?.trim('"')
    }

    fun parseDeleteResult(xml: String): List<String> {
        val doc = parseDocument(xml)
        val deletedNodes = doc.getElementsByTagName("Deleted")
        val deletedKeys = ArrayList<String>(deletedNodes.length)
        for (i in 0 until deletedNodes.length) {
            val elem = deletedNodes.item(i) as? Element ?: continue
            val key = childText(elem, "Key") ?: continue
            deletedKeys.add(key)
        }
        return deletedKeys
    }

    fun parseError(xml: String): Pair<String?, String?> {
        return try {
            val doc = parseDocument(xml)
            val root = doc.documentElement
            childText(root, "Code") to childText(root, "Message")
        } catch (_: Throwable) {
            null to null
        }
    }

    fun buildCompleteMultipartUploadXml(parts: List<CompletedPart>): ByteArray {
        val sorted = parts.sortedBy { it.partNumber }
        val xml = buildString {
            append("<CompleteMultipartUpload>")
            for (part in sorted) {
                val cleanEtag = part.etag.trim('"')
                append("<Part>")
                append("<PartNumber>").append(part.partNumber).append("</PartNumber>")
                append("<ETag>\"").append(escapeXml(cleanEtag)).append("\"</ETag>")
                append("</Part>")
            }
            append("</CompleteMultipartUpload>")
        }
        return xml.toByteArray(StandardCharsets.UTF_8)
    }

    fun buildDeleteObjectsXml(keys: List<String>): ByteArray {
        val xml = buildString {
            append("<Delete><Quiet>false</Quiet>")
            for (key in keys) {
                append("<Object><Key>").append(escapeXml(key)).append("</Key></Object>")
            }
            append("</Delete>")
        }
        return xml.toByteArray(StandardCharsets.UTF_8)
    }

    private fun parseDocument(xml: String): Document {
        val upper = xml.uppercase()
        if (upper.contains("<!DOCTYPE") || upper.contains("<!ENTITY")) {
            throw IllegalArgumentException("XML DOCTYPE/ENTITY declarations are forbidden")
        }
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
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

    private fun childText(parent: Element, tagName: String): String? {
        val nodes = parent.getElementsByTagName(tagName)
        if (nodes.length == 0) return null
        return nodes.item(0)?.textContent
    }

    private fun parseIsoInstant(value: String): Long? = try {
        Instant.parse(value).toEpochMilli()
    } catch (_: Throwable) {
        null
    }

    private fun escapeXml(input: String): String = buildString(input.length) {
        for (ch in input) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }
}
