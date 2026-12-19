package com.syeyoung.assistant.mcp

import com.syeyoung.assistant.drive.DriveIndex
import com.syeyoung.assistant.drive.DriveService
import com.syeyoung.assistant.drive.DriveTrash
import com.syeyoung.assistant.drive.WebDav
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.withContext
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpHeaders
import org.springframework.stereotype.Component
import reactor.core.publisher.Flux

/**
 * The drive for ChatGPT, read only: what's in a folder, files found by name, and a file's text (text
 * files as they are, PDFs as their text). Nothing here writes, moves or deletes; the trash isn't shown.
 */
@Component
class McpFiles(private val drive: DriveService, private val dav: WebDav, private val index: DriveIndex) {

    suspend fun list(path: String): String {
        requireEnabled()
        val folder = safe(path).let { if (it.isEmpty()) "" else "$it/" }
        val entries = dav.list(folder) ?: return "No folder \"$folder\"."
        return entries.filter { !hidden(it.path) }.joinToString("\n") { e ->
            if (e.folder) e.path else "${e.path} · ${size(e.size)}" + (e.modified?.let { " · modified $it" } ?: "")
        }.ifEmpty { "\"$folder\" is empty." }
    }

    suspend fun find(query: String): String {
        requireEnabled()
        require(query.isNotBlank()) { "Give part of a file name." }
        return index.search(query, 30).filter { !hidden(it.path) }
            .joinToString("\n") { it.path + (it.modified?.let { m -> " · modified $m" } ?: "") }
            .ifEmpty { "No file has \"$query\" in its name." }
    }

    suspend fun read(path: String, offset: Int): String {
        requireEnabled()
        val p = safe(path)
        require(p.isNotEmpty() && !hidden(p)) { "Give a file's path." }
        val r = dav.get(p) ?: return "No file \"$p\"."
        val body = r.body ?: Flux.empty()
        val length = r.headers.getFirst(HttpHeaders.CONTENT_LENGTH)?.toLongOrNull()
        if (length != null && length > MAX_BYTES) {
            body.doOnNext(DataBufferUtils::release).then().awaitSingleOrNull()
            return "\"$p\" is ${size(length)}, too large to read here (at most ${size(MAX_BYTES.toLong())})."
        }
        val bytes = try {
            DataBufferUtils.join(body, MAX_BYTES).awaitSingleOrNull()?.let { b ->
                ByteArray(b.readableByteCount()).also(b::read).also { DataBufferUtils.release(b) }
            } ?: ByteArray(0)
        } catch (_: DataBufferLimitException) {
            return "\"$p\" is too large to read here (at most ${size(MAX_BYTES.toLong())})."
        }
        val text = withContext(Dispatchers.IO) { text(p, r.headers.contentType?.toString(), bytes) }
            ?: return "\"$p\" (${r.headers.contentType ?: "unknown type"}, ${size(bytes.size.toLong())}) isn't text or a PDF, so it can't be read here."
        return page(p, text, offset)
    }

    private fun requireEnabled() = check(drive.enabled) { "The drive isn't set up." }

    companion object {
        /** The most read from one file (lecture slides are often tens of MB). */
        const val MAX_BYTES = 64 * 1024 * 1024
        /** The most text in one answer; more is read with offset. */
        const val PAGE_CHARS = 50_000

        private val TEXT = Regex(
            """\.(md|markdown|txt|text|tex|bib|sty|cls|csv|tsv|json|ya?ml|toml|xml|html?|css|js|ts|tsx|jsx|kt|kts|java|py|c|h|cpp|hpp|cc|rs|go|rb|sh|sql|r|m|ipynb|log|ini|cfg|conf)$""",
            RegexOption.IGNORE_CASE,
        )

        /** A drive path without "..", leading slashes or empty parts. */
        internal fun safe(path: String): String {
            val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
            require(parts.none { it == ".." }) { "Bad path." }
            return parts.joinToString("/")
        }

        internal fun hidden(path: String) = path == DriveTrash.TRASH || path.startsWith(DriveTrash.TRASH + "/")

        /** A file's text: a text file decoded, a PDF's text page by page; null for anything else. */
        internal fun text(path: String, contentType: String?, bytes: ByteArray): String? {
            val type = contentType?.substringBefore(';')?.trim()?.lowercase()
            if (type == "application/pdf" || path.lowercase().endsWith(".pdf")) {
                return Loader.loadPDF(bytes).use { doc ->
                    val stripper = PDFTextStripper()
                    (1..doc.numberOfPages).joinToString("\n") { n ->
                        stripper.startPage = n
                        stripper.endPage = n
                        "--- page $n ---\n" + stripper.getText(doc).trim()
                    }
                }
            }
            val textual = type != null && (type.startsWith("text/") || type in setOf("application/json", "application/xml", "application/x-tex", "application/yaml", "application/x-yaml"))
            if (!textual && !TEXT.containsMatchIn(path)) return null
            if (bytes.contains(0)) return null
            return bytes.toString(Charsets.UTF_8)
        }

        /** Up to [PAGE_CHARS] of [text] from [offset], saying where the rest starts. */
        internal fun page(path: String, text: String, offset: Int): String {
            val from = offset.coerceIn(0, text.length)
            val to = minOf(text.length, from + PAGE_CHARS)
            val head = if (from == 0 && to == text.length) "" else "[$path: characters $from–$to of ${text.length}]\n"
            val tail = if (to < text.length) "\n[more: read again with offset $to]" else ""
            return head + text.substring(from, to) + tail
        }

        private fun size(bytes: Long) = when {
            bytes >= 1 shl 20 -> "%.1f MB".format(bytes / 1048576.0)
            bytes >= 1 shl 10 -> "%.0f KB".format(bytes / 1024.0)
            else -> "$bytes bytes"
        }
    }
}
