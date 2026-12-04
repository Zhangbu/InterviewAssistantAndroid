package com.interviewassistant.android

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

internal data class ResumeDocument(
    val id: String,
    val name: String,
    val text: String,
    val aiSummary: String = "",
)

internal object ResumeImporter {
    fun read(context: Context, uri: Uri): ResumeDocument {
        val resolver = context.contentResolver
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: error("无法读取文件名")
        val bytes = resolver.openInputStream(uri)?.use { readLimited(it, 15 * 1024 * 1024) }
            ?: error("无法打开简历文件")
        val content = when (name.substringAfterLast('.', "").lowercase()) {
            "pdf" -> {
                PDFBoxResourceLoader.init(context.applicationContext)
                PDDocument.load(bytes).use { document ->
                    val text = PDFTextStripper().apply {
                        sortByPosition = true
                        endPage = 30
                    }.getText(document)
                    val links = document.pages.asSequence().take(30).flatMap { page ->
                        page.annotations.asSequence().filterIsInstance<PDAnnotationLink>()
                            .mapNotNull { (it.action as? PDActionURI)?.uri }
                    }.toList()
                    appendDocumentLinks(text, links)
                }
            }
            "docx" -> readWord(bytes)
            "txt", "md", "markdown" -> decodeText(bytes)
            else -> error("请选择 PDF、DOCX、TXT 或 Markdown 简历")
        }.trim()
        check(content.isNotBlank()) { "没有提取到正文。扫描版 PDF 请先转成可复制文字的文件。" }
        return ResumeDocument(UUID.randomUUID().toString(), name, content.take(20_000))
    }

    private fun decodeText(bytes: ByteArray): String {
        val utf16 = bytes.size >= 2 &&
            ((bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) ||
                (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()))
        return (if (utf16) bytes.toString(Charsets.UTF_16) else bytes.toString(Charsets.UTF_8))
            .removePrefix("\uFEFF")
    }

    private fun readWord(bytes: ByteArray): String = ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        var text: String? = null
        var links: List<String>? = null
        while (true) {
            val entry = zip.nextEntry ?: break
            when (entry.name) {
                "word/document.xml" -> text = readWordBody(readLimited(zip, 5 * 1024 * 1024))
                "word/_rels/document.xml.rels" -> {
                    val xml = Xml.newPullParser()
                    xml.setInput(ByteArrayInputStream(readLimited(zip, 1024 * 1024)), null)
                    links = buildList {
                        while (xml.eventType != XmlPullParser.END_DOCUMENT) {
                            if (xml.eventType == XmlPullParser.START_TAG && xml.name == "Relationship" &&
                                xml.getAttributeValue(null, "Type")?.endsWith("/hyperlink") == true) {
                                xml.getAttributeValue(null, "Target")?.let(::add)
                            }
                            xml.next()
                        }
                    }
                }
            }
            if (text != null && links != null) break
        }
        appendDocumentLinks(text ?: error("DOCX 文件缺少正文"), links.orEmpty())
    }

    private fun readWordBody(bytes: ByteArray): String {
        val xml = Xml.newPullParser()
        xml.setInput(ByteArrayInputStream(bytes), null)
        return buildString {
            while (xml.eventType != XmlPullParser.END_DOCUMENT && length < 20_000) {
                if (xml.namespace == "http://schemas.openxmlformats.org/wordprocessingml/2006/main" ||
                    xml.namespace == "http://purl.oclc.org/ooxml/wordprocessingml/main") {
                    when {
                        xml.eventType == XmlPullParser.START_TAG && xml.name == "t" -> append(xml.nextText())
                        xml.eventType == XmlPullParser.START_TAG && xml.name == "tab" -> append('\t')
                        xml.eventType == XmlPullParser.START_TAG && xml.name == "br" -> append('\n')
                        xml.eventType == XmlPullParser.END_TAG && xml.name == "p" -> append('\n')
                    }
                }
                xml.next()
            }
        }
    }

    private fun appendDocumentLinks(text: String, links: List<String>): String {
        if (text.isBlank()) return text
        val extra = links.asSequence().map(String::trim)
            .filter { it.startsWith("https://") || it.startsWith("http://") }
            .filterNot { text.contains(it) }.distinct().take(20).toList()
        return if (extra.isEmpty()) text else text.take(16_000) + "\n\nLinks:\n" + extra.joinToString("\n")
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val data = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(data.size() + count <= limit) { "简历文件过大，请压缩后重试" }
            data.write(buffer, 0, count)
        }
        return data.toByteArray()
    }
}
