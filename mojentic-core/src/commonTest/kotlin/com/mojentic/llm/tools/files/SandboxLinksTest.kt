package com.mojentic.llm.tools.files

import kotlinx.coroutines.test.runTest
import okio.FileMetadata
import okio.FileSystem
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import okio.fakefilesystem.FakeFileSystem
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The sandbox on a file system that reports its links. */
class SandboxLinksTest : SandboxLinksCases() {
    override fun view(fs: FakeFileSystem): FileSystem = fs
}

/** The sandbox on a file system that follows links and does not report them, as okio does on Android before API 26. */
class SandboxHiddenLinksTest : SandboxLinksCases() {
    override fun view(fs: FakeFileSystem): FileSystem = object : ForwardingFileSystem(fs) {
        override fun metadataOrNull(path: Path): FileMetadata? = try {
            super.metadataOrNull(canonicalize(path))
        } catch (_: IOException) {
            null
        }
    }
}

abstract class SandboxLinksCases {
    protected abstract fun view(fs: FakeFileSystem): FileSystem

    private val fs = FakeFileSystem().apply { allowSymlinks = true }
    private val gateway by lazy { OkioFilesystemGateway(view(fs), "/sandbox") }

    init {
        file("/sandbox/docs/note.txt", "inside")
        file("/outside/secret.txt", "secret")
    }

    @AfterTest
    fun tearDown() {
        fs.checkNoOpenFiles()
    }

    private fun file(path: String, content: String) {
        path.toPath().parent?.let(fs::createDirectories)
        fs.write(path.toPath()) { writeUtf8(content) }
    }

    private fun link(source: String, target: String) = fs.createSymlink(source.toPath(), target.toPath())

    private fun content(path: String): String = fs.read(path.toPath()) { readUtf8() }

    @Test
    fun refusesToReadAFileThroughALinkedDirectoryOutside() = runTest {
        link("/sandbox/out", "/outside")

        assertFailsWith<SandboxEscapeException> { gateway.read("out", "secret.txt") }
        assertFailsWith<SandboxEscapeException> { gateway.read("", "out/secret.txt") }
        assertFailsWith<SandboxEscapeException> { gateway.findLinesMatching("out", "secret.txt", "s") }
    }

    @Test
    fun refusesToReadALinkedFileOutside() = runTest {
        link("/sandbox/secret", "../outside/secret.txt")

        assertFailsWith<SandboxEscapeException> { gateway.read("", "secret") }
    }

    @Test
    fun refusesToListOrSearchFromALinkedDirectoryOutside() = runTest {
        link("/sandbox/out", "/outside")

        assertFailsWith<SandboxEscapeException> { gateway.ls("out") }
        assertFailsWith<SandboxEscapeException> { gateway.listAllFiles("out") }
        assertFailsWith<SandboxEscapeException> { gateway.findFilesByGlob("out", "**") }
        assertFailsWith<SandboxEscapeException> { gateway.findFilesContaining("out", "secret") }
    }

    @Test
    fun refusesToWriteThroughALinkOutside() = runTest {
        link("/sandbox/out", "/outside")
        link("/sandbox/secret", "/outside/secret.txt")

        assertFailsWith<SandboxEscapeException> { gateway.write("", "secret", "changed") }
        assertFailsWith<SandboxEscapeException> { gateway.write("out", "new.txt", "new") }
        assertFailsWith<SandboxEscapeException> { gateway.write("out/deep/er", "new.txt", "new") }

        assertEquals("secret", content("/outside/secret.txt"))
        assertEquals(listOf("/outside/secret.txt".toPath()), fs.list("/outside".toPath()))
    }

