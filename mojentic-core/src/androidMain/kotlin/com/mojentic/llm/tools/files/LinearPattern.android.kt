package com.mojentic.llm.tools.files

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException

internal actual fun compileLinearPattern(pattern: String): LinearPattern {
    requireSupportedLength(pattern)
    return Re2Pattern(withoutStackOverflow { compile(pattern) })
}

private fun compile(pattern: String): Pattern = try {
    Pattern.compile(pattern)
} catch (e: PatternSyntaxException) {
    throw IllegalArgumentException("Invalid pattern: ${e.message}. Lookaround and backreferences are not supported.", e)
}

private class Re2Pattern(private val pattern: Pattern) : LinearPattern {
    override val size: Int = pattern.programSize()

    override fun containsMatchIn(text: CharSequence): Boolean = withoutStackOverflow { pattern.matcher(text).find() }

    override fun matches(text: CharSequence): Boolean = withoutStackOverflow { pattern.matcher(text).matches() }
}

/** RE2/J recurses over the pattern, never over the text. */
private inline fun <T> withoutStackOverflow(block: () -> T): T = try {
    block()
} catch (e: StackOverflowError) {
    throw IllegalArgumentException("Invalid pattern: it is nested too deeply or too large", e)
}
