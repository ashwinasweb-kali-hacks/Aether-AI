package com.aether.ai.documents

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.text.Html
import android.util.Xml
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.ZipFile

internal data class Section(val locator: String, val text: String, val page: Int = 0)
internal data class ParsedDocument(val sections: List<Section>, val pages: Int = 0)

internal class DocumentParser(private val context: Context) {
    suspend fun parse(file: File, extension: String): ParsedDocument = when (extension) {
        "pdf" -> pdf(file)
        "docx", "xlsx", "pptx" -> office(file, extension)
        "txt", "md", "markdown", "csv", "json", "html", "htm" -> {
            require(file.length() <= 3_000_000) { "Text files are limited to 3 MB." }
            val text = file.readText().trimStart('\uFEFF')
            require('\u0000' !in text && '\uFFFD' !in text) { "Expected a UTF-8 text file." }
            val extracted = if (extension in setOf("html", "htm")) {
                Html.fromHtml(text.replace(Regex("(?is)<(script|style)\\b[^>]*>.*?</\\1\\s*>"), ""),
                    Html.FROM_HTML_MODE_LEGACY).toString()
            } else text
            ParsedDocument(listOf(Section("Text", extracted)))
        }
        else -> throw IllegalArgumentException("Unsupported document type.")
    }

    private suspend fun pdf(file: File): ParsedDocument {
        PDFBoxResourceLoader.init(context)
        val scratch = MemoryUsageSetting.setupMixed(12L * 1024 * 1024, 180L * 1024 * 1024)
            .setTempDir(context.cacheDir)
        return PDDocument.load(file, scratch).use { document ->
            require(document.numberOfPages in 1..400) { "PDFs are limited to 400 pages." }
            require(document.currentAccessPermission.canExtractContent()) { "This PDF blocks text extraction." }
            val stripper = PDFTextStripper().apply { sortByPosition = true }
            val sections = ArrayList<Section>()
            var remaining = 3_000_000
            for (page in 1..document.numberOfPages) {
                currentCoroutineContext().ensureActive()
                stripper.startPage = page
                stripper.endPage = page
                val text = stripper.getText(document).trim()
                require(text.length <= remaining) { "PDF exceeds the indexing limit." }
                remaining -= text.length
                sections += Section("Page $page", text, page)
            }
            ParsedDocument(sections, document.numberOfPages)
        }
    }

    fun renderPage(file: File, page: Int, maxDimension: Int): Bitmap? =
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            PdfRenderer(descriptor).use { renderer ->
                if (page !in 1..renderer.pageCount) return null
                renderer.openPage(page - 1).use { source ->
                    val ratio = maxDimension.toFloat() / maxOf(source.width, source.height)
                    val bitmap = Bitmap.createBitmap((source.width * ratio).toInt().coerceAtLeast(1),
                        (source.height * ratio).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(Color.WHITE)
                    source.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bitmap
                }
            }
        }

    suspend fun embeddedGraphics(file: File, limit: Int): List<Pair<String, Bitmap>> {
        if (limit <= 0 || file.extension !in setOf("docx", "xlsx", "pptx")) return emptyList()
        return ZipFile(file).use { zip ->
            val results = ArrayList<Pair<String, Bitmap>>()
            val candidates = zip.entries().asSequence().filter {
                it.name.matches(Regex("(word|xl|ppt)/media/[^/]+\\.(?:png|jpe?g|webp)", RegexOption.IGNORE_CASE)) &&
                    it.size in 1..5_000_000
            }.take(16).toList()
            for (entry in candidates) {
                currentCoroutineContext().ensureActive()
                if (results.size >= limit) break
                try {
                    val data = ByteArray(entry.size.toInt())
                    zip.getInputStream(entry).use { stream ->
                        java.io.DataInputStream(stream).readFully(data)
                        require(stream.read() == -1) { "Embedded graphic exceeds its declared size." }
                    }
                    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ ->
                        val size = info.size
                        val scale = (704f / maxOf(size.width, size.height)).coerceAtMost(1f)
                        decoder.setTargetSize((size.width * scale).toInt().coerceAtLeast(1), (size.height * scale).toInt().coerceAtLeast(1))
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                    results += entry.name.substringAfterLast('/') to bitmap
                } catch (_: java.io.IOException) {
                    continue
                } catch (_: IllegalArgumentException) {
                    continue
                }
            }
            results
        }
    }

