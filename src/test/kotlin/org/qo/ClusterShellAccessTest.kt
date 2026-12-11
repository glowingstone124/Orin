package org.qo

import kotlinx.coroutines.runBlocking
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ClusterShellAccessTest {
	@Test
	fun `default configuration never allows a shell via instance token`() {
		val token = "fixture-instance-token"
		val server = WebHook(instanceToken = token)
			.createServer(Config.Webhook(true, "127.0.0.1", 0, "fixture-webhook"))
			.start(wait = false)
		try {
			val port = runBlocking { server.engine.resolvedConnectors().single().port }
			val client = HttpClient.newHttpClient()
			fun connect(path: String, credential: String?): Int {
				val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
					.timeout(Duration.ofSeconds(5))
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString("""{"node":null,"rows":24,"cols":80}"""))
				if (credential != null) request.header(INSTANCE_TOKEN_HEADER, credential)
				return client.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode()
			}
			for (path in listOf("/api/cluster/shell/sessions", "/remote/shell/sessions")) {
				assertEquals(401, connect(path, null))
				val status = connect(path, token)
				assertTrue(status in setOf(403, 404), "$path accepted an instance token: HTTP $status")
			}
		} finally {
			server.stop(500, 1_000)
		}
	}
}
