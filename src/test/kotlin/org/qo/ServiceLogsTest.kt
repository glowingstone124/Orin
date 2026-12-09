package org.qo

import com.google.gson.Gson
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.qo.logs.FileLogSource
import org.qo.logs.LogEvent
import org.qo.logs.SERVICE_LOG_INGEST_PATH
import org.qo.logs.SERVICE_LOG_NODE_HEADER
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.StandardOpenOption.APPEND
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServiceLogsTest {
	@Test
	fun `ingest credentials are scoped and repeated logs stay paginable`() {
		val dir = Files.createTempDirectory("orin-service-logs-test")
		val writerToken = "t".repeat(32)
		val instanceToken = "instance-test-token"
		val server = WebHook(
			instanceToken = instanceToken,
			serviceLogsConfig = Config.ServiceLogs(enabled = true, path = dir.resolve("logs.db").toString(), maxEntries = 3),
			logCollectors = listOf(Config.LogCollector("node-a", writerToken, listOf("qbot"))),
		).createServer(Config.Webhook(true, "127.0.0.1", 0, "test")).start(wait = false)
		try {
			val port = runBlocking { server.engine.resolvedConnectors().single().port }
			val client = HttpClient.newHttpClient()
			val gson = Gson()
			fun push(events: List<LogEvent>, token: String = writerToken, node: String = "node-a"): Int {
				val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$SERVICE_LOG_INGEST_PATH"))
					.header(SERVICE_LOG_NODE_HEADER, node)
					.header("Authorization", "Bearer $token")
					.POST(HttpRequest.BodyPublishers.ofString(gson.toJson(events)))
					.build()
				return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
			}
			fun query(path: String, token: String = instanceToken): HttpResponse<String> {
				val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/service-logs$path"))
					.header(INSTANCE_TOKEN_HEADER, token)
					.build()
				return client.send(request, HttpResponse.BodyHandlers.ofString())
			}
			val events = (1..4).map { index ->
				LogEvent(UUID.randomUUID().toString(), "qbot", 1234, "ERROR", "toolcall_failure $index")
			}
			assertEquals(401, push(events, token = instanceToken))
			assertEquals(401, push(events, node = "node-b"))
			assertEquals(400, push(listOf(events[0], events[1].copy(service = "api"))))
			assertEquals(204, push(events))
			assertEquals(204, push(events.drop(1)))
			assertEquals(401, query("", writerToken).statusCode())
			val sources = query("/sources")
			assertEquals("no-store", sources.headers().firstValue("Cache-Control").get())
			assertFalse(sources.body().contains(writerToken))
			val latest = JsonParser.parseString(query("?limit=1&level=ERROR&q=TOOLCALL").body()).asJsonObject
			assertTrue(latest["hasMore"].asBoolean)
			assertEquals("toolcall_failure 4", latest["entries"].asJsonArray[0].asJsonObject["message"].asString)
			val older = JsonParser.parseString(query("?before=${latest["cursor"].asLong}").body()).asJsonObject
			assertEquals(listOf("toolcall_failure 3", "toolcall_failure 2"),
				older["entries"].asJsonArray.map { it.asJsonObject["message"].asString })
			val after = JsonParser.parseString(query("?after=0&limit=1").body()).asJsonObject
			assertEquals("toolcall_failure 2", after["entries"].asJsonArray[0].asJsonObject["message"].asString)
			assertEquals(2L, after["cursor"].asLong)
		} finally {
			server.stop(200, 1_000)
			dir.toFile().deleteRecursively()
		}
	}

	@Test
	fun `file source preserves partial lines and follows a renamed log`() {
		val dir = Files.createTempDirectory("orin-tail-test")
		val path = dir.resolve("latest.log")
		try {
			Files.writeString(path, "[INFO] start\n[WARN] par")
			FileLogSource("survival", path).use { source ->
				val initial = source.poll(null)
				assertEquals(listOf("INFO"), initial.events.map { it.level })
				Files.writeString(path, "tial\n", APPEND)
				val complete = source.poll(initial.cursor)
				assertEquals("[WARN] partial", complete.events.single().message)
				Files.writeString(path, "last old line\n", APPEND)
				Files.move(path, dir.resolve("old.log"))
				Files.writeString(path, "[ERROR] 新文件\n")
				val old = source.poll(complete.cursor)
				assertEquals("last old line", old.events.single().message)
				val rotated = source.poll(old.cursor)
				assertTrue(rotated.events.isEmpty())
				val next = source.poll(rotated.cursor)
				assertEquals("[ERROR] 新文件", next.events.single().message)
				assertEquals("ERROR", next.events.single().level)
			}
		} finally {
			dir.toFile().deleteRecursively()
		}
	}
}
