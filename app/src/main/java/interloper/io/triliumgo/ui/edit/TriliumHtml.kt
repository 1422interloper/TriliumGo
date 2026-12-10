package interloper.io.triliumgo.ui.edit

/**
 * Keeps Trilium's text notes intact through the phone's rich-text editor.
 *
 * The editor round-trips a small set of HTML faithfully. A note is opened in it only if it uses
 * nothing else ([fitsRichEditor]) and its load-and-save leaves it unchanged
 * ([survivesRoundTrip]). Anything richer (tables, images, includes, colours, reference links) is
 * edited as HTML source instead, so the editor never silently drops part of a note.
 */
object TriliumHtml {
    /** Elements the editor reads and writes back. Trilium's headings start at h2. */
    private val RICH_TAGS = setOf(
        "p", "br", "strong", "b", "em", "i", "u", "s", "del", "code",
        "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "a",
    )

    private val TAG = Regex("""<\s*(/?)\s*([a-zA-Z][a-zA-Z0-9]*)([^>]*)>""")
    private val ATTRIBUTE = Regex("""([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*(=\s*("[^"]*"|'[^']*'|[^\s"'>]+))?""")

    /** Whether every element and attribute in [html] is one the editor keeps; `<a href>` is the only attribute allowed. */
    fun fitsRichEditor(html: String): Boolean {
        if ("<!--" in html) return false
        return TAG.findAll(html).all { match ->
            val tag = match.groupValues[2].lowercase()
            val attributes = ATTRIBUTE.findAll(match.groupValues[3].removeSuffix("/")).map { it.groupValues[1].lowercase() }.toList()
            tag in RICH_TAGS && attributes.all { tag == "a" && it == "href" }
        }
    }

    /** Whether the editor's output for [original], cleaned with [fromEditor], means the same HTML. */
    fun survivesRoundTrip(original: String, editorOutput: String): Boolean =
        canonical(original) == canonical(fromEditor(editorOutput))

    /**
     * The editor's HTML in CKEditor's spelling, as Trilium writes it: `<strong>`/`<em>` rather than
     * `<b>`/`<i>`, no `target` the editor adds to links, and an empty paragraph rather than a bare `<br>`.
     */
    fun fromEditor(html: String): String = html
        .replace(Regex("""<(/?)b>"""), "<$1strong>")
        .replace(Regex("""<(/?)i>"""), "<$1em>")
        .replace(Regex("""\s+target="_blank""""), "")
        .replace(Regex("""(^|(?<=</(?:p|h[2-6]|ul|ol)>))<br>(?=<(?:p|h[2-6]|ul|ol)\b|$)"""), "<p></p>")

    /** A form in which two spellings of the same content compare equal. */
    private fun canonical(html: String): String = html
        .replace(Regex("""<(/?)b>"""), "<$1strong>")
        .replace(Regex("""<(/?)i>"""), "<$1em>")
        .replace(Regex("""<(/?)del>"""), "<$1s>")
        .replace(Regex("""<br\s*/?>"""), "<br>")
        .replace(Regex("""<p>(&nbsp;| |\s)*</p>"""), "<p></p>")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&nbsp;", " ")
        .replace(Regex("""\s+"""), " ")
        .replace(Regex("""\s*(</?(?:p|h[2-6]|ul|ol|li|br)>)\s*"""), "$1")
        .trim()
}
