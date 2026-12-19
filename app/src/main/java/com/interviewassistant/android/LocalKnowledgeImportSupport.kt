package com.interviewassistant.android

import java.util.Locale

/**
 * Pure helpers around local file picking and file-name resolution. Kept free of Android
 * framework types so the behavior can be exercised by offline JVM unit tests.
 */

/**
 * System document pickers on some Android vendors map `.md` (and other supported formats) to
 * non-standard or unknown MIME types. Passing a narrow allow-list makes those files greyed out
 * or silently unselectable, so the picker accepts any file and the parser enforces the format
 * contract (PDF/DOCX/TXT/MD/JSON; legacy .doc is rejected explicitly).
 */
internal const val LOCAL_FILE_PICKER_MIME = "*/*"

internal fun localFilePickerMimeTypes(): Array<String> = arrayOf(LOCAL_FILE_PICKER_MIME)

/**
 * Resolves which library should receive the file returned by the system picker.
 * Order: pending library saved before launching -> current target library -> first library.
 * Returns null when no library exists (for example, the pending target was deleted).
 */
internal fun resolveImportTargetLibraryId(
    pendingLibraryId: String?,
    targetLibraryId: String?,
    libraries: List<KnowledgeLibrary>,
): String? {
    val pending = pendingLibraryId?.trim().orEmpty()
    if (pending.isNotEmpty() && libraries.any { it.id == pending }) return pending
    val target = targetLibraryId?.trim().orEmpty()
    if (target.isNotEmpty() && libraries.any { it.id == target }) return target
    return libraries.firstOrNull()?.id
}

/**
 * Infers a file extension from the MIME type reported by ContentResolver when the provider's
 * display name has no extension. Explicit extensions on the display name always win.
 */
internal fun inferLocalImportExtensionFromMimeType(mimeType: String?): String? {
    val normalized = mimeType
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase(Locale.ROOT)
        .orEmpty()
    if (normalized.isEmpty()) return null
    return when (normalized) {
        "text/markdown",
        "text/x-markdown",
        "text/x-web-markdown",
        "application/x-markdown",
        "application/markdown",
        "text/md",
        -> "md"
        "text/plain" -> "txt"
        "application/pdf" -> "pdf"
        "application/json", "text/json" -> "json"
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "docx"
        // Keep the legacy extension so the parser rejects it with its explicit .doc message.
        "application/msword" -> "doc"
        else -> null
    }
}

/**
 * Resolves the display file name for a picked URI. A provider may return a DISPLAY_NAME without
 * any suffix (common for files forwarded by chat apps or some vendor file managers); in that case
 * the MIME type supplies the extension. Explicit extensions are never overridden, so unsupported
 * names such as `.doc` are still rejected by the parser.
 */
internal fun resolveLocalImportFileName(
    displayName: String?,
    lastPathSegment: String?,
    mimeType: String?,
): String? {
    val candidate = sanitizeLocalFileName(displayName)
        ?: sanitizeLocalFileName(lastPathSegment)
        ?: return null
    val explicitExtension = candidate.substringAfterLast('.', "")
    if (explicitExtension.isNotBlank()) return candidate
    val inferred = inferLocalImportExtensionFromMimeType(mimeType) ?: return candidate
    val base = candidate.trimEnd('.').ifBlank { candidate }
    return "$base.$inferred"
}

/**
 * Truncates an over-long resolved file name while preserving its extension so format detection
 * still works after the title-length limit is applied.
 */
internal fun truncateLocalFileName(fileName: String, maxChars: Int): String {
    if (maxChars <= 0) return ""
    if (fileName.length <= maxChars) return fileName
    val extension = fileName.substringAfterLast('.', "")
    if (extension.isBlank() || extension.length + 1 >= maxChars) return fileName.take(maxChars)
    val base = fileName.substringBeforeLast('.')
    val allowedBase = maxChars - extension.length - 1
    return base.take(allowedBase) + "." + extension
}

private fun sanitizeLocalFileName(raw: String?): String? =
    raw?.trim()
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.trim()
        ?.takeIf(String::isNotBlank)
