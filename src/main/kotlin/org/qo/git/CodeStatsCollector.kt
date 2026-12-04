package org.qo.git

import java.io.BufferedInputStream
import java.nio.file.Files
import java.nio.file.Path

data class CodeStats(
	val totalLines: Long,
	val fileCount: Long,
	val breakdown: Map<String, Long>,
)

/**
 * Counts lines of code in a checked-out repository using plain file IO — no external
 * tools. Binary files, generated/vendor directories and oversized files are skipped;
 * languages are derived from the file extension.
 */
class CodeStatsCollector {
	fun collect(repoDir: Path): CodeStats {
		require(Files.isDirectory(repoDir)) { "Repository directory not found: $repoDir" }
		var totalLines = 0L
		var fileCount = 0L
		val breakdown = mutableMapOf<String, Long>()
		Files.walk(repoDir).use { stream ->
			stream.filter { Files.isRegularFile(it) }
				.filter { path -> !isInIgnoredDir(repoDir, path) }
				.forEach { path ->
					val language = languageOf(path) ?: return@forEach
					val lines = countLines(path) ?: return@forEach
					totalLines += lines
					fileCount += 1
					breakdown.merge(language, lines, Long::plus)
				}
		}
		return CodeStats(totalLines = totalLines, fileCount = fileCount, breakdown = breakdown)
	}

	private fun isInIgnoredDir(root: Path, path: Path): Boolean {
		val relative = root.relativize(path).toString().replace('\\', '/')
		return relative.split('/').dropLast(1).any { it in IGNORED_DIRECTORIES }
	}

	private fun languageOf(path: Path): String? {
		val fileName = path.fileName.toString().lowercase()
		SPECIAL_FILENAMES[fileName]?.let { return it }
		val extension = fileName.substringAfterLast('.', "")
		if (extension.isEmpty() || extension == fileName) return null
		return EXTENSION_LANGUAGES[extension]
	}

	/** Returns the line count for text files, or null for binary/oversized files. */
	private fun countLines(path: Path): Long? {
		val size = Files.size(path)
		if (size == 0L) return 0L
		if (size > MAX_FILE_BYTES) return null
		BufferedInputStream(Files.newInputStream(path)).use { input ->
			// The binary probe consumes bytes; count newlines inside it too.
			val probe = ByteArray(minOf(size, BINARY_PROBE_BYTES.toLong()).toInt())
			val probeRead = input.read(probe)
			if (probeRead <= 0) return 0L
			if (probe.take(probeRead).any { it == ZERO_BYTE }) return null
			var lines = 1L
			for (index in 0 until probeRead) {
				if (probe[index] == NEWLINE_BYTE) lines++
			}
			var current: Int
			while (input.read().also { current = it } != -1) {
				if (current == '\n'.code) lines++
			}
			return lines
		}
	}

	companion object {
		private const val ZERO_BYTE: Byte = 0
		private const val NEWLINE_BYTE: Byte = '\n'.code.toByte()
		private const val BINARY_PROBE_BYTES = 8192
		private const val MAX_FILE_BYTES = 2_000_000L

		private val IGNORED_DIRECTORIES = setOf(
			".git", ".gradle", ".idea", ".vscode", "__pycache__",
			"node_modules", "vendor", "target", "build", "dist", "out", "Pods",
		)

		private val SPECIAL_FILENAMES = mapOf(
			"dockerfile" to "Dockerfile",
			"makefile" to "Makefile",
			"cmakelists.txt" to "CMake",
		)

		private val EXTENSION_LANGUAGES = mapOf(
			"kt" to "Kotlin", "kts" to "Kotlin",
			"java" to "Java",
			"py" to "Python",
			"js" to "JavaScript", "jsx" to "JavaScript", "mjs" to "JavaScript", "cjs" to "JavaScript",
			"ts" to "TypeScript", "tsx" to "TypeScript",
			"go" to "Go",
			"rs" to "Rust",
			"c" to "C", "h" to "C",
			"cpp" to "C++", "cc" to "C++", "cxx" to "C++", "hpp" to "C++", "hh" to "C++",
			"cs" to "C#",
			"rb" to "Ruby",
			"php" to "PHP",
			"swift" to "Swift",
			"m" to "Objective-C", "mm" to "Objective-C",
			"scala" to "Scala",
			"sh" to "Shell", "bash" to "Shell", "zsh" to "Shell",
			"ps1" to "PowerShell", "bat" to "Batch", "cmd" to "Batch",
			"html" to "HTML", "htm" to "HTML",
			"css" to "CSS", "scss" to "SCSS", "sass" to "Sass", "less" to "Less",
			"vue" to "Vue", "svelte" to "Svelte",
			"sql" to "SQL",
			"md" to "Markdown", "markdown" to "Markdown",
			"yaml" to "YAML", "yml" to "YAML",
			"toml" to "TOML",
			"json" to "JSON",
			"xml" to "XML",
			"gradle" to "Gradle",
			"dart" to "Dart",
			"lua" to "Lua",
			"pl" to "Perl", "pm" to "Perl",
			"r" to "R",
			"clj" to "Clojure", "cljs" to "Clojure",
			"ex" to "Elixir", "exs" to "Elixir",
			"erl" to "Erlang", "hrl" to "Erlang",
			"hs" to "Haskell",
			"ml" to "OCaml",
			"proto" to "Protocol Buffers",
			"tf" to "Terraform",
			"cmake" to "CMake",
			"mk" to "Makefile",
		)
	}
}
