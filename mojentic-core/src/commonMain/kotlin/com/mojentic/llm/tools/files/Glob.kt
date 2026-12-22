package com.mojentic.llm.tools.files

/** The characters with a special meaning in a regular expression, outside a set. */
private const val SPECIAL = "\\^$.|?*+()[]{}"

/**
 * Translate a shell-style glob pattern into a regular expression that must match a whole path.
 *
 * Supported:
 * - `*`  matches any number of characters except `/`
 * - `**` matches any number of characters including `/`
 * - `?`  matches a single character except `/`
 * - `[abc]` matches one character in the set, `[a-c]` one in the range, and `[^abc]` one that is not in the set
 *
 * Everything else is treated as a literal, also inside a set.
 */
internal fun globToRegex(pattern: String): String = buildString {
    append("(?s)")
    var i = 0
    while (i < pattern.length) {
        val set = setAt(pattern, i)
        when {
            set != null -> {
                append(setToRegex(set))
                i += set.length - 1
            }

            pattern.startsWith("**", i) -> {
                append(".*")
                i++
            }

            pattern[i] == '*' -> append("[^/]*")

            pattern[i] == '?' -> append("[^/]")

            else -> appendLiteral(pattern[i])
        }
        i++
    }
}

private fun StringBuilder.appendLiteral(char: Char) {
    if (char in SPECIAL) append('\\')
    append(char)
}

/** The set that starts at [start], with its brackets. Null if there is none, or if it is empty. */
private fun setAt(pattern: String, start: Int): String? {
    if (pattern[start] != '[') return null
    val close = pattern.indexOf(']', startIndex = start)
    if (close < 0) return null
    return pattern.substring(start, close + 1).takeUnless { it == "[]" || it == "[^]" }
}

private fun setToRegex(set: String): String = buildString {
    val members = set.substring(1, set.length - 1)
    append('[')
    if (members.startsWith('^')) append('^')
    members.removePrefix("^").forEach(::appendLiteral)
    append(']')
}
