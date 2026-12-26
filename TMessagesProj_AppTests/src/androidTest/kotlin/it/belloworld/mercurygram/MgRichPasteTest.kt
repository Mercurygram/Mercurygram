package it.belloworld.mercurygram

import android.text.SpannableStringBuilder
import org.junit.Assert.assertEquals
import org.junit.Test
import org.telegram.messenger.utils.CopyUtilities
import org.telegram.messenger.utils.CustomHtml
import org.telegram.ui.iv.RichHtml
import org.telegram.ui.iv.RichMessageConvert

class MgRichPasteTest {

    private fun paste(html: String): String =
        RichMessageConvert.rowsToCharSequence(RichHtml.parse(html, HashMap())).toString()

    @Test
    fun keepsSpacesBetweenStyledWords() {
        assertEquals("bold italic", paste("<b>bold</b> <i>italic</i>"))
        assertEquals("Hello world", paste("<meta charset='utf-8'><span>Hello</span>\n<a href=\"https://example.com\">world</a>"))
        assertEquals("One\nTwo", paste("<p>One</p>\n<p>Two</p>\n"))
    }

    @Test
    fun keepsNestedDivsOnTheirOwnLines() {
        assertEquals("one\ntwo\nthree", paste("<div>one<div>two</div><div>three</div></div>"))
        assertEquals("a small b", paste("<div>a <small>small</small> b</div>"))
    }

    @Test
    fun keepsEmptyLinesNextToBlocks() {
        assertEquals("one\n\ntwo", paste("<div>one<br><br><div>two</div></div>"))
        assertEquals("one\n\ntwo", paste("<div><div>one</div><br><br>two</div>"))
        assertEquals("x\na\ny", paste("x<br><pre>a</pre><br>y"))
        assertEquals("x\n\na\n\ny", paste("x<br><br><pre>a</pre><br><br>y"))
        assertEquals("one", paste("<div>one</div><br><br>"))
    }

    @Test
    fun decodesNamedEntities() {
        assertEquals("it\u2019s \u2014 ok\u2026 <b>", paste("it&rsquo;s &mdash; ok&hellip; &lt;b&gt;"))
        assertEquals("&nosuch; & &a b;", paste("&nosuch; & &a b;"))
    }

    @Test
    fun copiesCharactersOutsideTheBasicPlane() {
        val text = "\uD840\uDC0B \uD83D\uDE00"
        val html = CustomHtml.toHtml(SpannableStringBuilder(text))
        assertEquals(text, paste(html))
        assertEquals(text, CopyUtilities.fromHTML(html).toString())
    }
}
