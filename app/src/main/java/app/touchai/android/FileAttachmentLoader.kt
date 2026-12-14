package app.touchai.android

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import app.touchai.core.openai.OpenAIFile
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val MAX_ATTACHMENT_FILE_BYTES: Long = 50L * 1024L * 1024L

internal object FileAttachmentLoader {
    fun isRasterImageMime(mimeType: String?): Boolean {
        val normalized = mimeType?.lowercase(Locale.ROOT)?.substringBefore(';')?.trim() ?: return false
        return normalized.startsWith("image/") && normalized != "image/svg+xml"
    }

    suspend fun load(context: Context, uri: Uri): OpenAIFile = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var displayName: String? = null
        var reportedSize: Long = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) displayName = cursor.getString(nameIndex)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) reportedSize = cursor.getLong(sizeIndex)
            }
        }
        if (reportedSize > MAX_ATTACHMENT_FILE_BYTES) {
            throw IOException("File is too large (max ${MAX_ATTACHMENT_FILE_BYTES / (1024 * 1024)} MB).")
        }
        val name = displayName?.trim()?.takeIf(String::isNotEmpty)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf(String::isNotBlank)
            ?: "attachment"
        val resolvedMime = resolveMimeType(resolver.getType(uri), name)
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val output = ByteArrayOutputStream(reportedSize.takeIf { it in 1..MAX_ATTACHMENT_FILE_BYTES }?.toInt() ?: 16_384)
            val buffer = ByteArray(16_384)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_ATTACHMENT_FILE_BYTES) {
                    throw IOException("File is too large (max ${MAX_ATTACHMENT_FILE_BYTES / (1024 * 1024)} MB).")
                }
                output.write(buffer, 0, read)
            }
            output.toByteArray()
        } ?: throw IOException("Could not open the selected file.")
        if (bytes.isEmpty()) throw IOException("The selected file is empty.")
        val finalMime = refineMimeTypeWithContent(resolvedMime, bytes)
        val dataUrl = "data:$finalMime;base64,${Base64.getEncoder().encodeToString(bytes)}"
        OpenAIFile(name = name, mimeType = finalMime, dataUrl = dataUrl, sizeBytes = bytes.size.toLong())
    }
}

internal fun resolveMimeType(providerMime: String?, fileName: String): String {
    val cleanProvider = providerMime?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT)
    if (!cleanProvider.isNullOrBlank() && cleanProvider != "application/octet-stream") return cleanProvider
    val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return when (ext) {
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "doc" -> "application/msword"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "xls" -> "application/vnd.ms-excel"
        "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
        "ppt" -> "application/vnd.ms-powerpoint"
        "odt" -> "application/vnd.oasis.opendocument.text"
        "ods" -> "application/vnd.oasis.opendocument.spreadsheet"
        "odp" -> "application/vnd.oasis.opendocument.presentation"
        "csv" -> "text/csv"
        "tsv" -> "text/tab-separated-values"
        "md", "markdown" -> "text/markdown"
        "html", "htm" -> "text/html"
        "json" -> "application/json"
        "xml" -> "application/xml"
        "txt", "log", "yaml", "yml", "toml", "ini", "cfg", "env",
        "kt", "kts", "java", "py", "js", "mjs", "cjs", "ts", "tsx", "jsx",
        "c", "h", "cpp", "hpp", "cc", "rs", "go", "rb", "php", "swift",
        "sh", "bash", "zsh", "sql", "css", "scss", "gradle" -> "text/plain"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "m4a" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "aac" -> "audio/aac"
        "mp4" -> "video/mp4"
        "mov" -> "video/quicktime"
        "webm" -> "video/webm"
        "mkv" -> "video/x-matroska"
        "zip" -> "application/zip"
        else -> cleanProvider?.takeIf(String::isNotBlank) ?: "application/octet-stream"
    }
}

internal fun refineMimeTypeWithContent(mimeType: String, bytes: ByteArray): String {
    val normalized = mimeType.lowercase(Locale.ROOT)
    if (isDirectlySupportedDocumentOrMediaMime(normalized)) return normalized
    return if (looksLikeUtf8Text(bytes)) "text/plain" else normalized
}

private fun isDirectlySupportedDocumentOrMediaMime(mime: String): Boolean =
    mime == "application/pdf" ||
        mime == "application/json" ||
        mime == "application/xml" ||
        mime.startsWith("text/") ||
        mime.startsWith("audio/") ||
        mime.startsWith("video/") ||
        mime.startsWith("image/") ||
        mime == "application/msword" ||
        mime == "application/vnd.ms-excel" ||
        mime == "application/vnd.ms-powerpoint" ||
        mime.startsWith("application/vnd.openxmlformats-officedocument.") ||
        mime.startsWith("application/vnd.oasis.opendocument.")

private fun looksLikeUtf8Text(bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    val sampleSize = minOf(bytes.size, 8192)
    var controlCount = 0
    for (i in 0 until sampleSize) {
        val b = bytes[i].toInt() and 0xFF
        if (b == 0) return false
        if (b < 0x20 && b != 0x09 && b != 0x0A && b != 0x0D && b != 0x0C) controlCount++
    }
    if (controlCount > sampleSize / 20) return false
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    // Trim up to 3 trailing bytes if sampleSize sliced mid-multibyte UTF-8 sequence.
    val end = if (sampleSize == bytes.size) sampleSize else {
        var idx = sampleSize
        while (idx > 0 && (bytes[idx - 1].toInt() and 0xC0) == 0x80) idx--
        if (idx > 0 && (bytes[idx - 1].toInt() and 0x80) != 0) idx - 1 else sampleSize
    }
    if (end <= 0) return false
    return try {
        decoder.decode(ByteBuffer.wrap(bytes, 0, end))
        true
    } catch (_: Exception) {
        false
    }
}

internal fun fileTypeBadge(file: OpenAIFile): String {
    val ext = file.name.substringAfterLast('.', "").trim().uppercase(Locale.ROOT)
    if (ext.length in 1..5 && ext.all { it.isLetterOrDigit() }) return ext
    val mime = file.mimeType.lowercase(Locale.ROOT)
    return when {
        mime == "application/pdf" -> "PDF"
        mime.startsWith("audio/") -> "AUDIO"
        mime.startsWith("video/") -> "VIDEO"
        mime.startsWith("text/") -> "TEXT"
        else -> "FILE"
    }
}
