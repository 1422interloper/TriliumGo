package interloper.io.triliumgo.ui.edit

import com.mohamedrejeb.richeditor.model.RichTextState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TriliumHtmlTest {
    /** Notes written the way CKEditor (Trilium's editor) writes them, using only what the phone editor keeps. */
    private val simpleNotes = listOf(
        "<p>Plain</p><p>Second</p>",
        "<p>Buy <strong>milk</strong> and <em>eggs</em>, <u>u</u> <s>s</s> <code>x()</code></p>",
        "<h2>Heading</h2><p>Body</p><h3>Sub</h3>",
        "<ul><li>One</li><li>Two</li></ul><ol><li>A</li><li>B</li></ol>",
        "<p><a href=\"https://example.com\">link</a> and <a href=\"#root/abc\">note</a></p>",
        "<p>Line<br>break</p>",
        "<p>&lt;tag&gt; &amp; &quot;q&quot; café 😀</p>",
        "<ul><li>Outer<ul><li>Inner</li></ul></li></ul>",
        "<p></p><p>after empty</p>",
    )

    @Test
    fun `simple notes fit the editor and survive a load and save unchanged`() {
        simpleNotes.forEach { html ->
            assertTrue(html, TriliumHtml.fitsRichEditor(html))
            val out = RichTextState().setHtml(html).toHtml()
            assertTrue("$html -> $out", TriliumHtml.survivesRoundTrip(html, out))
        }
    }

    @Test
    fun `the editor's output is written back in CKEditor's spelling`() {
        val out = RichTextState().setHtml("<p><strong>b</strong> <em>i</em> <a href=\"https://x.org\">x</a></p><p></p><p>end</p>").toHtml()
        assertEquals("<p><strong>b</strong> <em>i</em> <a href=\"https://x.org\">x</a></p><p></p><p>end</p>", TriliumHtml.fromEditor(out))
    }

    @Test
    fun `anything richer is kept out of the rich editor`() {
        listOf(
            "<figure class=\"table\"><table><tr><td>1</td></tr></table></figure>",
            "<p><img src=\"api/images/abc/x.png\"></p>",
            "<p><span style=\"color:hsl(0,75%,60%);\">red</span></p>",
            "<p style=\"text-align:center;\">centred</p>",
            "<p><a class=\"reference-link\" href=\"#root/abc\">Note</a></p>",
            "<pre><code class=\"language-kotlin\">val x = 1</code></pre>",
            "<blockquote><p>quote</p></blockquote>",
            "<section class=\"include-note\" data-note-id=\"abc\"></section>",
            "<p>a<!-- comment -->b</p>",
            "<ul class=\"todo-list\"><li><label class=\"todo-list__label\"><input type=\"checkbox\"></label></li></ul>",
        ).forEach { assertFalse(it, TriliumHtml.fitsRichEditor(it)) }
    }

    @Test
    fun `a round trip that changes the note is caught`() {
        assertFalse(TriliumHtml.survivesRoundTrip("<p>One</p><p>Two</p>", "<p>One Two</p>"))
        assertFalse(TriliumHtml.survivesRoundTrip("<p><strong>bold</strong></p>", "<p>bold</p>"))
        assertTrue(TriliumHtml.survivesRoundTrip("<p>a&nbsp;b</p>\n<p>c</p>", "<p>a b</p><p>c</p>"))
    }
}
