package com.construct.messenger.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class MessageMatchTest {
    @Test
    fun aMatchNearTheStartShowsTheTextFromItsStart() {
        assertEquals("the keys are here", MatchExcerpt.of("the keys are here", "keys"))
        assertEquals("one two", MatchExcerpt.of("one\n\ntwo", "two"))
        assertEquals("nothing of the kind", MatchExcerpt.of("nothing of the kind", "keys"))
    }

    /** The row has two lines; a match far into a long message must stand in the first. */
    @Test
    fun aMatchFarInShowsTheWordsBeforeIt() {
        val text = "word ".repeat(40) + "Keys at the door"
        assertEquals("…word word word word Keys at the door", MatchExcerpt.of(text, "keys"))
        // No space to start from: cut where it falls, never inside a character.
        assertEquals("…" + "x".repeat(24) + "keys", MatchExcerpt.of("x".repeat(60) + "keys", "keys"))
        assertEquals("…" + "😀".repeat(11) + "ykeys", MatchExcerpt.of("😀".repeat(30) + "ykeys", "keys"))
    }

    @Test
    fun everyPlaceOfTheWordsIsFoundWhateverTheCase() {
        assertEquals(listOf(0..2, 7..9), matchRanges("Дом и, дом", "дом"))
        assertEquals(listOf(0..1, 2..3), matchRanges("aaaaa", "aa"))
        assertEquals(emptyList<IntRange>(), matchRanges("text", ""))
        assertEquals(emptyList<IntRange>(), matchRanges("text", "none"))
    }
}
