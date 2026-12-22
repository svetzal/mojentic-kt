package com.mojentic.llm.tools.files

import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

class FilesystemGatewayTest {
    private lateinit var fs: FakeFileSystem
    private lateinit var gateway: OkioFilesystemGateway
    private val basePath = "/sandbox"

    @BeforeTest
    fun setUp() {
        fs = FakeFileSystem()
        fs.createDirectories(basePath.toPath())
        gateway = OkioFilesystemGateway(fs, basePath)
    }

    @AfterTest
    fun tearDown() {
        fs.checkNoOpenFiles()
    }

    @Test
    fun writeAndReadRoundTrips() = runTest {
        gateway.write("", "hello.txt", "Hi there!")
        assertEquals("Hi there!", gateway.read("", "hello.txt"))
    }

    @Test
    fun writeCreatesIntermediateDirectories() = runTest {
        gateway.write("docs/inner", "note.md", "content")
        assertEquals("content", gateway.read("docs/inner", "note.md"))
    }

    @Test
    fun lsReturnsRelativePaths() = runTest {
        gateway.write("", "a.txt", "a")
        gateway.write("", "b.txt", "b")
        val entries = gateway.ls("").sorted()
        assertEquals(listOf("a.txt", "b.txt"), entries)
    }

    @Test
    fun listAllFilesIsRecursive() = runTest {
        gateway.write("", "root.txt", "1")
        gateway.write("sub", "leaf.txt", "2")
        gateway.write("sub/deeper", "deep.txt", "3")
        val files = gateway.listAllFiles("").sorted()
        assertEquals(listOf("root.txt", "sub/deeper/deep.txt", "sub/leaf.txt"), files)
    }

    @Test
    fun findFilesByGlobMatchesExtensions() = runTest {
        gateway.write("", "a.kt", "kt")
        gateway.write("src", "main.kt", "main")
        gateway.write("src", "main.txt", "ignored")
        val matches = gateway.findFilesByGlob("", "**.kt").sorted()
        assertEquals(listOf("a.kt", "src/main.kt"), matches)
    }

    @Test
    fun findFilesContainingMatchesRegex() = runTest {
        gateway.write("", "a.txt", "hello world")
        gateway.write("", "b.txt", "nothing here")
        gateway.write("", "c.txt", "world peace")
        val matches = gateway.findFilesContaining("", "world").sorted()
        assertEquals(listOf("a.txt", "c.txt"), matches)
    }

    @Test
    fun findLinesMatchingReturnsLineNumbers() = runTest {
        gateway.write("", "log.txt", "ok\nerror: boom\nok\nerror: bang\n")
        val matches = gateway.findLinesMatching("", "log.txt", "error")
        assertEquals(2, matches.size)
        assertEquals(2, matches[0].lineNumber)
        assertEquals("error: boom", matches[0].content)
        assertEquals(4, matches[1].lineNumber)
    }

    @Test
    fun createDirectoryCreatesNestedPath() = runTest {
        gateway.createDirectory("a/b/c")
        assertTrue(fs.exists("/sandbox/a/b/c".toPath()))
    }

    @Test
    fun escapingPathThrows() = runTest {
        assertFailsWith<SandboxEscapeException> { gateway.ls("../outside") }
    }

    @Test
    fun absoluteEscapeThrows() = runTest {
        assertFailsWith<SandboxEscapeException> { gateway.read("..", "secret.txt") }
    }

    @Test
    fun fileNameThatLeavesTheSandboxThrows() = runTest {
        for (fileName in listOf("../../secret.txt", "/etc/passwd", "../../sandbox-other/secret.txt")) {
            assertFailsWith<SandboxEscapeException>(fileName) { gateway.read("docs", fileName) }
            assertFailsWith<SandboxEscapeException>(fileName) { gateway.write("docs", fileName, "x") }
            assertFailsWith<SandboxEscapeException>(fileName) { gateway.findLinesMatching("docs", fileName, "x") }
        }
    }

