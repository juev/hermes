package org.evsyukov.hermes.chat

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

private val CITATION = Regex(""" ?\uE200cite(?:\uE202turn[0-9]+[a-z]+[0-9]+)++\uE201""")

/** The server sends turn IDs without a URL map. Hide them in prose, not in literal examples. */
internal fun stripCitations(text: String): String {
    if ('\uE200' !in text || !CITATION.containsMatchIn(text)) return text
    val literals = mutableListOf<IntRange>()
    fun visit(node: ASTNode) {
        when (node.type) {
            MarkdownElementTypes.CODE_SPAN, MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK,
            MarkdownElementTypes.LINK_DESTINATION -> literals.add(node.startOffset until node.endOffset)
            else -> node.children.forEach { visit(it) }
        }
    }
    if ('`' in text || "~~~" in text || "    " in text || '\t' in text || '[' in text) {
        visit(MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(text))
    }
    var literal = 0
    return CITATION.replace(text) { match ->
        while (literal < literals.size && literals[literal].last < match.range.first) literal++
        val next = text.getOrNull(match.range.last + 1)
        when {
            literal < literals.size && match.range.first in literals[literal] -> match.value
            match.value.startsWith(' ') && next != null && !next.isWhitespace() && next !in ".,;:!?)]" -> " "
            else -> ""
        }
    }
}
