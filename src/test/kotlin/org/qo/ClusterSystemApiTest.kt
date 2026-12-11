package org.qo

import com.google.gson.JsonParser
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.runBlocking
import org.qo.pipeline.PipelineService
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClusterSystemApiTest {
	private data class Node(val server: EmbeddedServer<*, *>, val url: String) : AutoCloseable {
		override fun close() = server.stop(500, 1_000)
	}

	private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()

	private fun start(token: String, remotes: List<Config.Remote> = emptyList()): Node {
		val service = PipelineService(emptyList(), remotes = remotes)
		val server = WebHook(pipelineService = service, instanceToken = token)
			.createServer(Config.Webhook(true, "127.0.0.1", 0, "test-webhook-secret"))
			.start(wait = false)
		val port = runBlocking { server.engine.resolvedConnectors().single().port }
		return Node(server, "http://127.0.0.1:$port")
	}

	private fun get(base: String, path: String, token: String? = null): HttpResponse<String> {
		val request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(10))
		if (token != null) request.header(INSTANCE_TOKEN_HEADER, token)
		return client.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
	}

	@Test
	fun `system routes require authentication and tolerate a failing worker`() {
		start("fixture-worker-token").use { worker ->
			start(
				"fixture-controller-token",
				listOf(
					Config.Remote(name = "worker", url = worker.url, instanceToken = "fixture-worker-token"),
					Config.Remote(name = "bad-token", url = worker.url, instanceToken = "fixture-wrong-token"),
				),
			).use { controller ->
				assertEquals(401, get(controller.url, "/api/cluster/system").statusCode())
				assertEquals(401, get(worker.url, "/remote/system").statusCode())
				val workerReply = get(worker.url, "/remote/system", "fixture-worker-token")
				assertEquals(200, workerReply.statusCode(), workerReply.body())
				assertTrue(JsonParser.parseString(workerReply.body()).asJsonObject["logicalCpuCount"].asInt > 0)

				val reply = get(controller.url, "/api/cluster/system", "fixture-controller-token")
				assertEquals(200, reply.statusCode(), reply.body())
				assertFalse(reply.body().contains("fixture-"))
				val nodes = JsonParser.parseString(reply.body()).asJsonArray.map { it.asJsonObject }
				assertEquals(3, nodes.size)
				assertEquals("ok", nodes.single { it["local"].asBoolean }["status"].asString)
				val remote = nodes.single { it["name"].asString == "worker" }
				assertFalse(remote["local"].asBoolean)
				assertEquals("ok", remote["status"].asString)
				assertTrue(remote["metrics"].asJsonObject["logicalCpuCount"].asInt > 0)
				assertEquals("unavailable", nodes.single { it["name"].asString == "bad-token" }["status"].asString)
			}
		}
	}
}
