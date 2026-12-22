# File Tools

The file tools let a model work with files inside one directory, the sandbox. They are a reference implementation: use them directly, or adapt them.

Each tool takes a `FilesystemGateway`. `OkioFilesystemGateway` is the one for real files. It holds the sandbox and checks every path.

| Class | Tool name | Purpose |
|---|---|---|
| `ListFilesTool` | `list_files` | List one directory, with an optional extension filter |
| `ListAllFilesTool` | `list_all_files` | List a directory and its subdirectories |
| `ReadFileTool` | `read_file` | Read a file |
| `WriteFileTool` | `write_file` | Write a file and replace its content |
| `CreateDirectoryTool` | `create_directory` | Create a directory and its parents |
| `FindFilesByGlobTool` | `find_files_by_glob` | Find files by path |
| `FindFilesContainingTool` | `find_files_containing` | Find files by content, with a regular expression |
| `FindLinesMatchingTool` | `find_lines_matching` | Find lines in a file, with a regular expression |

## Usage

Add `com.squareup.okio:okio` to your own dependencies. `fileToolsFor` gives all eight tools.

```kotlin
import com.mojentic.llm.LlmBroker
import com.mojentic.llm.LlmMessage
import com.mojentic.llm.tools.files.OkioFilesystemGateway
import com.mojentic.llm.tools.files.fileToolsFor
import com.mojentic.ollama.OllamaGateway
import okio.FileSystem

suspend fun summarise(directory: String): String? {
    val files = OkioFilesystemGateway(FileSystem.SYSTEM, directory)
    val response = LlmBroker(OllamaGateway()).complete(
        model = "qwen3:32b",
        messages = listOf(LlmMessage.user("What is in this project?")),
        tools = fileToolsFor(files),
    )
    return response.content
}
```

## Paths

The gateway refuses a path that leads outside the sandbox. It checks the path as written, and again after it follows the links in it. This includes the paths of new files and directories. The gateway throws a `SandboxEscapeException`, and the tool returns the error to the model.

Links that stay inside the sandbox work. The recursive searches treat links in this way:

- They skip a link that leads outside, leads nowhere or forms a cycle.
- They visit each directory once. Files in a linked directory have the path without the link, if the search finds that path too.

`list_files` shows the name of every entry, also of a link that leads outside. The target stays closed.

The sandbox has these limits:

- The gateway checks a path and then uses it. Another process that can change the sandbox can put a link there between the two steps.
- A hard link to an outside file looks like any other file.

If untrusted processes can write to the directory, use the isolation of the operating system too, such as a container.

## Patterns

In a glob, `*` stands for any text in one folder, `**` for any text across folders, and `?` for one character. `[abc]`, `[a-c]` and `[^abc]` stand for one character. Every other character stands for itself. A glob must match the whole path, relative to the directory of the search. It never finds a file outside that directory, whatever the pattern: the result is then empty.

Regular expressions run on [RE2/J](https://github.com/google/re2j), whose time grows in proportion to the text. They use the [RE2 syntax](https://github.com/google/re2/wiki/Syntax), on the JVM and on Android. It has these differences from `kotlin.text.Regex`:

- There is no lookaround, backreference, possessive quantifier or atomic group. Such a pattern throws an `IllegalArgumentException`.
- A repeat count is at most 1000, and a pattern has at most 10,000 characters.
- `$` matches only at the very end of the text. In `find_files_containing`, start the pattern with `(?m)` to match at each line end.

Each search also has a limit for its work, counted in steps and not in time. A search that passes it throws a `SearchLimitExceededException`, and gives no partial result. The default is 5 billion steps. A word or a simple pattern can search from 50 to several hundred megabytes with that, and the slowest patterns stop after about 20 seconds on a laptop. Change the limit for large directories, or for a server or a phone:

```kotlin
val files = OkioFilesystemGateway(FileSystem.SYSTEM, directory, maxMatchSteps = 500_000_000)
```

Searches honour coroutine cancellation, also in the middle of a file. They run on the calling thread, so call them from a dispatcher for blocking work, such as `Dispatchers.IO`.
