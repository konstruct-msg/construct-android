package com.construct.messenger.data.model

/** One message that answers a search over every chat. */
data class MessageMatch(
    val messageId: String,
    val contactId: String,
    val timestamp: Long,
    /** The words around the match, on one line ([MatchExcerpt]). */
    val excerpt: String,
)

object MatchExcerpt {
    /** How much is shown before the match, so it stands within the two lines a row has. */
    private const val LEAD = 24

    /** [text] on one line, from a little before [query] on. */
    fun of(text: String, query: String): String {
        val line = text.lines().filter { it.isNotEmpty() }.joinToString(" ")
        val match = line.indexOf(query, ignoreCase = true)
        val start = match - LEAD
        if (start <= 0) return line
        // From the start of a word, when there is one before the match.
        val space = line.indexOf(' ', start)
        val word = if (space in start until match) space + 1 else start
        return "…" + line.substring(if (line[word].isLowSurrogate()) word + 1 else word)
    }
}

/** Where a search's words stand in a text: as typed, whatever the case, as the store finds them. */
fun matchRanges(text: String, query: String): List<IntRange> {
    if (query.isEmpty()) return emptyList()
    val found = mutableListOf<IntRange>()
    var at = text.indexOf(query, ignoreCase = true)
    while (at >= 0) {
        found += at until at + query.length
        at = text.indexOf(query, at + query.length, ignoreCase = true)
    }
    return found
}
