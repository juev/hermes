package org.evsyukov.hermes.chat

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.CancellationToken
import org.intellij.markdown.parser.MarkdownParser

private val CITATION = Regex(""" ?\uE200cite(?:\uE202turn[0-9]+[a-z]+[0-9]+)++\uE201""")

/** The server sends turn IDs without a URL map. Hide them in prose, not in literal examples. */
internal fun stripCitations(text: String): String {
    if ('\uE200' !in text || !CITATION.containsMatchIn(text)) return text
    val literals = mutableListOf<IntRange>()
    val emphasisEdges = mutableSetOf<Int>()
    fun visit(node: ASTNode) {
        when (node.type) {
            MarkdownElementTypes.CODE_SPAN, MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK,
            MarkdownElementTypes.LINK_DESTINATION, MarkdownElementTypes.AUTOLINK,
            MarkdownTokenTypes.AUTOLINK, MarkdownTokenTypes.URL, GFMTokenTypes.GFM_AUTOLINK -> {
                literals.add(node.startOffset until node.endOffset)
                return
            }
            MarkdownElementTypes.EMPH, MarkdownElementTypes.STRONG, GFMElementTypes.STRIKETHROUGH -> {
                val width = if (node.type == MarkdownElementTypes.EMPH) 1 else 2
                emphasisEdges += node.startOffset + width
                emphasisEdges += node.endOffset - width
            }
        }
        node.children.forEach { visit(it) }
    }
    val parser = MarkdownParser(GFMFlavourDescriptor(), cancellationToken = CancellationToken.NonCancellable)
    visit(parser.buildMarkdownTreeFromString(text as CharSequence))
    var literal = 0
    return CITATION.replace(text) { match ->
        while (literal < literals.size && literals[literal].last < match.range.first) literal++
        val previous = text.getOrNull(match.range.first - 1)
        val next = text.getOrNull(match.range.last + 1)
        when {
            literal < literals.size && match.range.first in literals[literal] -> match.value
            previous == null || previous.isWhitespace() || next == null || next.isWhitespace() -> ""
            // Only the inside of emphasis needs tight spacing; preserve heading and list separators.
            match.range.first in emphasisEdges || match.range.last + 1 in emphasisEdges -> ""
            next in ".,;:!?)]" && (previous.isLetterOrDigit() || match.value.startsWith(' ')) -> ""
            else -> " "
        }
    }
}
