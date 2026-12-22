package com.mojentic.llm.tools.files

import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals

class GlobTest {
    private suspend fun matching(pattern: String, vararg names: String): List<String> {
        val fs = FakeFileSystem()
        fs.createDirectories("/sandbox".toPath())
        val gateway = OkioFilesystemGateway(fs, "/sandbox")
        names.forEach { gateway.write("", it, "") }
        return gateway.findFilesByGlob("", pattern)
    }

    @Test
    fun starStaysInOneFolderAndDoubleStarDoesNot() = runTest {
        assertEquals(listOf("a.kt"), matching("*.kt", "a.kt", "src/b.kt", "a.kts"))
        assertEquals(listOf("a.kt", "src/b.kt"), matching("**.kt", "a.kt", "src/b.kt", "a.kts"))
        assertEquals(listOf("src/b.kt"), matching("**/*.kt", "a.kt", "src/b.kt"))
    }

    @Test
    fun questionMarkMatchesOneCharacterOfAName() = runTest {
        assertEquals(listOf("ab"), matching("a?", "a", "ab", "abc"))
        assertEquals(emptyList(), matching("a?b", "a/b"))
    }

    @Test
    fun setMatchesOneOfItsCharactersOrRanges() = runTest {
        assertEquals(listOf("a1", "b1"), matching("[ab]1", "a1", "b1", "c1"))
        assertEquals(listOf("b1"), matching("[b-d]1", "a1", "b1", "-1"))
        assertEquals(listOf("c1"), matching("[^ab]1", "a1", "b1", "c1"))
    }

    @Test
    fun regularExpressionSyntaxInASetStandsForItself() = runTest {
        assertEquals(listOf("&1", "a1"), matching("[a&&b]1", "&1", "a1", "c1").filterNot { it == "b1" })
        assertEquals(listOf("d1"), matching("[\\d]1", "51", "d1"))
        assertEquals(listOf("[1"), matching("[[]1", "[1", "a1"))
        assertEquals(listOf(":1", "a1"), matching("[[:alpha:]1", ":1", "a1", "z1"))
    }

    @Test
    fun otherCharactersStandForThemselves() = runTest {
        val name = "a.(b)+|^$@%{2}*"
        assertEquals(listOf("[x", "x]"), matching("[x", "[x") + matching("x]", "x]", "x"))
        assertEquals(listOf(name), matching(name, name, "ab"))
    }

    @Test
    fun emptySetStandsForItself() = runTest {
        assertEquals(listOf("a[]"), matching("a[]", "a[]", "a"))
        assertEquals(listOf("a[^]"), matching("a[^]", "a[^]", "a"))
    }
}
