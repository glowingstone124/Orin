package org.qo

import org.qo.pipeline.PipelineService
import org.qo.pipeline.TestExecution
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class TestToolDispatchTest {
	@Test
	fun `gradle prefers the wrapper and falls back to the global command`() {
		val withWrapper = tempRepo { it.resolve("gradlew").writeText("#!/bin/sh") }
		assertEquals(
			"./gradlew test --console=plain",
			(PipelineService.resolveTestExecution(pipeline(testTool = "gradle"), withWrapper) as TestExecution.Command).command,
		)

		val withoutWrapper = tempRepo { it.resolve("settings.gradle.kts").writeText("") }
		assertEquals(
			"gradle test --console=plain",
			(PipelineService.resolveTestExecution(pipeline(testTool = "gradle"), withoutWrapper) as TestExecution.Command).command,
		)
	}

	@Test
	fun `auto detection maps marker files to tools in priority order`() {
		val gradle = tempRepo { it.resolve("build.gradle.kts").writeText("") }
		assertEquals("gradle test --console=plain", (PipelineService.resolveTestExecution(pipeline(testTool = "auto"), gradle) as TestExecution.Command).command)

		val maven = tempRepo { it.resolve("pom.xml").writeText("") }
		assertEquals("mvn -q test", (PipelineService.resolveTestExecution(pipeline(testTool = "auto"), maven) as TestExecution.Command).command)

		val npm = tempRepo { it.resolve("package.json").writeText("{}") }
		assertEquals("npm test --silent", (PipelineService.resolveTestExecution(pipeline(testTool = "auto"), npm) as TestExecution.Command).command)

		val cargo = tempRepo { it.resolve("Cargo.toml").writeText("") }
		assertEquals("cargo test", (PipelineService.resolveTestExecution(pipeline(testTool = "auto"), cargo) as TestExecution.Command).command)

		assertEquals(TestExecution.None, PipelineService.resolveTestExecution(pipeline(testTool = "auto"), tempRepo { }))
	}

	@Test
	fun `custom command and action are passed through and override presets`() {
		val repo = tempRepo { it.resolve("build.gradle").writeText("") }

		val custom = PipelineService.resolveTestExecution(pipeline(testTool = "custom", testCommand = "make check"), repo)
		assertEquals("make check", (custom as TestExecution.Command).command)

		val override = PipelineService.resolveTestExecution(pipeline(testTool = "gradle", testCommand = "./gradlew check"), repo)
		assertEquals("./gradlew check", (override as TestExecution.Command).command)

		val action = PipelineService.resolveTestExecution(pipeline(testTool = "action", testAction = "my-tests"), repo)
		assertIs<TestExecution.Action>(action)
		assertEquals("my-tests", action.actionName)
	}

	@Test
	fun `custom without a command and action without a name are rejected`() {
		val repo = tempRepo { }
		assertFailsWith<IllegalArgumentException> {
			PipelineService.resolveTestExecution(pipeline(testTool = "custom"), repo)
		}
		assertFailsWith<IllegalArgumentException> {
			PipelineService.resolveTestExecution(pipeline(testTool = "action"), repo)
		}
	}

	private fun pipeline(testTool: String, testCommand: String? = null, testAction: String? = null): Config.Pipeline =
		Config.Pipeline(
			name = "demo",
			autoTest = true,
			testTool = testTool,
			testCommand = testCommand,
			testAction = testAction,
		)

	private fun tempRepo(populate: (java.nio.file.Path) -> Unit = {}): java.nio.file.Path {
		val dir = Files.createTempDirectory("orin-tool-dispatch")
		populate(dir)
		return dir
	}
}
