package org.qo

import com.google.gson.JsonParser
import io.ktor.server.engine.EmbeddedServer
import kotlinx.coroutines.runBlocking
import org.qo.pipeline.PipelineService
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClusterShellPtyTest {
	private data class Node(val server: EmbeddedServer<*, *>, val url: String) : AutoCloseable {
		override fun close() = server.stop(500, 1_000)
	}
	private val client = HttpClient.newHttpClient()
	private val path = "/api/cluster/shell/sessions"

	private fun node(hook: WebHook): Node {
		val server = hook.createServer(Config.Webhook(true, "127.0.0.1", 0, "fixture-webhook")).start(wait = false)
		val port = runBlocking { server.engine.resolvedConnectors().single().port }
		return Node(server, "http://127.0.0.1:$port")
	}

	private fun send(node: Node, path: String, method: String, bearer: String? = null,
					 instance: String? = null, data: String? = null): HttpResponse<String> {
		val request = HttpRequest.newBuilder(URI.create(node.url + path))
			.timeout(Duration.ofSeconds(8)).header("Content-Type", "application/json")
		if (bearer != null) request.header("Authorization", "Bearer $bearer")
		if (instance != null) request.header(INSTANCE_TOKEN_HEADER, instance)
		return client.send(request.method(method, data?.let(HttpRequest.BodyPublishers::ofString)
			?: HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString())
	}

	@Test
	fun `authorized browser drives a real remote terminal and other users cannot read it`() {
		if (System.getProperty("os.name").startsWith("Windows")) return
		val python = listOf("/opt/homebrew/bin/python3", "/usr/bin/python3", "/usr/local/bin/python3")
			.firstOrNull { Files.isExecutable(Path.of(it)) } ?: error("Python 3 is required for the PTY test")
		val shared = "fixture-worker-shell-secret-0123456789"
		val workerToken = "fixture-worker-instance"
		val auth = Config.Auth(casEnabled = true, allowedUids = listOf(11, 12, 13))
		val cas = CasAuthenticator(auth, QapiAccountClient { _, token ->
			val uid = mapOf("fixture-owner" to 11L, "fixture-other" to 12L, "fixture-read-only" to 13L)[token]
			if (uid == null) QapiAccountLookupResult.InvalidToken("invalid fixture")
			else QapiAccountLookupResult.Valid(QapiAccountProfile("fixture$uid", uid, "qo", false, "orin"))
		})
		node(WebHook(instanceToken = workerToken,
			shellConfig = Config.Shell(enabled = true, remoteToken = shared, pythonExecutable = python))).use { worker ->
			val remotes = PipelineService(emptyList(), remotes = listOf(
				Config.Remote("worker", worker.url, instanceToken = workerToken, shellToken = shared),
			))
			node(WebHook(pipelineService = remotes, instanceToken = "fixture-controller",
				authConfig = auth, casAuthenticator = cas,
				shellConfig = Config.Shell(enabled = true, allowedUids = listOf(11, 12)))).use { controller ->
				val params = """{"node":"worker","rows":20,"cols":80}"""
				assertEquals(403, send(worker, "/remote/shell/sessions", "POST",
					instance = workerToken, data = """{"rows":20,"cols":80}""").statusCode())
				assertEquals(403, send(controller, path, "POST", instance = "fixture-controller", data = params).statusCode())
				assertEquals(403, send(controller, path, "POST", "fixture-read-only", data = params).statusCode())
				assertEquals(404, send(controller, path, "POST", "fixture-owner",
					data = """{"node":"https://not-a-configured-worker.invalid","rows":20,"cols":80}""").statusCode())
				val reply = send(controller, path, "POST", "fixture-owner", data = params)
				assertEquals(201, reply.statusCode(), reply.body())
				val session = path + "/" + JsonParser.parseString(reply.body()).asJsonObject["sessionId"].asString
				try {
					assertEquals(404, send(controller, "$session/output", "GET", "fixture-other").statusCode())
					assertEquals(404, send(controller, session, "DELETE", "fixture-other").statusCode())
					assertEquals(404, send(controller, "$session/events", "GET", "fixture-other").statusCode())
					val stream = client.send(HttpRequest.newBuilder(URI.create(controller.url + "$session/events"))
						.timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer fixture-owner")
						.header("Accept", "text/event-stream").GET().build(), HttpResponse.BodyHandlers.ofInputStream())
					assertEquals(200, stream.statusCode())
					assertTrue(stream.headers().firstValue("content-type").orElse("").startsWith("text/event-stream"))
					val captured = ByteArrayOutputStream()
					var offset = 0L
					fun input(text: String) {
						val encoded = Base64.getEncoder().encodeToString(text.toByteArray())
						assertEquals(204, send(controller, "$session/input", "POST", "fixture-owner",
							data = """{"data":"$encoded"}""").statusCode())
					}
					stream.body().bufferedReader().use { output ->
						val checks = java.util.concurrent.FutureTask {
							fun waitFor(pattern: Regex, exitCode: Int? = null) {
								while (true) {
									val line = output.readLine() ?: error("Stream ended before $pattern")
									if (!line.startsWith("data: ")) continue
									val event = JsonParser.parseString(line.removePrefix("data: ")).asJsonObject
									val bytes = Base64.getDecoder().decode(event["data"].asString)
									offset += bytes.size
									assertEquals(offset, event["offset"].asLong)
									captured.write(bytes)
									if (exitCode != null && !event["closed"].asBoolean) continue
									if (!pattern.containsMatchIn(captured.toString(Charsets.UTF_8))) continue
									if (exitCode != null) assertEquals(exitCode, event["exitCode"].asInt)
									return
								}
							}
							input("stty size\r")
							waitFor(Regex("(?m)^20 80\r?$"))
							input("echo bash-\$BASH_VERSION\r")
							waitFor(Regex("(?m)^bash-[0-9]+\\.[0-9]+"))
							assertEquals(204, send(controller, "$session/resize", "POST", "fixture-owner",
								data = """{"rows":33,"cols":101}""").statusCode())
							input("stty size\r")
							waitFor(Regex("(?m)^33 101\r?$"))
							input("sleep 30\r")
							waitFor(Regex("sleep 30"))
							Thread.sleep(180)
							input("\u0003")
							input("echo fixture-signal-returned\r")
							waitFor(Regex("(?m)^fixture-signal-returned\r?$"))
							input("exit 7\r")
							waitFor(Regex("exit 7"), exitCode = 7)
						}
						Thread.startVirtualThread(checks)
						checks.get(12, java.util.concurrent.TimeUnit.SECONDS)
					}
				} finally {
					assertEquals(204, send(controller, session, "DELETE", "fixture-owner").statusCode())
				}
				assertEquals(404, send(controller, "$session/output", "GET", "fixture-owner").statusCode())
			}
		}
	}
}
