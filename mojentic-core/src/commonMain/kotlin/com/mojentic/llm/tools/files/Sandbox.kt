package com.mojentic.llm.tools.files

import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath

/** The longest chain of links that is followed. It is the limit of Linux. */
private const val MAX_LINKS = 40

/**
 * A place in the sandbox.
 *
 * @property path the place as the caller wrote it. Results are named after it.
 * @property realPath the place that [path] leads to after its links are followed. Use it to open the file.
 */
internal data class SandboxedPath(val path: Path, val realPath: Path)

/**
 * Decides which paths are inside [basePath], both as written and after their links are followed.
 *
 * Links are found with [FileSystem.canonicalize], and not only with the metadata of a file: okio does not report links on
 * Android before API 26.
 */
internal class Sandbox(private val fileSystem: FileSystem, basePath: String) {
    private val root: Path = basePath.toPath().normalized()

    /** Resolves [relative], which does not have to exist. */
    fun resolve(relative: String): SandboxedPath = resolve(root, relative)

    /** Resolves [fileName] in [directory]. The directory and the file must both be in the sandbox. */
    fun resolve(directory: String, fileName: String): SandboxedPath = resolve(resolve(directory).path, fileName)

    private fun resolve(from: Path, relative: String): SandboxedPath {
        val path = from.resolve(relative.toPath(), normalize = true)
        if (!path.isWithin(root)) throw escape(path)
        val realPath = realPath(path, MAX_LINKS)
        if (!realPath.isWithin(realPath(root, MAX_LINKS))) throw escape(path)
        return SandboxedPath(path, realPath)
    }

    /** The name of [path] in results: its location relative to the sandbox. */
    fun nameOf(path: Path): String = path.relativeTo(root).toString()

    /** The names of all entries of [directory], with [directory] as written. */
    fun namesIn(directory: SandboxedPath): List<String> =
        fileSystem.list(directory.realPath).map { nameOf(it.movedTo(directory)) }

    /**
     * Finds the regular files below [start].
     *
     * Links that lead outside, lead nowhere or form a cycle are skipped. Each directory is visited once. Linked directories
     * come last, so that a file that is also reached without a link has its own path in the result.
     *
     * @param onEntry called for each entry. It can throw to stop the walk.
     * @throws IOException if [start] is not a directory that can be read
     */
    fun regularFiles(start: SandboxedPath, onEntry: () -> Unit): Sequence<SandboxedPath> = sequence {
        val walk = Walk(realPath(root, MAX_LINKS), onEntry)
        walk.visited += start.realPath
        visit(start, fileSystem.list(start.realPath), walk)
        while (walk.linkedDirectories.isNotEmpty()) {
            visitOnce(walk.linkedDirectories.removeFirst(), walk)
        }
    }

    private class Walk(val realRoot: Path, val onEntry: () -> Unit) {
        val visited = mutableSetOf<Path>()
        val linkedDirectories = ArrayDeque<SandboxedPath>()
    }

    private suspend fun SequenceScope<SandboxedPath>.visitOnce(directory: SandboxedPath, walk: Walk) {
        if (walk.visited.add(directory.realPath)) {
            visit(directory, fileSystem.listOrNull(directory.realPath).orEmpty(), walk)
        }
    }

    private suspend fun SequenceScope<SandboxedPath>.visit(directory: SandboxedPath, entries: List<Path>, walk: Walk) {
        for (entry in entries) {
            walk.onEntry()
            val realPath = canonicalizeOrNull(entry)?.takeIf { it.isWithin(walk.realRoot) } ?: continue
            val metadata = fileSystem.metadataOrNull(realPath) ?: continue
            val found = SandboxedPath(entry.movedTo(directory), realPath)
            when {
                metadata.isRegularFile -> yield(found)
                !metadata.isDirectory -> Unit
                realPath == entry -> visitOnce(found, walk)
                else -> walk.linkedDirectories += found
            }
        }
    }

    private fun canonicalizeOrNull(path: Path): Path? = try {
        fileSystem.canonicalize(path)
    } catch (_: IOException) {
        null
    }

    /**
     * Follows every link in [path]. The place that it leads to does not have to exist: for a new file, or for a link whose
     * target is missing, the result is the place that a write would create.
     */
    private fun realPath(path: Path, linksLeft: Int): Path = try {
        fileSystem.canonicalize(path)
    } catch (failure: IOException) {
        val metadata = fileSystem.metadataOrNull(path)
        val target = metadata?.symlinkTarget
        when {
            target != null && linksLeft > 0 -> realPath(realParent(path, linksLeft, failure) / target, linksLeft - 1)
            path.isTop() -> path
            metadata == null -> newLocation(path, linksLeft, failure)
            else -> throw failure
        }
    }

    private fun newLocation(path: Path, linksLeft: Int, failure: IOException): Path {
        val realParent = realParent(path, linksLeft, failure)
        // The directory lists it, yet it does not exist: a link to a missing place, which okio could not report.
        if (fileSystem.listOrNull(realParent).orEmpty().any { it.name == path.name }) throw escape(path)
        return realParent / path.name
    }

    /** @throws IOException if [path] has no parent, so that nothing of it exists, or it goes up from a missing place */
    private fun realParent(path: Path, linksLeft: Int, failure: IOException): Path =
        realPath(path.parent ?: throw failure, linksLeft)

    private fun escape(path: Path) = SandboxEscapeException("Path '$path' attempts to escape sandbox '$root'")
}

/** An entry that was listed at the real path of [directory], at the path as written. */
private fun Path.movedTo(directory: SandboxedPath): Path = directory.path / relativeTo(directory.realPath)

/** Tells if this is a place that no link can be in front of: a root or the working directory. */
private fun Path.isTop(): Boolean = isRoot || toString() == "."

/** Tells if a normalized path is [directory] or something below it. */
private fun Path.isWithin(directory: Path): Boolean = generateSequence(this) { it.parent }.any { it == directory }
