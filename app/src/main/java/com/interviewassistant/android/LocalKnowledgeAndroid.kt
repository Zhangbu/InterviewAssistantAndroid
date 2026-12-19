package com.interviewassistant.android

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Actual PDFBox text extraction for all pages (no silent page-count truncation).
 * Kept separate from Android resource initialization so it can be exercised with real PDFBox
 * documents on the JVM in unit tests.
 */
internal object PdfBoxTextExtractor {
    fun extractPages(bytes: ByteArray): List<ParsedPdfPage> {
        PDDocument.load(bytes).use { document ->
            val pageCount = document.numberOfPages
            if (pageCount <= 0) return emptyList()
            val pages = ArrayList<ParsedPdfPage>()
            for (pageNumber in 1..pageCount) {
                val text = PDFTextStripper().apply {
                    sortByPosition = true
                    startPage = pageNumber
                    endPage = pageNumber
                }.getText(document)
                if (text.isNotBlank()) pages.add(ParsedPdfPage(pageNumber, text))
            }
            return pages
        }
    }
}

internal class AndroidKnowledgePdfExtractor(context: Context) : KnowledgePdfExtractor {
    private val appContext = context.applicationContext

    override fun extractPages(bytes: ByteArray): List<ParsedPdfPage> {
        PDFBoxResourceLoader.init(appContext)
        return PdfBoxTextExtractor.extractPages(bytes)
    }
}

internal object AndroidLocalFileReader {
    fun read(context: Context, uri: Uri): Pair<String, ByteArray> {
        val resolver = context.contentResolver
        val queriedName = try {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) {
            null
        }
        val mimeType = try {
            resolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        val resolvedName = resolveLocalImportFileName(
            displayName = queriedName,
            lastPathSegment = uri.lastPathSegment,
            mimeType = mimeType,
        ) ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "无法读取所选文件的文件名。")
        val displayName = truncateLocalFileName(resolvedName, KnowledgeTextLimits.MAX_DOCUMENT_TITLE_CHARS)
        val bytes = try {
            resolver.openInputStream(uri)?.use { input -> readLimited(input, KnowledgeTextLimits.MAX_LOCAL_FILE_BYTES) }
        } catch (error: KnowledgeImportException) {
            throw error
        } catch (_: SecurityException) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "无法读取所选文件，请重新选择文件。")
        } catch (_: Exception) {
            throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "读取本地文件失败，未导入。")
        } ?: throw KnowledgeImportException(KnowledgeImportFailure.INVALID_INPUT, "无法打开所选文件。")
        return displayName to bytes
    }

    private fun readLimited(input: InputStream, limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8_192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (output.size() + count > limit) {
                throw KnowledgeImportException(
                    KnowledgeImportFailure.TOO_LARGE,
                    "文件超过 ${limit / (1024 * 1024)} MB 限制。",
                )
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }
}