    @Test
    fun refusesToWriteThroughADanglingLinkOutside() = runTest {
        link("/sandbox/dangling", "/outside/new.txt")
        link("/sandbox/missing", "/outside/missing")

        assertFailsWith<SandboxEscapeException> { gateway.write("", "dangling", "new") }
        assertFailsWith<SandboxEscapeException> { gateway.write("missing", "new.txt", "new") }
        assertFailsWith<SandboxEscapeException> { gateway.createDirectory("missing") }

        assertFalse(fs.exists("/outside/new.txt".toPath()))
        assertFalse(fs.exists("/outside/missing".toPath()))
    }

    @Test
    fun refusesToCreateADirectoryThroughALinkOutside() = runTest {
        link("/sandbox/out", "/outside")

        assertFailsWith<SandboxEscapeException> { gateway.createDirectory("out/new") }

        assertFalse(fs.exists("/outside/new".toPath()))
    }

    @Test
    fun refusesALinkToADirectoryWhoseNameStartsWithTheNameOfTheSandbox() = runTest {
        file("/sandbox-other/secret.txt", "secret")
        link("/sandbox/out", "/sandbox-other")

        assertFailsWith<SandboxEscapeException> { gateway.read("out", "secret.txt") }
    }

    @Test
    fun refusesALinkThatLeadsToItself() = runTest {
        link("/sandbox/loop", "loop")

        assertFailsWith<Exception> { gateway.read("", "loop") }
        assertFailsWith<Exception> { gateway.write("", "loop", "text") }
    }

    @Test
    fun followsLinksThatStayInside() = runTest {
        link("/sandbox/alias", "docs")
        link("/sandbox/note", "/sandbox/docs/note.txt")

        gateway.write("alias", "new.txt", "new")
        gateway.createDirectory("alias/deep")

        assertEquals("inside", gateway.read("alias", "note.txt"))
        assertEquals("inside", gateway.read("", "note"))
        assertEquals("new", content("/sandbox/docs/new.txt"))
        assertTrue(fs.exists("/sandbox/docs/deep".toPath()))
        assertEquals(listOf("alias/deep", "alias/new.txt", "alias/note.txt"), gateway.ls("alias"))
    }

    @Test
    fun worksWhenTheBasePathIsALink() = runTest {
        link("/base", "/sandbox")
        link("/sandbox/out", "/outside")
        val linked = OkioFilesystemGateway(view(fs), "/base")

        linked.write("new", "new.txt", "new")

        assertEquals("inside", linked.read("docs", "note.txt"))
        assertEquals(listOf("docs/note.txt", "new/new.txt"), linked.listAllFiles(""))
        assertFailsWith<SandboxEscapeException> { linked.read("out", "secret.txt") }
    }

    @Test
    fun listsTheNameOfALinkOutside() = runTest {
        link("/sandbox/out", "/outside")

        assertEquals(listOf("docs", "out"), gateway.ls(""))
    }

    @Test
    fun searchesSkipLinksThatLeadOutsideOrNowhere() = runTest {
        link("/sandbox/dangling", "/sandbox/nothing")
        link("/sandbox/loop", "loop")
        link("/sandbox/out", "/outside")
        link("/sandbox/secret", "/outside/secret.txt")

        assertEquals(listOf("docs/note.txt"), gateway.listAllFiles(""))
        assertEquals(listOf("docs/note.txt"), gateway.findFilesByGlob("", "**"))
        assertEquals(emptyList(), gateway.findFilesContaining("", "secret"))
    }

    @Test
    fun searchesFollowLinksInsideAndVisitEachDirectoryOnce() = runTest {
        file("/sandbox/shared/deep/common.txt", "common")
        link("/sandbox/docs/again", "/sandbox/docs")
        link("/sandbox/docs/up", "..")
        link("/sandbox/a-alias", "shared")
        link("/sandbox/note", "docs/note.txt")

        assertEquals(
            listOf("docs/note.txt", "note", "shared/deep/common.txt"),
            gateway.listAllFiles(""),
        )
        assertEquals(listOf("shared/deep/common.txt"), gateway.findFilesContaining("", "common"))
        assertEquals(listOf("a-alias/deep/common.txt"), gateway.listAllFiles("a-alias"))
    }
}
