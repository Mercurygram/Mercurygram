package it.belloworld.mercurygram

import android.text.SpannableStringBuilder
import android.text.Spanned
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.messenger.utils.CopyUtilities
import org.telegram.messenger.utils.CustomHtml
import org.telegram.ui.Components.QuoteSpan
import org.telegram.ui.Components.TextStyleSpan
import org.telegram.ui.Components.URLSpanMono

class MgPasteHtmlTest {

    private fun paste(html: String): String = CopyUtilities.fromHTML(html).toString().trim()

    @Test
    fun keepsLineBreaksAndIndentationInsidePre() {
        assertEquals(
            "One\n\nTwo\n  indented",
            paste("<pre><code>One\n\nTwo\n  indented</code></pre>")
        )
    }

    @Test
    fun keepsBrInsidePre() {
        assertEquals("One\n\nTwo", paste("<pre>One<br><br>Two</pre>"))
    }

    @Test
    fun collapsesWhitespaceOutsidePre() {
        assertEquals("one two", paste("<p>one\n two</p>"))
    }

    @Test
    fun collapsesWhitespaceAgainAfterPre() {
        assertEquals("a\nb\nc d", paste("<pre>a\nb</pre>c\n d"))
    }

    @Test
    fun keepsLineBreaksWhereCssAsksForIt() {
        for (css in listOf("white-space: pre", "color: red; white-space:pre-wrap;", "white-space-collapse: preserve")) {
            assertEquals("a\n\n  b", paste("<div style=\"$css\"><span>a\n\n  b</span></div>"))
        }
        assertEquals("a b", paste("<div style=\"white-space: pre-wrap\"><p style=\"white-space: normal\">a\n b</p></div>"))
    }

    @Test
    fun putsPreOnItsOwnLines() {
        assertEquals("Here:\na\nb\nafter", paste("Here:<pre>a\nb</pre>after"))
        assertEquals("Intro\na\n\nb\nAfter", paste("<p>Intro</p>\n<pre><code>a\n\nb\n</code></pre>\n<p>After</p>"))
        assertEquals("a\n\nb", paste("<pre>a</pre><p><br></p><p>b</p>"))
    }

    @Test
    fun dropsLineBreaksAtTheEdgesOfPre() {
        assertEquals("  a", CopyUtilities.fromHTML("<pre>\n  a\n</pre>").toString())
    }

    @Test
    fun keepsTheLineBreaksTelegramWritesAroundPre() {
        assertEquals("x\na\ny", CopyUtilities.fromHTML("x<br><pre>a</pre><br>y").toString())
        assertEquals("x\n\na\n\ny", CopyUtilities.fromHTML("x<br><br><pre>a</pre><br><br>y").toString())
    }

    @Test
    fun returnsNothingForAClipWithoutHtml() {
        assertNull(CopyUtilities.fromHTML(null))
    }

    @Test
    fun keepsInlineCode() {
        val text = CopyUtilities.fromHTML("x <code>mono</code> y")
        assertEquals("x mono y", text.toString())
        val span = text.getSpans(0, text.length, TextStyleSpan::class.java).single()
        assertTrue(span.textStyleRun.flags and TextStyleSpan.FLAG_STYLE_MONO != 0)
        assertEquals(2, text.getSpanStart(span))
        assertEquals(6, text.getSpanEnd(span))
    }

    @Test
    fun keepsInlineCodeCopiedFromAMessageInline() {
        val message = SpannableStringBuilder("use foo now")
        message.setSpan(URLSpanMono(message, 4, 7, 0), 4, 7, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        assertEquals("use foo now", CopyUtilities.fromHTML(CustomHtml.toHtml(message)).toString())
    }

    @Test
    fun keepsQuotesCollapsed() {
        fun collapsed(html: String): Boolean {
            val text = CopyUtilities.fromHTML(html)
            return text.getSpans(0, text.length, QuoteSpan::class.java).single().isCollapsing
        }
        assertTrue(collapsed("<blockquote collapsed>q</blockquote>"))
        assertTrue(!collapsed("<blockquote>q</blockquote>"))
    }
}
