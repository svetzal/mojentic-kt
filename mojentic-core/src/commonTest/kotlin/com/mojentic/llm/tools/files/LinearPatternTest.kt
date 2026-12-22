package com.mojentic.llm.tools.files

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the real engine must guarantee: the work grows with the text, and a bad pattern is a clear error. */
class LinearPatternTest {
    private class CountedText(private val text: String) : CharSequence {
        var reads = 0
            private set

        override val length: Int = text.length

        override fun get(index: Int): Char = text[index].also { reads++ }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)
    }

    @Test
    fun readsEachCharacterAFewTimesForNestedRepetition() {
        for (pattern in listOf("(.*a){12}b", "(a+)+b", "(a|a)*b", "(a*)*b", "a*a*a*a*a*b")) {
            val text = CountedText("a".repeat(10_000))

            assertFalse(compileLinearPattern(pattern).containsMatchIn(text), pattern)

            assertTrue(text.reads in 10_000..50_000, "$pattern read ${text.reads} characters")
        }
    }

    @Test
    fun endsForRepetitionThatReadsNothing() {
        assertFalse(compileLinearPattern("^?".repeat(60) + "b").containsMatchIn(""))
    }

    @Test
    fun findsAndMatches() {
        val pattern = compileLinearPattern("w[ao]r+d?")
        assertTrue(pattern.containsMatchIn("hello warr"))
        assertFalse(pattern.containsMatchIn("hello wire"))
        assertTrue(pattern.matches("word"))
        assertFalse(pattern.matches("words"))
    }

    @Test
    fun rejectsPatternsThatCannotRunInLinearTime() {
        for (pattern in listOf("(?=a)b", "(?<!a)b", "(a)\\1", "[", "(")) {
            val failure = assertFailsWith<IllegalArgumentException>(pattern) { compileLinearPattern(pattern) }
            assertContains(failure.message.orEmpty(), "Invalid pattern")
        }
    }

    @Test
    fun rejectsPatternsThatAreTooLarge() {
        val nestedCounts = "(((a{1000}){1000}){1000}){1000}"
        for (pattern in listOf(nestedCounts, "a".repeat(10_001))) {
            assertFailsWith<IllegalArgumentException> { compileLinearPattern(pattern) }
        }
    }

    @Test
    fun turnsAStackOverflowIntoAnError() {
        assertFailsWith<IllegalArgumentException> {
            compileLinearPattern("(?:(?:(?:\\pL?){1000}){60})!").containsMatchIn("a".repeat(10))
        }
    }
}
