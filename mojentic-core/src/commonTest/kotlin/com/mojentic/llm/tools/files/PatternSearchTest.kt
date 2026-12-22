package com.mojentic.llm.tools.files

import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The limit of a search, with a scripted engine that reads each character once. */
class PatternSearchTest {
    private var reads = 0

    private inner class ScriptedPattern(override val size: Int) : LinearPattern {
        override fun containsMatchIn(text: CharSequence): Boolean {
            text.forEach { _ -> reads++ }
            return false
        }

        override fun matches(text: CharSequence): Boolean = containsMatchIn(text)
    }

    @Test
    fun allowsWorkUpToTheLimit() {
        val search = PatternSearch(ScriptedPattern(size = 10), maxSteps = 60) {}

        // 10 steps to start and 10 for each character
        assertFalse(search.containsMatchIn("12345"))
    }

    @Test
    fun stopsInTheMiddleOfATextWhenTheLimitPasses() {
        val search = PatternSearch(ScriptedPattern(size = 10), maxSteps = 60) {}

        val failure = assertFailsWith<SearchLimitExceededException> { search.containsMatchIn("1234567890") }

        assertEquals(5, reads)
        assertEquals(
            "Pattern matching needed more than 60 steps and was stopped. Use a simpler pattern or search fewer files.",
            failure.message,
        )
    }

    @Test
    fun oneLimitCoversAllTexts() {
        val search = PatternSearch(ScriptedPattern(size = 1), maxSteps = 10) {}

        search.containsMatchIn("1234")
        search.matches("1234")

        assertFailsWith<SearchLimitExceededException> { search.containsMatchIn("") }
    }

    @Test
    fun checksForCancellationInTheMiddleOfAText() {
        val search = PatternSearch(ScriptedPattern(size = STEPS_BETWEEN_CHECKS / 2), maxSteps = Long.MAX_VALUE) {
            if (reads > 2) throw CancellationException("stop")
        }

        assertFailsWith<CancellationException> { search.containsMatchIn("a".repeat(1000)) }

        assertTrue(reads < 10, "stopped after $reads characters")
    }

    @Test
    fun rejectsALimitThatIsNotPositive() {
        assertFailsWith<IllegalArgumentException> { PatternSearch(ScriptedPattern(size = 1), maxSteps = 0) {} }
    }
}