    @Test
    fun fileNameWithASubfolderWorks() = runTest {
        gateway.write("docs", "inner/note.md", "content")
        assertEquals("content", gateway.read("", "docs/inner/../inner/note.md"))
    }

    @Test
    fun createsTheBasePathWhenItIsMissing() = runTest {
        for (fileSystem in listOf(fs, FakeFileSystem())) {
            val missing = OkioFilesystemGateway(fileSystem, "/new/base")
            missing.write("", "a.txt", "a")
            assertEquals(listOf("a.txt"), missing.ls(""))
        }
    }

    @Test
    fun rootAndCurrentDirectoryWorkAsBasePath() = runTest {
        fs.createDirectories("/work".toPath())
        fs.workingDirectory = "/work".toPath()
        for (base in listOf(".", "/work", "/")) {
            val gateway = OkioFilesystemGateway(fs, base)
            gateway.write("sub", "a.txt", "a")
            assertEquals(listOf("sub/a.txt"), gateway.ls("sub"), base)
            assertEquals(listOf("sub/a.txt"), gateway.findFilesByGlob("sub", "*.txt"), base)
        }
        assertFailsWith<SandboxEscapeException> { OkioFilesystemGateway(fs, ".").read("..", "a.txt") }
    }

    @Test
    fun globThatNamesAPathOutsideFindsNothing() = runTest {
        fs.write("/secret.txt".toPath()) { writeUtf8("secret") }
        gateway.write("", "a.txt", "a")
        for (pattern in listOf("../*", "/**", "../**", "/secret.txt")) {
            assertEquals(emptyList(), gateway.findFilesByGlob("", pattern), pattern)
        }
    }

    @Test
    fun invalidPatternThrowsIllegalArgument() = runTest {
        gateway.write("", "a.txt", "a")
        assertFailsWith<IllegalArgumentException> { gateway.findFilesContaining("", "[") }
        assertFailsWith<IllegalArgumentException> { gateway.findLinesMatching("", "a.txt", "(") }
    }

    @Test
    fun searchesEndForPatternsThatBacktrack() = runTest {
        gateway.write("", "a.txt", "a".repeat(80))
        assertEquals(emptyList(), gateway.findFilesContaining("", "(.*a){12}b"))
        assertEquals(emptyList(), gateway.findLinesMatching("", "a.txt", "(.*a){12}b"))
        assertEquals(emptyList(), gateway.findFilesByGlob("", "**a".repeat(12) + "b"))
    }

    @Test
    fun eachSearchHasALimitOfItsOwn() = runTest {
        val limited = OkioFilesystemGateway(fs, basePath, maxMatchSteps = 1000)
        limited.write("small", "a.txt", "a")
        limited.write("large", "a.txt", "a".repeat(1000))

        assertFailsWith<SearchLimitExceededException> { limited.findFilesContaining("", "b") }
        assertFailsWith<SearchLimitExceededException> { limited.findLinesMatching("large", "a.txt", "b") }
        assertFailsWith<SearchLimitExceededException> { limited.findFilesByGlob("", "*".repeat(1000)) }
        assertEquals(listOf("small/a.txt"), limited.findFilesContaining("small", "a"))
        assertEquals(listOf("small/a.txt"), limited.findFilesContaining("small", "a"))
    }

    @Test
    fun aLimitThatIsNotPositiveIsRejected() {
        assertFailsWith<IllegalArgumentException> { OkioFilesystemGateway(fs, basePath, maxMatchSteps = 0) }
    }

    @Test
    fun aCancelledSearchStops() = runTest {
        gateway.write("", "a.txt", "a")
        val job = launch {
            currentCoroutineContext().cancel()
            gateway.findFilesContaining("", "a")
            fail("The search ignored the cancellation")
        }
        job.join()
        assertTrue(job.isCancelled)
    }
}
