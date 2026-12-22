package com.mojentic.llm.tools.files

private const val MAX_PATTERN_LENGTH = 10_000

/**
 * A compiled regular expression whose matching time grows in proportion to the text.
 *
 * `kotlin.text.Regex` cannot give this. It backtracks, so some patterns take a time that grows exponentially, and nothing can
 * stop it: it can backtrack without reading the text, and on Android it reads a copy.
 */
internal interface LinearPattern {
    /** The most steps that the engine takes each time it reads a character. */
    val size: Int

    /** Tells if the pattern matches a part of [text]. */
    fun containsMatchIn(text: CharSequence): Boolean

    /** Tells if the pattern matches all of [text]. */
    fun matches(text: CharSequence): Boolean
}

/**
 * Compiles [pattern], in RE2 syntax.
 *
 * @throws IllegalArgumentException if the pattern is invalid, too large, or uses a feature that needs backtracking
 */
internal expect fun compileLinearPattern(pattern: String): LinearPattern

internal fun requireSupportedLength(pattern: String) {
    require(pattern.length <= MAX_PATTERN_LENGTH) { "Invalid pattern: it is longer than $MAX_PATTERN_LENGTH characters" }
}
