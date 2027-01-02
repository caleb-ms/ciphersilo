package com.calebms.ciphersilo.feature.vault

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParserTest {

    @Test
    fun parsesHeadingsListsCheckboxesCodeTablesQuotesAndRules() {
        val md = """
            # Title #
            ## Subtitle
            
            Paragraph with **bold**, *italic*, ~~gone~~, `code`, foo_bar_baz, and [Docs](https://example.com).
            
            ![secret tracker](https://evil.example/pixel.png)
            
            - [ ] Todo item
            - [x] Done item
            - Regular bullet
            
            1. First
            2. Second
            
            > Quoted note
            
            ```kotlin
            val ok = true
            ```
            
            | Col A | Col B |
            | --- | :---: |
            | left | a\|b |
            
            ---
        """.trimIndent().replace("\n", "\r\n")

        val blocks = parseMarkdownBlocks(md)

        assertEquals(
            MarkdownBlock.Heading(1, listOf(MarkdownInline.Text("Title"))),
            blocks[0]
        )
        assertEquals(
            MarkdownBlock.Heading(2, listOf(MarkdownInline.Text("Subtitle"))),
            blocks[1]
        )

        val para = blocks[2] as MarkdownBlock.Paragraph
        assertTrue(para.inlines.any { it is MarkdownInline.Bold })
        assertTrue(para.inlines.any { it is MarkdownInline.Italic })
        assertTrue(para.inlines.any { it is MarkdownInline.Strike })
        assertTrue(para.inlines.contains(MarkdownInline.InlineCode("code")))
        assertTrue(para.inlines.any { it is MarkdownInline.Text && it.value.contains("foo_bar_baz") })
        assertTrue(para.inlines.contains(MarkdownInline.Link("Docs", "https://example.com")))

        // Remote images MUST become placeholders with zero network fetch.
        val imgPara = blocks[3] as MarkdownBlock.Paragraph
        assertEquals(
            listOf(MarkdownInline.ImagePlaceholder("secret tracker", "https://evil.example/pixel.png")),
            imgPara.inlines
        )

        val bullets = blocks[4] as MarkdownBlock.BulletList
        assertEquals(3, bullets.items.size)
        assertEquals(false, bullets.items[0].checked)
        assertEquals(true, bullets.items[1].checked)
        assertEquals(null, bullets.items[2].checked)

        val ordered = blocks[5] as MarkdownBlock.OrderedList
        assertEquals(2, ordered.items.size)

        val quote = blocks[6] as MarkdownBlock.BlockQuote
        assertEquals(listOf(MarkdownInline.Text("Quoted note")), quote.inlines)

        val code = blocks[7] as MarkdownBlock.CodeBlock
        assertEquals("kotlin", code.language)
        assertEquals("val ok = true", code.code)

        val table = blocks[8] as MarkdownBlock.Table
        assertEquals(2, table.headers.size)
        assertEquals(1, table.rows.size)
        assertEquals(listOf(MarkdownInline.Text("a|b")), table.rows[0][1])

        assertEquals(MarkdownBlock.HorizontalRule, blocks[9])
    }

    @Test
    fun handlesEmptyInputAndUnclosedCodeFence() {
        assertTrue(parseMarkdownBlocks("").isEmpty())
        val unclosed = parseMarkdownBlocks("```sh\necho hi")
        assertEquals(1, unclosed.size)
        assertEquals(MarkdownBlock.CodeBlock("sh", "echo hi"), unclosed[0])
    }
}
