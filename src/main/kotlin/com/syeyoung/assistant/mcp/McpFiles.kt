package com.syeyoung.assistant.mcp

import com.syeyoung.assistant.common.servedSafely
import com.syeyoung.assistant.config.AppProperties
import com.syeyoung.assistant.drive.DriveIndex
import com.syeyoung.assistant.drive.DriveService
import com.syeyoung.assistant.drive.DriveTrash
import com.syeyoung.assistant.drive.WebDav
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferLimitException
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import reactor.core.publisher.Flux
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Instant
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The drive for ChatGPT, read only: what's in a folder, files found by name, and a file: a text file's
 * text as it is, anything else (PDFs, images, …) as a short-lived link ChatGPT opens itself. The API
 * doesn't take files apart; nothing here writes, moves or deletes; the trash isn't shown.
 */
@Component
class McpFiles(private val drive: DriveService, private val dav: WebDav, private val index: DriveIndex, private val links: FileLinks) {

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
        if (!isText(p)) {
            if (!dav.exists(p) || dav.isFolder(p)) return "No file \"$p\"."
            val link = links.link(p) ?: return "\"$p\" isn't a text file, and links to files aren't set up, so it can't be read here."
            return "\"$p\" isn't a text file. Open it here (the link works for ${links.lifetimeMinutes} minutes): $link"
        }
        val r = dav.get(p) ?: return "No file \"$p\"."
        val body = r.body ?: Flux.empty()
        val length = r.headers.getFirst(HttpHeaders.CONTENT_LENGTH)?.toLongOrNull()
        if (length != null && length > MAX_TEXT_BYTES) {
            body.doOnNext(DataBufferUtils::release).then().awaitSingleOrNull()
            return tooLarge(p)
        }
        val bytes = try {
            DataBufferUtils.join(body, MAX_TEXT_BYTES).awaitSingleOrNull()?.let { b ->
                ByteArray(b.readableByteCount()).also(b::read).also { DataBufferUtils.release(b) }
            } ?: ByteArray(0)
        } catch (_: DataBufferLimitException) {
            return tooLarge(p)
        }
        if (bytes.contains(0)) return links.link(p)?.let { "\"$p\" isn't really text. Open it here (the link works for ${links.lifetimeMinutes} minutes): $it" }
            ?: "\"$p\" isn't really text, so it can't be read here."
        return page(p, bytes.toString(Charsets.UTF_8), offset)
    }

    private fun tooLarge(p: String) = links.link(p)?.let { "\"$p\" is too large to read here. Open it here (the link works for ${links.lifetimeMinutes} minutes): $it" }
        ?: "\"$p\" is too large to read here (at most ${size(MAX_TEXT_BYTES.toLong())})."

    private fun requireEnabled() = check(drive.enabled) { "The drive isn't set up." }

    companion object {
        /** The most text read from one file. */
        const val MAX_TEXT_BYTES = 8 * 1024 * 1024
        /** The most text in one answer; more is read with offset. */
        const val PAGE_CHARS = 50_000

        private val TEXT = Regex(
            """\.(md|markdown|txt|text|tex|bib|sty|cls|csv|tsv|json|ya?ml|toml|xml|html?|css|js|ts|tsx|jsx|kt|kts|java|py|c|h|cpp|hpp|cc|rs|go|rb|sh|sql|r|m|ipynb|log|ini|cfg|conf)$""",
            RegexOption.IGNORE_CASE,
        )

        /** Whether [path] is read as text (by its name); everything else goes by link. */
        internal fun isText(path: String) = TEXT.containsMatchIn(path)

        /** A drive path without "..", leading slashes or empty parts. */
        internal fun safe(path: String): String {
            val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
            require(parts.none { it == ".." }) { "Bad path." }
            return parts.joinToString("/")
        }

        internal fun hidden(path: String) = path == DriveTrash.TRASH || path.startsWith(DriveTrash.TRASH + "/")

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

/**
 * Short-lived links to single drive files on the public host, for ChatGPT to open: the link names the
 * file and when it stops working, signed with a key that exists only in this process (a restart ends
 * every link). Nothing is stored; a link opens that one file and nothing else.
 */
@Component
class FileLinks(private val props: AppProperties, private val clock: Clock) {
    private val key = ByteArray(32).also(SecureRandom()::nextBytes)
    private val b64 = Base64.getUrlEncoder().withoutPadding()

    val lifetimeMinutes get() = props.drive.linkLifetime.toMinutes()

    /** A link to [path], or null when links aren't set up. */
    fun link(path: String): String? {
        val base = props.drive.linkUrl.trimEnd('/').ifEmpty { return null }
        val name = path.substringAfterLast('/')
        return "$base/api/v1/public/files/${token(path, clock.instant().plus(props.drive.linkLifetime))}/" +
            java.net.URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")
    }

    internal fun token(path: String, until: Instant): String {
        val claim = b64.encodeToString(path.toByteArray()) + "." + until.epochSecond
        return claim + "." + b64.encodeToString(sign(claim))
    }

    /** The path [token] opens, if it's ours and still good. */
    fun open(token: String): String? {
        val parts = token.split('.')
        if (parts.size != 3) return null
        val claim = parts[0] + "." + parts[1]
        val given = runCatching { Base64.getUrlDecoder().decode(parts[2]) }.getOrNull() ?: return null
        if (!MessageDigest.isEqual(sign(claim), given)) return null
        val until = parts[1].toLongOrNull() ?: return null
        if (clock.instant().epochSecond >= until) return null
        return runCatching { String(Base64.getUrlDecoder().decode(parts[0])) }.getOrNull()
    }

    private fun sign(claim: String) = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(claim.toByteArray())
}

/** Where a [FileLinks] link leads: the file, streamed from the drive, for as long as the link lasts. */
@RestController
@RequestMapping("/api/v1/public/files")
class FileLinkController(private val links: FileLinks, private val dav: WebDav, private val drive: DriveService) {
    @GetMapping("/{token}/{name}")
    suspend fun linkedFile(
        @PathVariable token: String,
        @PathVariable name: String,
        @RequestHeader(HttpHeaders.RANGE, required = false) range: String?,
    ): ResponseEntity<Flux<DataBuffer>> {
        val path = links.open(token)?.takeIf { drive.enabled && !McpFiles.hidden(it) }
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val r = dav.get(path, range) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
        val type = r.headers.contentType ?: MediaType.APPLICATION_OCTET_STREAM
        return ResponseEntity.status(r.statusCode).contentType(type)
            .servedSafely(type.toString(), path.substringAfterLast('/'))
            .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
            .header("X-Robots-Tag", "noindex")
            .header(HttpHeaders.ACCEPT_RANGES, "bytes")
            .apply {
                for (h in listOf(HttpHeaders.CONTENT_LENGTH, HttpHeaders.CONTENT_RANGE, HttpHeaders.LAST_MODIFIED)) {
                    r.headers.getFirst(h)?.let { header(h, it) }
                }
            }
            .body(r.body ?: Flux.empty())
    }
}
