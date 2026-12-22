package com.mojentic.llm.tools.files

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okio.FileSystem
import okio.IOException
import okio.Path

/**
 * [FilesystemGateway] implementation backed by [okio.FileSystem].
 *
 * Defaults to `FileSystem.SYSTEM`; tests can swap in `FakeFileSystem`.
 *
 * Every path is checked twice: as written, and after its links are followed. A path that
 * leaves the base path in either form raises [SandboxEscapeException]. Links that stay
 * inside work. The recursive methods skip links that lead outside, lead nowhere or form a
 * cycle, and visit each directory once. [ls] shows the name of every entry, also of a link
 * that leads outside.
 *
 * Limits: the check and the use of a path are separate steps. Another process that can
 * change the sandbox can put a link in the path between them. A hard link to an outside
 * file looks like any other file. Where untrusted processes share the directory, use the
 * isolation of the operating system too.
 *
 * @property fileSystem the underlying okio file system. Its `canonicalize` must follow
 *   the links that the file system supports, as okio specifies.
 * @property basePath the sandbox root. Every operation is constrained to this
 *   subtree; attempts to escape (e.g. `../foo`) raise [SandboxEscapeException].
 */
public class OkioFilesystemGateway(
    private val fileSystem: FileSystem,
    basePath: String,
) : FilesystemGateway {

    private val sandbox = Sandbox(fileSystem, basePath)

    override suspend fun ls(path: String): List<String> = sandbox.namesIn(sandbox.resolve(path))

    override suspend fun listAllFiles(path: String): List<String> =
        regularFiles(sandbox.resolve(path)).map { sandbox.nameOf(it.path) }.toList()

    override suspend fun findFilesByGlob(path: String, pattern: String): List<String> {
        val directory = sandbox.resolve(path)
        val regex = globToRegex(pattern)
        return regularFiles(directory)
            .filter { regex.matches(it.path.relativeTo(directory.path).toString()) }
            .map { sandbox.nameOf(it.path) }
            .toList()
    }

    override suspend fun findFilesContaining(path: String, pattern: String): List<String> {
        val directory = sandbox.resolve(path)
        val regex = Regex(pattern)
        return regularFiles(directory)
            .filter { file -> readOrNull(file.realPath)?.let(regex::containsMatchIn) == true }
            .map { sandbox.nameOf(it.path) }
            .toList()
    }

    override suspend fun findLinesMatching(
        path: String,
        fileName: String,
        pattern: String,
    ): List<LineMatch> {
        val file = sandbox.resolve(path, fileName)
        val regex = Regex(pattern)
        val text = fileSystem.read(file.realPath) { readUtf8() }
        return buildList {
            text.lineSequence().forEachIndexed { index, line ->
                if (regex.containsMatchIn(line)) {
                    add(LineMatch(lineNumber = index + 1, content = line))
                }
            }
        }
    }

    override suspend fun read(path: String, fileName: String): String =
        fileSystem.read(sandbox.resolve(path, fileName).realPath) { readUtf8() }

    override suspend fun write(path: String, fileName: String, content: String) {
        val target = sandbox.resolve(path, fileName).realPath
        target.parent?.let { fileSystem.createDirectories(it) }
        fileSystem.write(target) { writeUtf8(content) }
    }

    override suspend fun createDirectory(path: String) {
        fileSystem.createDirectories(sandbox.resolve(path).realPath)
    }

    private suspend fun regularFiles(directory: SandboxedPath): Sequence<SandboxedPath> {
        val context = currentCoroutineContext()
        return sandbox.regularFiles(directory) { context.ensureActive() }
    }

    private fun readOrNull(file: Path): String? = try {
        fileSystem.read(file) { readUtf8() }
    } catch (_: IOException) {
        null
    }
}

/** Thrown when a sandboxed path attempts to escape its base directory. */
public class SandboxEscapeException(message: String) : RuntimeException(message)
