package org.qo

import com.google.gson.Gson
import io.ktor.server.engine.EmbeddedServer
import org.qo.pipeline.PipelineService
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CasWebUiApiTest {
	private var server: EmbeddedServer<*, *>? = null
	private val port = 19924
	private val instanceToken = "instance-secret"
	private val client = HttpClient.newHttpClient()
	private val gson = Gson()
	private lateinit var workspace: Path
	private lateinit var pipelineService: PipelineService
	private lateinit var artifactFile: Path

	@BeforeTest
	fun setup() {
		workspace = Files.createTempDirectory("orin-cas-webui")
		workspace.resolve("config.toml").writeText(
			"""
			[Webhook]
			enabled = true
			endpoint = "127.0.0.1"
			port = $port
			githubSecret = "secret"

			[Instance]
			token = "$instanceToken"

			[[Pipeline]]
			name = "deploy"
			enabled = true
			triggers = ["manual"]
			manualToken = "kept-secret"
			actions = []
			""".trimIndent() + "\n"
		)
		artifactFile = workspace.resolve("sample.jar")
		artifactFile.writeText("artifact-bytes")

		pipelineService = PipelineService(
			pipelines = listOf(
				Config.Pipeline(
					name = "deploy",
					enabled = true,
					triggers = listOf("manual"),
					manualToken = "kept-secret",
					actions = emptyList(),
				)
			),
			workspaceRoot = workspace,
			clusterConfig = Config.Cluster(nodeToken = "cluster-secret"),
			remotes = listOf(Config.Remote(name = "Unreachable", url = "http://127.0.0.1:19998", token = "rt")),
		)

		val authConfig = Config.Auth(
			casEnabled = true,
			allowedUids = listOf(1294915648L),
			allowInstanceTokenFallback = true,
		)
		val casAuthenticator = CasAuthenticator(
			authConfig = authConfig,
			accountClient = QapiAccountClient { _, token ->
				when (token) {
					"cas-admin-token" -> QapiAccountLookupResult.Valid(
						QapiAccountProfile("Glowingstone", 1294915648L, "qo", false, "orin")
					)
					"cas-stranger-token" -> QapiAccountLookupResult.Valid(
						QapiAccountProfile("OtherUser", 987654321L, "qo", false, "orin")
					)
					else -> QapiAccountLookupResult.InvalidToken("Invalid token")
				}
			},
		)

		server = WebHook(
			pipelineService = pipelineService,
			githubAuthenticator = GithubWebhookAuthenticator("secret"),
			clusterConfig = Config.Cluster(nodeToken = "cluster-secret"),
			instanceToken = instanceToken,
			authConfig = authConfig,
			webUiConfig = Config.WebUI(
				allowedOrigins = listOf("https://orin.qoriginal.vip", "http://localhost:5173"),
			),
			casAuthenticator = casAuthenticator,
		).createServer(
			Config.Webhook(
				enabled = true,
				endpoint = "127.0.0.1",
				port = port,
				githubSecret = "secret",
			)
		).start(wait = false)
	}

	@AfterTest
	fun tearDown() {
		server?.stop(500, 1000)
		workspace.toFile().deleteRecursively()
	}

	@Test
	fun `auth info is public and cas enforces allowlist and route isolation`() {
		val infoResp = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/auth/info")).GET().build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals(200, infoResp.statusCode())
		val info = gson.fromJson(infoResp.body(), Map::class.java)
		assertEquals(true, info["casEnabled"])
		assertEquals("orin", info["clientId"])

		// Non-allowlisted QO user receives 403 USER_NOT_ALLOWED.
		val forbiddenResp = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/auth/me"))
				.header("Authorization", "Bearer cas-stranger-token")
				.GET()
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals(403, forbiddenResp.statusCode())
		assertEquals("USER_NOT_ALLOWED", gson.fromJson(forbiddenResp.body(), Map::class.java)["code"])

		// Allowlisted CAS admin accesses /api/auth/me.
		val meResp = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/auth/me"))
				.header("Authorization", "Bearer cas-admin-token")
				.GET()
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals(200, meResp.statusCode())
		val me = gson.fromJson(meResp.body(), Map::class.java)
		assertEquals("cas", me["authType"])
		assertEquals("Glowingstone", me["username"])
		assertEquals("orin", me["clientId"])

		// CAS Bearer cannot bypass machine-token guard on /remote/* or /trigger/*.
		val remoteResp = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/remote/jobs/any/status"))
				.header("Authorization", "Bearer cas-admin-token")
				.GET()
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals(401, remoteResp.statusCode())
	}

	@Test
	fun `pipeline hides manualToken, preserves it on blank edit, supports async trigger and api artifacts`() {
		// 1. GET /api/pipelines/{name} does not expose manualToken.
		val detailResp = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/pipelines/deploy"))
				.header("Authorization", "Bearer cas-admin-token")
				.GET()
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals(200, detailResp.statusCode())
		val detail = gson.fromJson(detailResp.body(), Map::class.java)
		assertEquals(true, detail["hasManualToken"])
		assertFalse(detail.containsKey("manualToken"))

		// 2. PUT without manualToken preserves existing manualToken in config.toml.
		val putResp = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/pipelines/deploy"))
				.header("Authorization", "Bearer cas-admin-token")
				.header("Content-Type", "application/json")
				.PUT(HttpRequest.BodyPublishers.ofString("""{"name":"deploy","enabled":true,"triggers":["manual"],"actions":[]}"""))
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals(200, putResp.statusCode())
		assertTrue(workspace.resolve("config.toml").readText().contains("""manualToken = "kept-secret""""))

		// 3. Async trigger by CAS admin works without browser storing manualToken.
		val triggerResp = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/pipelines/deploy/trigger?async=true"))
				.header("Authorization", "Bearer cas-admin-token")
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString("""{"inputs":{"branch":"main"}}"""))
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals(202, triggerResp.statusCode())
		val triggerMap = gson.fromJson(triggerResp.body(), Map::class.java)
		val jobId = triggerMap["jobId"] as String
		assertNotNull(jobId)

		// 4. Download artifact via /api/jobs/{jobId}/artifacts/{artifactName} without nodeToken.
		pipelineService.jobRegistry.registerArtifact(jobId, "sample.jar", artifactFile)
		val artifactResp = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/jobs/$jobId/artifacts/sample.jar"))
				.header("Authorization", "Bearer cas-admin-token")
				.GET()
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals(200, artifactResp.statusCode())
		assertEquals("artifact-bytes", artifactResp.body())

		// 5. Cluster health probe runs server-side.
		val healthResp = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/cluster/nodes/health"))
				.header("Authorization", "Bearer cas-admin-token")
				.GET()
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals(200, healthResp.statusCode())
		val healthList = gson.fromJson(healthResp.body(), List::class.java)
		assertEquals(1, healthList.size)
		assertEquals("OFFLINE / UNREACHABLE", (healthList[0] as Map<*, *>)["status"])
	}

	@Test
	fun `cors allows configured serverless origin and rejects unknown origins`() {
		val allowedPreflight = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/status"))
				.header("Origin", "https://orin.qoriginal.vip")
				.header("Access-Control-Request-Method", "GET")
				.header("Access-Control-Request-Headers", "Authorization")
				.method("OPTIONS", HttpRequest.BodyPublishers.noBody())
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertEquals("https://orin.qoriginal.vip", allowedPreflight.headers().firstValue("Access-Control-Allow-Origin").orElse(null))

		val deniedPreflight = client.send(
			HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/api/status"))
				.header("Origin", "https://evil.example.com")
				.header("Access-Control-Request-Method", "GET")
				.method("OPTIONS", HttpRequest.BodyPublishers.noBody())
				.build(),
			HttpResponse.BodyHandlers.ofString(),
		)
		assertTrue(deniedPreflight.headers().firstValue("Access-Control-Allow-Origin").isEmpty)
	}
}