    private suspend fun office(file: File, extension: String): ParsedDocument = ZipFile(file).use { zip ->
        val pattern = when (extension) {
            "docx" -> Regex("word/document\\.xml")
            "xlsx" -> Regex("xl/worksheets/sheet[0-9]+\\.xml")
            else -> Regex("ppt/slides/slide[0-9]+\\.xml")
        }
        val parts = zip.entries().asSequence().filter { pattern.matches(it.name) }
            .sortedBy { it.name.substringAfterLast('/').filter(Char::isDigit).toIntOrNull() ?: 0 }.toList()
        require(parts.isNotEmpty() && parts.size <= 200) { "Invalid or oversized Office document." }
        val shared = if (extension == "xlsx") xml(zip, "xl/sharedStrings.xml")?.let { parser ->
            parser.use {
                val strings = ArrayList<String>()
                val value = StringBuilder()
                walk(it.parser) { event, node ->
                    if (event == XmlPullParser.TEXT) value.append(node.text)
                    if (event == XmlPullParser.END_TAG && node.name == "si") {
                        strings += value.toString().trim()
                        value.clear()
                    }
                }
                strings
            }
        }.orEmpty() else emptyList()
        val sheetNames = if (extension == "xlsx") xml(zip, "xl/workbook.xml")?.use { input ->
            buildList {
                walk(input.parser) { event, node ->
                    if (event == XmlPullParser.START_TAG && node.name == "sheet") add(node.getAttributeValue(null, "name").orEmpty())
                }
            }
        }.orEmpty() else emptyList()
        var remaining = 3_000_000
        val sections = ArrayList<Section>()
        for ((index, entry) in parts.withIndex()) {
            currentCoroutineContext().ensureActive()
            val locator = when (extension) {
                "docx" -> "Document"
                "xlsx" -> sheetNames.getOrNull(index)?.takeIf(String::isNotBlank)?.let { "Sheet $it" } ?: "Sheet ${index + 1}"
                else -> "Slide ${index + 1}"
            }
            val content = requireNotNull(xml(zip, entry.name)).use { input ->
                readOfficePart(input.parser, extension, shared, remaining)
            }
            remaining -= content.length
            sections += Section(locator, content)
        }
        ParsedDocument(sections)
    }

    private fun readOfficePart(parser: XmlPullParser, extension: String, shared: List<String>, limit: Int): String {
        val out = StringBuilder()
        var cellType: String? = null
        var cellRef: String? = null
        var row = false
        var inCell = false
        walk(parser) { event, node ->
            val tag = node.name
            if (event == XmlPullParser.START_TAG && extension == "xlsx") {
                when (tag) {
                    "row" -> row = true
                    "c" -> {
                        cellType = node.getAttributeValue(null, "t")
                        cellRef = node.getAttributeValue(null, "r")
                        inCell = true
                    }
                }
            }
            if (event == XmlPullParser.START_TAG && extension == "docx" && tag == "pStyle") {
                val style = (0 until node.attributeCount).firstOrNull { node.getAttributeName(it) == "val" }
                    ?.let(node::getAttributeValue).orEmpty()
                if (style.startsWith("Heading", ignoreCase = true)) out.append("\n## ")
            }
            if (event == XmlPullParser.START_TAG && (tag == "v" || tag == "t" || (extension == "xlsx" && tag == "f")) &&
                (extension != "xlsx" || row && inCell)) {
                val value = node.nextText()
                if (extension == "xlsx") {
                    cellRef?.let { out.append(it).append('='); cellRef = null }
                    when {
                        tag == "f" -> out.append("formula ").append(value).append("; cached value ")
                        cellType == "s" -> out.append(value.toIntOrNull()?.let(shared::getOrNull).orEmpty())
                        else -> out.append(value)
                    }
                } else out.append(value)
            }
            if (event == XmlPullParser.END_TAG) when (tag) {
                "c" -> if (inCell) { out.append('\t'); inCell = false }
                "row" -> { out.append('\n'); row = false }
                "tc" -> out.append('\t')
                "tr", "p" -> out.append('\n')
            }
            require(out.length <= limit) { "Office document exceeds the indexing limit." }
        }
        return out.toString().trim()
    }

    private class XmlEntry(val parser: XmlPullParser, private val stream: InputStream) : AutoCloseable {
        override fun close() = stream.close()
    }

    private fun xml(zip: ZipFile, name: String): XmlEntry? {
        val entry = zip.getEntry(name) ?: return null
        require(entry.size in 0..8_000_000) { "An Office section exceeds the size limit." }
        val stream = object : FilterInputStream(zip.getInputStream(entry)) {
            private var remaining = 8_000_000
            override fun read(): Int = super.read().also { if (it >= 0) decrease(1) }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, length).also { if (it > 0) decrease(it) }
            private fun decrease(bytes: Int) {
                remaining -= bytes
                require(remaining >= 0) { "An Office section exceeds the size limit." }
            }
        }
        return try {
            XmlEntry(Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                setInput(stream, null)
            }, stream)
        } catch (e: Exception) {
            stream.close()
            throw e
        }
    }

    private inline fun walk(parser: XmlPullParser, visit: (Int, XmlPullParser) -> Unit) {
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            visit(event, parser)
            event = parser.next()
        }
    }
}
