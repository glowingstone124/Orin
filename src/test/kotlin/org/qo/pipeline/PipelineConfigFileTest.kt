package org.qo.pipeline

import com.akuleshov7.ktoml.Toml
import kotlinx.serialization.decodeFromString
import org.qo.Config
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PipelineConfigFileTest {
	@Test
	fun `render keeps unrelated sections and comments and round-trips awkward values`() {
		val existing = """
			# instance configuration
			[Webhook]
			enabled = true
			endpoint = "0.0.0.0"
			port = 9912
			githubSecret = "s"

			[[Pipeline]]
			name = "old"
			enabled = true
			triggers = []
			actions = []

			[Runner]
			# keep this comment
			queueCapacity = 5

			[[Remote]]
			name = "NodeB"
			url = "http://127.0.0.1:9913"
		""".trimIndent()
		val pipelines = listOf(
			Config.Pipeline(
				name = "quote\" back\\slash",
				repository = "Orin",
				triggers = listOf("manual"),
				manualToken = "tok\"en\nwith\tcontrol",
				actions = listOf("a", "b"),
			),
			Config.Pipeline(name = "second", enabled = false),
		)

		val rendered = PipelineConfigFile.render(existing, pipelines)

		for (kept in listOf("# instance configuration", "[Webhook]", "[Runner]", "# keep this comment", "[[Remote]]")) {
			assertTrue(rendered.contains(kept), "missing: $kept")
		}
		assertTrue(!rendered.contains("name = \"old\""))
		val decoded = Toml.decodeFromString<Config.Cfg>(rendered)
		assertEquals(pipelines, decoded.pipelines)
		assertEquals(5, decoded.runner.queueCapacity)
		assertEquals("NodeB", decoded.remotes.single().name)
	}

	@Test
	fun `table headers inside multi-line strings are not treated as pipelines`() {
		val quotes = "\"\"\""
		val existing = "[Notes]\ntext = $quotes\n[[Pipeline]]\nname = \"inside\"\n$quotes\n\n[[Pipeline]]\nname = \"real\"\n"

		val rendered = PipelineConfigFile.render(existing, emptyList())

		assertEquals("[Notes]\ntext = $quotes\n[[Pipeline]]\nname = \"inside\"\n$quotes\n", rendered)
	}

	@Test
	fun `render with no pipelines drops the old tables only`() {
		val rendered = PipelineConfigFile.render(
			"[Runner]\nqueueCapacity = 3\n\n[[Pipeline]]\nname = \"x\"\n",
			emptyList(),
		)
		assertEquals("[Runner]\nqueueCapacity = 3\n", rendered)
	}
}
