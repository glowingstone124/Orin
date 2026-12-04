package org.qo

import org.qo.git.GitService
import org.qo.systemUtils.SystemCmdExecutor
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GitServiceTest {
	private lateinit var workspace: Path
	private lateinit var origin: Path
	private lateinit var firstSha: String
	private lateinit var secondSha: String

	@BeforeTest
	fun setup() {
		// 宿主机限制：本测试需要 git CLI，全部使用本地 file:// 仓库，无网络访问。
		workspace = Files.createTempDirectory("orin-git-service")
		origin = workspace.resolve("origin")
		origin.toFile().mkdirs()
		runGit(origin, "git init -b main")
		runGit(origin, "git config user.email test@example.com")
		runGit(origin, "git config user.name test")
		origin.resolve("README.md").writeText("first\n")
		runGit(origin, "git add -A")
		runGit(origin, "git commit -m first")
		firstSha = runGit(origin, "git rev-parse HEAD").trim()
	}

	@AfterTest
	fun tearDown() {
		workspace.toFile().deleteRecursively()
	}

	@Test
	fun `clone fetch and checkout a pushed commit`() {
		val service = GitService(SystemCmdExecutor(), workspace.resolve("repos"))
		val logs = mutableListOf<String>()

		val dir = service.ensureRepository("owner/orin", { logs.add(it) }, cloneUrl = origin.toUri().toString())
		service.checkout(dir, firstSha) { logs.add(it) }
		assertTrue(logs.isNotEmpty())
		assertEquals("first\n", dir.resolve("README.md").readText())

		// A second push is picked up by fetch and checked out by SHA.
		origin.resolve("README.md").writeText("second\n")
		runGit(origin, "git add -A")
		runGit(origin, "git commit -m second")
		secondSha = runGit(origin, "git rev-parse HEAD").trim()

		service.ensureRepository("owner/orin", { logs.add(it) }, cloneUrl = origin.toUri().toString())
		service.checkout(dir, secondSha) { logs.add(it) }
		assertEquals("second\n", dir.resolve("README.md").readText())
	}

	@Test
	fun `access tokens never leak into logs or error messages`() {
		val secret = "orin-super-secret-token"
		val service = GitService(SystemCmdExecutor(), workspace.resolve("repos"), token = secret)
		val logs = mutableListOf<String>()

		val failure = assertFailsWith<IllegalStateException> {
			// The URL embeds the token, and the target does not exist, so git fails.
			service.ensureRepository("owner/missing", { logs.add(it) }, cloneUrl = "file://${workspace.resolve("does-not-exist-$secret")}")
		}

		val combined = logs.joinToString("\n") + failure.message
		assertTrue(!combined.contains(secret), "token leaked: $combined")
	}

	private fun runGit(directory: Path, command: String): String {
		val process = ProcessBuilder("bash", "-c", command)
			.directory(directory.toFile())
			.redirectErrorStream(true)
			.start()
		val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
		assertEquals(0, process.waitFor(), "command '$command' failed: $output")
		return output
	}
}
