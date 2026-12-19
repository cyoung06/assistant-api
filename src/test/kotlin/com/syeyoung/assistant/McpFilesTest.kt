package com.syeyoung.assistant

import com.syeyoung.assistant.config.AppProperties
import com.syeyoung.assistant.mcp.FileLinks
import com.syeyoung.assistant.mcp.McpFiles
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/** What ChatGPT gets from a drive file: text files as text (in parts), anything else as a short-lived link. */
class McpFilesTest {
    private class MovableClock(var now: Instant) : Clock() {
        override fun getZone() = ZoneOffset.UTC
        override fun withZone(zone: java.time.ZoneId?) = this
        override fun instant() = now
    }

    private val clock = MovableClock(Instant.parse("2026-12-20T00:00:00Z"))
    private fun links(url: String = "https://assistant.example") =
        FileLinks(AppProperties(drive = AppProperties.Drive(linkUrl = url, linkLifetime = Duration.ofMinutes(10))), clock)

    @Test
    fun `text files are read as text, everything else goes by link`() {
        assertThat(McpFiles.isText("Projects/확률/Notes/hw3.md")).isTrue()
        assertThat(McpFiles.isText("a/report.TEX")).isTrue()
        assertThat(McpFiles.isText("a/week 1.pdf")).isFalse()
        assertThat(McpFiles.isText("a/photo.jpg")).isFalse()
    }

    @Test
    fun `a link opens its one file until it expires, and nothing forged or changed opens anything`() {
        val links = links()
        val link = links.link("Projects/확률/Course files/week 1.pdf")!!
        assertThat(link).startsWith("https://assistant.example/api/v1/public/files/").endsWith("/week%201.pdf")
        val token = link.removePrefix("https://assistant.example/api/v1/public/files/").substringBefore('/')
        assertThat(links.open(token)).isEqualTo("Projects/확률/Course files/week 1.pdf")

        // Another file's path with this signature, a changed expiry, another process's key: nothing.
        val (path, until, sig) = token.split('.')
        val other = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString("Projects/secret.pdf".toByteArray())
        assertThat(links.open("$other.$until.$sig")).isNull()
        assertThat(links.open("$path.${until.toLong() + 3600}.$sig")).isNull()
        assertThat(links().open(token)).isNull()
        assertThat(links.open("garbage")).isNull()

        clock.now = clock.now.plus(Duration.ofMinutes(10))
        assertThat(links.open(token)).isNull()
    }

    @Test
    fun `without a public URL there are no links`() {
        assertThat(links(url = "").link("a/b.pdf")).isNull()
    }

    @Test
    fun `long text comes in parts, each saying where the next starts`() {
        val text = "a".repeat(McpFiles.PAGE_CHARS) + "b".repeat(10)
        val first = McpFiles.page("f.md", text, 0)
        assertThat(first).startsWith("[f.md: characters 0–${McpFiles.PAGE_CHARS} of ${text.length}]")
            .endsWith("[more: read again with offset ${McpFiles.PAGE_CHARS}]")
        assertThat(McpFiles.page("f.md", text, McpFiles.PAGE_CHARS)).endsWith("bbbbbbbbbb").doesNotContain("[more")
        assertThat(McpFiles.page("f.md", "short", 0)).isEqualTo("short")
    }

    @Test
    fun `paths stay inside the drive, and the trash stays out`() {
        assertThat(McpFiles.safe("/Projects//확률/./Notes/")).isEqualTo("Projects/확률/Notes")
        assertThrows<IllegalArgumentException> { McpFiles.safe("Projects/../../etc/passwd") }
        assertThat(McpFiles.hidden(".Trash/123/x.md")).isTrue()
        assertThat(McpFiles.hidden(".Trash")).isTrue()
        assertThat(McpFiles.hidden("Projects/.Trashy.md")).isFalse()
    }
}
