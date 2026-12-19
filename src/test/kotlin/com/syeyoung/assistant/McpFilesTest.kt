package com.syeyoung.assistant

import com.syeyoung.assistant.mcp.McpFiles
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream

/** What ChatGPT gets from a drive file: text as it is, PDFs as text, nothing else; long text in parts. */
class McpFilesTest {
    private fun pdf(vararg pages: String): ByteArray = PDDocument().use { doc ->
        for (text in pages) {
            val page = PDPage().also(doc::addPage)
            PDPageContentStream(doc, page).use { c ->
                c.beginText()
                c.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                c.newLineAtOffset(72f, 700f)
                c.showText(text)
                c.endText()
            }
        }
        ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
    }

    @Test
    fun `text files are read as they are, PDFs page by page, anything else not at all`() {
        assertThat(McpFiles.text("Projects/확률/Notes/hw3.md", "application/octet-stream", "# HW3\n확률".toByteArray()))
            .isEqualTo("# HW3\n확률")
        assertThat(McpFiles.text("a/report.tex", null, "\\section{A}".toByteArray())).isEqualTo("\\section{A}")
        assertThat(McpFiles.text("a/data", "text/csv; charset=utf-8", "x,y".toByteArray())).isEqualTo("x,y")

        assertThat(McpFiles.text("a/week 1.pdf", "application/pdf", pdf("Bayes rule", "Markov chains")))
            .isEqualTo("--- page 1 ---\nBayes rule\n--- page 2 ---\nMarkov chains")

        assertThat(McpFiles.text("a/photo.jpg", "image/jpeg", byteArrayOf(-1, -40, -1))).isNull()
        // A "text" file that is really binary.
        assertThat(McpFiles.text("a/x.txt", "text/plain", byteArrayOf(65, 0, 66))).isNull()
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
