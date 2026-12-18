package com.interviewassistant.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Exercises the real bundled pdfbox-android runtime offline on generated PDF bytes:
 * all pages are extracted (no 80-page silent truncation) and corrupt PDFs fail explicitly.
 */
class PdfBoxTextExtractorTest {
    private fun minimalPdf(pageTexts: List<String>): ByteArray {
        val pagesCount = pageTexts.size
        val fontId = 3
        val firstPageId = 4
        val firstContentId = firstPageId + pagesCount
        val objects = LinkedHashMap<Int, String>()
        objects[1] = "<< /Type /Catalog /Pages 2 0 R >>"
        val kids = (0 until pagesCount).joinToString(" ") { "${firstPageId + it} 0 R" }
        objects[2] = "<< /Type /Pages /Kids [$kids] /Count $pagesCount >>"
        objects[fontId] = "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"
        pageTexts.forEachIndexed { index, text ->
            val pageId = firstPageId + index
            val contentId = firstContentId + index
            objects[pageId] = "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] " +
                "/Resources << /Font << /F1 $fontId 0 R >> >> /Contents $contentId 0 R >>"
            val escaped = text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
            val stream = "BT /F1 12 Tf 72 720 Td ($escaped) Tj ET"
            objects[contentId] = "<< /Length ${stream.toByteArray(Charsets.US_ASCII).size} >>\nstream\n$stream\nendstream"
        }
        val totalObjects = objects.keys.maxOrNull()!!
        val output = ByteArrayOutputStream()
        output.write("%PDF-1.4\n".toByteArray(Charsets.US_ASCII))
        val offsets = IntArray(totalObjects + 1)
        for (id in 1..totalObjects) {
            offsets[id] = output.size()
            output.write("$id 0 obj\n".toByteArray(Charsets.US_ASCII))
            output.write((objects[id] ?: "").toByteArray(Charsets.US_ASCII))
            output.write("\nendobj\n".toByteArray(Charsets.US_ASCII))
        }
        val xrefOffset = output.size()
        output.write("xref\n0 ${totalObjects + 1}\n".toByteArray(Charsets.US_ASCII))
        output.write("0000000000 65535 f \n".toByteArray(Charsets.US_ASCII))
        for (id in 1..totalObjects) {
            output.write(String.format("%010d 00000 n \n", offsets[id]).toByteArray(Charsets.US_ASCII))
        }
        output.write(
            "trailer\n<< /Size ${totalObjects + 1} /Root 1 0 R >>\nstartxref\n$xrefOffset\n%%EOF\n"
                .toByteArray(Charsets.US_ASCII),
        )
        return output.toByteArray()
    }

    @Test
    fun extractsAllPagesBeyondEightyPagesWithRealPdfBox() {
        val pageTexts = (1..95).map { index -> "Release009 page $index unique-token-$index" }
        val pages = PdfBoxTextExtractor.extractPages(minimalPdf(pageTexts))
        assertEquals(95, pages.size)
        assertEquals((1..95).toList(), pages.map { it.pageNumber })
        assertTrue(pages.first().text.contains("Release009 page 1 unique-token-1"))
        assertTrue(pages[80].text.contains("Release009 page 81 unique-token-81"))
        assertTrue(pages.last().text.contains("Release009 page 95 unique-token-95"))
    }

    @Test
    fun parsesTwoPagePdfThroughDocumentParser() {
        val bytes = minimalPdf(listOf("Hello PDFBox 123", "Second page text"))
        val parsed = KnowledgeDocumentParser.parseLocalFile(
            "real.pdf",
            bytes,
            object : KnowledgePdfExtractor {
                override fun extractPages(bytes: ByteArray): List<ParsedPdfPage> = PdfBoxTextExtractor.extractPages(bytes)
            },
        )
        assertEquals(KnowledgeSourceType.PDF, parsed.sourceType)
        assertEquals(2, parsed.content.sections.size)
        assertEquals(1, parsed.content.sections[0].page)
        assertTrue(parsed.content.sections[0].text.contains("Hello PDFBox 123"))
        assertEquals(2, parsed.content.sections[1].page)
        assertTrue(parsed.content.sections[1].text.contains("Second page text"))
        assertEquals("2", parsed.content.metadata["pageCount"])
    }

    @Test
    fun corruptPdfFailsExplicitlyWithNoPartialIndex() {
        val error = assertThrows(KnowledgeImportException::class.java) {
            KnowledgeDocumentParser.parseLocalFile(
                "broken.pdf",
                byteArrayOf(1, 2, 3, 4),
                object : KnowledgePdfExtractor {
                    override fun extractPages(bytes: ByteArray): List<ParsedPdfPage> = PdfBoxTextExtractor.extractPages(bytes)
                },
            )
        }
        assertFalse(error.message.isNullOrBlank())
        assertEquals(KnowledgeImportFailure.INVALID_INPUT, error.reason)
    }
}
