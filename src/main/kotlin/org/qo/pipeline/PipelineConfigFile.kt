package org.qo.pipeline

import org.qo.Config

/**
 * Rewrites only the `[[Pipeline]]` tables of a config.toml document and keeps every other
 * section, key and comment exactly where it was.
 */
object PipelineConfigFile {
	private val TABLE_HEADER = Regex("""^\s*(\[\[?)\s*([^\]\n]+?)\s*\]\]?\s*(#.*)?$""")

	fun render(existing: String, pipelines: List<Config.Pipeline>): String {
		val kept = mutableListOf<String>()
		var skipping = false
		var multiline: String? = null
		for (line in existing.lines()) {
			if (multiline == null) {
				val header = TABLE_HEADER.matchEntire(line)
				if (header != null) {
					skipping = header.groupValues[1] == "[[" && header.groupValues[2] == PIPELINE_TABLE
				}
			}
			if (!skipping) kept += line
			multiline = trackMultilineString(multiline, line)
		}
		val sb = StringBuilder(kept.joinToString("\n").trimEnd())
		sb.append("\n")
		pipelines.forEach { pipeline ->
			sb.append("\n[[Pipeline]]\n")
			sb.append("name = ${tomlString(pipeline.name)}\n")
			sb.append("enabled = ${pipeline.enabled}\n")
			pipeline.repository?.let { sb.append("repository = ${tomlString(it)}\n") }
			sb.append("triggers = ${tomlStringArray(pipeline.triggers)}\n")
			pipeline.manualToken?.let { sb.append("manualToken = ${tomlString(it)}\n") }
			sb.append("actions = ${tomlStringArray(pipeline.actions)}\n")
			if (pipeline.autoTest) {
				sb.append("autoTest = true\n")
				if (pipeline.testTool.trim().lowercase() != "auto") {
					sb.append("testTool = ${tomlString(pipeline.testTool)}\n")
				}
				pipeline.testCommand?.let { sb.append("testCommand = ${tomlString(it)}\n") }
				pipeline.testAction?.let { sb.append("testAction = ${tomlString(it)}\n") }
			}
			if (pipeline.codeStats) {
				sb.append("codeStats = true\n")
			}
		}
		return sb.toString()
	}

	fun tomlString(value: String): String = buildString {
		append('"')
		for (c in value) {
			when {
				c == '\\' -> append("\\\\")
				c == '"' -> append("\\\"")
				c == '\n' -> append("\\n")
				c == '\r' -> append("\\r")
				c == '\t' -> append("\\t")
				c == '\b' -> append("\\b")
				c == '\u000C' -> append("\\f")
				c < ' ' || c == '\u007F' -> append("\\u%04X".format(c.code))
				else -> append(c)
			}
		}
		append('"')
	}

	private fun tomlStringArray(values: List<String>): String =
		values.joinToString(", ", prefix = "[", postfix = "]") { tomlString(it) }

	// Table-like lines inside a multi-line string must not be mistaken for real headers.
	private fun trackMultilineString(state: String?, line: String): String? {
		var current = state
		var i = 0
		while (i < line.length) {
			if (current == null) {
				when {
					line.startsWith("\"\"\"", i) -> { current = "\"\"\""; i += 3 }
					line.startsWith("'''", i) -> { current = "'''"; i += 3 }
					line[i] == '#' -> return current
					else -> i++
				}
			} else if (line.startsWith(current, i)) {
				current = null
				i += 3
			} else {
				i++
			}
		}
		return current
	}

	private const val PIPELINE_TABLE = "Pipeline"
}
