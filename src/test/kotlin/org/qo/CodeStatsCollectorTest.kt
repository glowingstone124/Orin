package org.qo

import org.qo.git.CodeStatsCollector
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CodeStatsCollectorTest {
	@Test
	fun `counts text files by language and skips binaries and ignored directories`() {
		val repo = Files.createTempDirectory("orin-code-stats")
		repo.resolve("src").createDirectories()
		repo.resolve("src/Main.kt").writeText("fun main() {\n}\n") // 3 lines
		repo.resolve("src/util.py").writeText("x = 1\ny = 2") // 2 lines
		repo.resolve("README.md").writeText("# title\n") // 2 lines
		repo.resolve("logo.png").let { Files.write(it, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0x01)) } // binary, skipped
		repo.resolve("node_modules").createDirectories()
		repo.resolve("node_modules/pkg.js").writeText("ignored()\n") // ignored dir

		val stats = CodeStatsCollector().collect(repo)

		assertEquals(7L, stats.totalLines)
		assertEquals(3L, stats.fileCount)
		assertEquals(3L, stats.breakdown["Kotlin"])
		assertEquals(2L, stats.breakdown["Python"])
		assertEquals(2L, stats.breakdown["Markdown"])
		assertTrue(!stats.breakdown.containsKey("JavaScript"))
	}

	@Test
	fun `empty repositories produce zeroed stats`() {
		val repo = Files.createTempDirectory("orin-code-stats-empty")
		val stats = CodeStatsCollector().collect(repo)
		assertEquals(0L, stats.totalLines)
		assertEquals(0L, stats.fileCount)
		assertTrue(stats.breakdown.isEmpty())
	}
}
