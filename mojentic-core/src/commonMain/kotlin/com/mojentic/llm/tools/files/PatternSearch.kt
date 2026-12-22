package com.mojentic.llm.tools.files

/** Enough for a check many times each second, and too few for the checks to cost much. */
internal const val STEPS_BETWEEN_CHECKS = 1_000_000

/**
 * Matches texts against one pattern, with one limit for all of its work.
 *
 * The work is counted in steps of the engine and not in time, so the same search always gives the same result.
 *
 * @param maxSteps the limit. Each start of a match and each character that is read counts as [LinearPattern.size] steps.
 * @param onProgress called regularly, also in the middle of a text. It can throw to stop the search.
 */
internal class PatternSearch(
    private val pattern: LinearPattern,
    private val maxSteps: Long,
    private val onProgress: () -> Unit,
) {
    private var stepsLeft = maxSteps
    private var stepsToCheck = STEPS_BETWEEN_CHECKS

    init {
        requirePositiveLimit(maxSteps)
    }

    /** @throws SearchLimitExceededException if the limit passes */
    fun containsMatchIn(text: CharSequence): Boolean {
        countSteps()
        return pattern.containsMatchIn(CountedText(text))
    }

    /** @throws SearchLimitExceededException if the limit passes */
    fun matches(text: CharSequence): Boolean {
        countSteps()
        return pattern.matches(CountedText(text))
    }

    private fun countSteps() {
        stepsLeft -= pattern.size
        if (stepsLeft < 0) throw limitExceeded()
        stepsToCheck -= pattern.size
        if (stepsToCheck < 0) {
            stepsToCheck = STEPS_BETWEEN_CHECKS
            onProgress()
        }
    }

    private fun limitExceeded() = SearchLimitExceededException(
        "Pattern matching needed more than $maxSteps steps and was stopped. Use a simpler pattern or search fewer files.",
    )

    private inner class CountedText(private val text: CharSequence) : CharSequence {
        override val length: Int get() = text.length

        override fun get(index: Int): Char {
            countSteps()
            return text[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            CountedText(text.subSequence(startIndex, endIndex))
    }
}

internal fun requirePositiveLimit(maxSteps: Long) {
    require(maxSteps > 0) { "The limit must be a positive number of steps, not $maxSteps" }
}

/**
 * Thrown when a search needs more pattern matching than its gateway allows. The search gives no partial result.
 *
 * @see OkioFilesystemGateway
 */
public class SearchLimitExceededException(message: String) : RuntimeException(message)
