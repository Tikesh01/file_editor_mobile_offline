package com.editfile.offline

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt
import org.xmlpull.v1.XmlPullParser

enum class DocumentKind(val label: String, val mimeType: String, val editable: Boolean) {
    TEXT("Text", "text/plain", true),
    DOCX("Word document", "application/vnd.openxmlformats-officedocument.wordprocessingml.document", true),
    PPTX("PowerPoint presentation", "application/vnd.openxmlformats-officedocument.presentationml.presentation", true),
    PDF("PDF", "application/pdf", false),
    UNSUPPORTED("Unsupported", "application/octet-stream", false)
}

data class DocumentSession(
    val uri: Uri,
    val name: String,
    val kind: DocumentKind,
    val text: String = "",
    val packageCopy: File? = null
)

/**
 * Reads and writes only through Android content URIs. Office documents are ZIP packages,
 * so a local cache copy lets us write safely even when the user saves over the original file.
 */
class DocumentRepository(private val context: Context) {

    fun load(uri: Uri): DocumentSession {
        val name = displayName(uri)
        val kind = kindFor(name, context.contentResolver.getType(uri))
        return when (kind) {
            DocumentKind.TEXT -> DocumentSession(uri, name, kind, readText(uri))
            DocumentKind.DOCX, DocumentKind.PPTX -> {
                val copy = File.createTempFile("editfile_", ".${kind.name.lowercase()}", context.cacheDir)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(copy).use { output -> input.copyTo(output) }
                } ?: error("This file could not be opened.")
                DocumentSession(uri, name, kind, readOoxmlText(copy, kind), copy)
            }
            DocumentKind.PDF, DocumentKind.UNSUPPORTED -> DocumentSession(uri, name, kind)
        }
    }

    fun save(session: DocumentSession, editedText: String, destination: Uri) {
        val temporary = File.createTempFile("editfile_save_", ".tmp", context.cacheDir)
        try {
            when (session.kind) {
                DocumentKind.TEXT -> temporary.writeText(editedText, StandardCharsets.UTF_8)
                DocumentKind.DOCX, DocumentKind.PPTX -> writeUpdatedPackage(session, editedText, temporary)
                else -> error("This file type cannot be edited in this version.")
            }
            context.contentResolver.openOutputStream(destination, "wt")?.use { output ->
                FileInputStream(temporary).use { input -> input.copyTo(output) }
            } ?: error("The selected location cannot be written to.")
        } finally {
            temporary.delete()
        }
    }

    private fun displayName(uri: Uri): String {
        var result: String? = null
        val cursor: Cursor? = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        cursor?.use {
            if (it.moveToFirst()) result = it.getString(0)
        }
        return result ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Untitled"
    }

    private fun kindFor(name: String, mime: String?): DocumentKind {
        return when (name.substringAfterLast('.', "").lowercase()) {
            "txt", "text", "md", "csv", "log" -> DocumentKind.TEXT
            "docx" -> DocumentKind.DOCX
            "pptx" -> DocumentKind.PPTX
            "pdf" -> DocumentKind.PDF
            else -> when (mime) {
                "text/plain" -> DocumentKind.TEXT
                "application/pdf" -> DocumentKind.PDF
                else -> DocumentKind.UNSUPPORTED
            }
        }
    }

    private fun readText(uri: Uri): String {
        context.contentResolver.openInputStream(uri)?.use { input ->
            return input.bufferedReader(StandardCharsets.UTF_8).readText()
        }
        error("This text file could not be opened.")
    }

    private fun readOoxmlText(file: File, kind: DocumentKind): String {
        val parts = mutableListOf<String>()
        ZipInputStream(BufferedInputStream(FileInputStream(file))).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (isEditableXmlPart(entry.name, kind)) {
                    parts += extractText(zip, kind)
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return parts.joinToString("\n\n").trim()
    }

    private fun isEditableXmlPart(name: String, kind: DocumentKind): Boolean = when (kind) {
        DocumentKind.DOCX -> name == "word/document.xml"
        DocumentKind.PPTX -> name.matches(Regex("ppt/slides/slide[0-9]+\\.xml"))
        else -> false
    }

    private fun extractText(input: InputStream, kind: DocumentKind): String {
        val parser = Xml.newPullParser().apply { setInput(input, "UTF-8") }
        val builder = StringBuilder()
        var inTextNode = false
        while (parser.eventType != XmlPullParser.END_DOCUMENT) {
            when (parser.eventType) {
                XmlPullParser.START_TAG -> if (parser.name == "t") inTextNode = true
                XmlPullParser.TEXT -> if (inTextNode) builder.append(parser.text)
                XmlPullParser.END_TAG -> {
                    if (parser.name == "t") inTextNode = false
                    if (parser.name == "p") builder.append('\n')
                }
            }
            parser.next()
        }
        return builder.toString().trim()
    }

    private fun writeUpdatedPackage(session: DocumentSession, editedText: String, destination: File) {
        val source = requireNotNull(session.packageCopy) { "The original document is unavailable." }
        val node = if (session.kind == DocumentKind.DOCX) "w:t" else "a:t"
        val totals = countTextNodes(source, session.kind, node)
        val distributor = TextDistributor(editedText, totals.first, totals.second)
        ZipInputStream(BufferedInputStream(FileInputStream(source))).use { input ->
            ZipOutputStream(FileOutputStream(destination)).use { output ->
                var entry: ZipEntry? = input.nextEntry
                while (entry != null) {
                    val outputEntry = ZipEntry(entry.name).also { it.time = entry.time }
                    output.putNextEntry(outputEntry)
                    if (!entry.isDirectory && isEditableXmlPart(entry.name, session.kind)) {
                        val original = input.readBytes().toString(StandardCharsets.UTF_8)
                        output.write(replaceTextNodes(original, node, distributor).toByteArray(StandardCharsets.UTF_8))
                    } else if (!entry.isDirectory) {
                        input.copyTo(output)
                    }
                    output.closeEntry()
                    input.closeEntry()
                    entry = input.nextEntry
                }
            }
        }
    }

    private fun countTextNodes(source: File, kind: DocumentKind, nodeName: String): Pair<Int, Int> {
        var totalWeight = 0
        var count = 0
        val nodes = Regex("<$nodeName\\b[^>]*>(.*?)</$nodeName>", setOf(RegexOption.DOT_MATCHES_ALL))
        ZipInputStream(BufferedInputStream(FileInputStream(source))).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (!entry.isDirectory && isEditableXmlPart(entry.name, kind)) {
                    nodes.findAll(zip.readBytes().toString(StandardCharsets.UTF_8)).forEach {
                        totalWeight += stripTags(it.groupValues[1]).length.coerceAtLeast(1)
                        count++
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        require(count > 0) { "This document has no editable text." }
        return totalWeight to count
    }

    /** Keeps existing text runs and their formatting. New lines become spaces in this first editor. */
    private fun replaceTextNodes(xml: String, nodeName: String, distributor: TextDistributor): String {
        val nodes = Regex("(<$nodeName\\b[^>]*>)(.*?)(</$nodeName>)", setOf(RegexOption.DOT_MATCHES_ALL))
        return nodes.replace(xml) { match ->
            val replacement = distributor.next(stripTags(match.groupValues[2]).length.coerceAtLeast(1))
            match.groupValues[1] + escapeXml(replacement) + match.groupValues[3]
        }
    }

    private class TextDistributor(editedText: String, private val totalWeight: Int, private val nodeCount: Int) {
        private val content = editedText.replace(Regex("\\s+"), " ").trim()
        private var cursor = 0
        private var weightSoFar = 0
        private var nodesSoFar = 0

        fun next(weight: Int): String {
            weightSoFar += weight
            nodesSoFar++
            val end = if (nodesSoFar == nodeCount) content.length else {
                (content.length.toDouble() * weightSoFar / totalWeight).roundToInt().coerceIn(cursor, content.length)
            }
            return content.substring(cursor, end).also { cursor = end }
        }
    }

    private fun stripTags(value: String) = value.replace(Regex("<[^>]+>"), "")

    private fun escapeXml(value: String): String = buildString(value.length) {
        value.forEach { character ->
            append(
                when (character) {
                    '&' -> "&amp;"
                    '<' -> "&lt;"
                    '>' -> "&gt;"
                    '\"' -> "&quot;"
                    '\'' -> "&apos;"
                    else -> character
                }
            )
        }
    }
}
