package org.qo

import com.google.gson.Gson
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.singlePageApplication
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.qo.cluster.JobStatus
import org.qo.cluster.NodeShells
import org.qo.cluster.clusterShellRoutes
import org.qo.logs.SERVICE_LOG_INGEST_PATH
import org.qo.logs.installServiceLogs
import org.qo.persistence.ActionRunRecord
import org.qo.persistence.ActionRunRepository
import org.qo.persistence.CodeStatsRecord
import org.qo.persistence.CodeStatsRepository
import org.qo.persistence.JobRepository
import org.qo.persistence.StoredJob
import org.qo.persistence.TestRun
import org.qo.persistence.TestRunRepository
import org.qo.pipeline.PipelineService
import java.net.URI

interface Events

@Serializable
data class GithubPushEvent(
	@SerialName("repository")
	val repository: Repository,
	@SerialName("commits")
	val commits: List<Commit>,
	@SerialName("sender")
	val sender: Sender,
	val ref: String? = null,
	val after: String? = null,
	val deleted: Boolean = false,
) : Events{
	@Serializable
	data class Repository(
		@SerialName("name")
		val name: String,
		@SerialName("full_name")
		val full_name: String? = null,
	)

	@Serializable
	data class Commit(
		@SerialName("message")
		val message: String,
		@SerialName("author")
		val author: Author
	) {
		@Serializable
		data class Author(
			@SerialName("name")
			val name: String
		)
	}

	@Serializable
	data class Sender(
		@SerialName("login")
		val login: String
	)
}

class WebHook(
		private val pipelineService: PipelineService = PipelineService(emptyList()),
		private val githubAuthenticator: GithubWebhookAuthenticator? = null,
		private val clusterConfig: Config.Cluster = Config.Cluster(),
		private val instanceToken: String? = null,
		private val authConfig: Config.Auth = Config.Auth(),
		private val webUiConfig: Config.WebUI = Config.WebUI(),
		private val shellConfig: Config.Shell = Config.Shell(),
		private val casAuthenticator: CasAuthenticator? = null,
		private val jobRepository: JobRepository? = null,
		private val testRunRepository: TestRunRepository? = null,
		private val codeStatsRepository: CodeStatsRepository? = null,
		private val actionRunRepository: ActionRunRepository? = null,
		private val serviceLogsConfig: Config.ServiceLogs = Config.ServiceLogs(),
		private val logCollectors: List<Config.LogCollector> = emptyList(),
		private val onStopped: (() -> Unit)? = null,
	) {
	private val gson = Gson()
	private val logger = KotlinLogging.logger("WebHook")

	fun createServer(cfg: Config.Webhook): io.ktor.server.engine.EmbeddedServer<*, *> {
		require(cfg.maxRequestBytes > 0) { "Webhook maxRequestBytes must be positive." }
		val expectedInstanceToken = requireNotNull(instanceToken?.takeIf(String::isNotBlank)) {
			"Instance token must be configured to protect the management API."
		}
		val activeCasAuthenticator = casAuthenticator ?: if (authConfig.casEnabled) CasAuthenticator(authConfig) else null
		logger.info { "Configuring server on ${cfg.endpoint}:${cfg.port}" }
		return embeddedServer(Netty, port = cfg.port, host = cfg.endpoint) {
			install(CORS) {
				if (webUiConfig.allowAnyOrigin || webUiConfig.allowedOrigins.any { it.trim() == "*" }) {
					anyHost()
				} else {
					for (origin in webUiConfig.allowedOrigins) {
						val trimmed = origin.trim()
						if (trimmed.isEmpty()) continue
						val uri = runCatching { URI.create(trimmed) }.getOrNull() ?: continue
						val scheme = uri.scheme?.lowercase() ?: continue
						val host = uri.host ?: continue
						val hostWithPort = if (uri.port > 0) "$host:${uri.port}" else host
						allowHost(hostWithPort, schemes = listOf(scheme))
					}
				}
				allowHeader(HttpHeaders.ContentType)
				allowHeader(HttpHeaders.Authorization)
				allowHeader("X-Orin-Token")
				allowHeader(INSTANCE_TOKEN_HEADER)
				exposeHeader(HttpHeaders.ContentDisposition)
				allowMethod(HttpMethod.Options)
				allowMethod(HttpMethod.Get)
				allowMethod(HttpMethod.Post)
				allowMethod(HttpMethod.Put)
				allowMethod(HttpMethod.Delete)
			}
			intercept(ApplicationCallPipeline.Plugins) {
				val method = call.request.httpMethod
				val path = call.request.path()
				if (!requiresInstanceToken(method, path)) {
					return@intercept
				}
				val root = path.split('/').firstOrNull { it.isNotEmpty() }?.lowercase()
				val instanceAllowedForPath = root != "api" || !authConfig.casEnabled || authConfig.allowInstanceTokenFallback
				val suppliedInstanceToken = call.request.header(INSTANCE_TOKEN_HEADER)?.trim()
				if (instanceAllowedForPath && secureEquals(expectedInstanceToken, suppliedInstanceToken)) {
					call.attributes.put(AUTH_PRINCIPAL_KEY, RequestPrincipal.InstanceToken)
					return@intercept
				}
				if (authConfig.casEnabled && root == "api") {
					val bearerToken = extractBearerToken(call)
					if (bearerToken != null) {
						when (val authResult = activeCasAuthenticator!!.authenticate(bearerToken)) {
							is CasAuthResult.Allowed -> {
								call.attributes.put(AUTH_PRINCIPAL_KEY, RequestPrincipal.CasAdmin(authResult.principal))
								return@intercept
							}
							is CasAuthResult.Unauthorized -> {
								call.respondText(
									gson.toJson(mapOf("code" to authResult.code, "message" to authResult.message)),
									ContentType.Application.Json,
									HttpStatusCode.Unauthorized,
								)
								finish()
								return@intercept
							}
							is CasAuthResult.Forbidden -> {
								call.respondText(
									gson.toJson(mapOf("code" to authResult.code, "message" to authResult.message)),
									ContentType.Application.Json,
									HttpStatusCode.Forbidden,
								)
								finish()
								return@intercept
							}
							is CasAuthResult.UpstreamError -> {
								call.respondText(
									gson.toJson(mapOf("code" to "CAS_UPSTREAM_ERROR", "message" to authResult.message)),
									ContentType.Application.Json,
									HttpStatusCode.ServiceUnavailable,
								)
								finish()
								return@intercept
							}
						}
					}
				}
				call.respondText(
					gson.toJson(
						mapOf(
							"code" to INSTANCE_AUTH_ERROR_CODE,
							"message" to "Instance token or CAS authorization is missing or invalid.",
						)
					),
					ContentType.Application.Json,
					HttpStatusCode.Unauthorized,
				)
				finish()
			}
			val shells = NodeShells(shellConfig, pipelineService.getRemotes())
			monitor.subscribe(ApplicationStopped) { shells.close() }
			val application = this
			routing {
				installServiceLogs(application, serviceLogsConfig, logCollectors, expectedInstanceToken)
				if (onStopped != null) {
					application.monitor.subscribe(ApplicationStopped) { onStopped.invoke() }
				}
				clusterShellRoutes(shells) { call ->
					(call.attributes.getOrNull(AUTH_PRINCIPAL_KEY) as? RequestPrincipal.CasAdmin)?.principal?.uid
				}
				val hasWebUi = Thread.currentThread().contextClassLoader.getResource("web/index.html") != null
				if (hasWebUi) {
					singlePageApplication {
						useResources = true
						filesPath = "web"
						defaultPage = "index.html"
					}
				} else {
					get("/") {
						call.respond(HttpStatusCode.OK, "Orin running")
					}
				}
				get("/api/auth/info") {
					val info = mapOf(
						"casEnabled" to authConfig.casEnabled,
						"allowInstanceToken" to (!authConfig.casEnabled || authConfig.allowInstanceTokenFallback),
						"qapiBaseUrl" to if (authConfig.casEnabled) authConfig.qapiBaseUrl else null,
						"clientId" to "orin",
					)
					call.respondText(gson.toJson(info), ContentType.Application.Json, HttpStatusCode.OK)
				}
				get("/api/auth/me") {
					val principal = call.attributes.getOrNull(AUTH_PRINCIPAL_KEY)
					val body = when (principal) {
						is RequestPrincipal.CasAdmin -> mapOf(
							"authType" to "cas",
							"uid" to principal.principal.uid,
							"username" to principal.principal.username,
							"clientId" to principal.principal.clientId,
						)
						is RequestPrincipal.InstanceToken, null -> mapOf("authType" to "instance")
					}
					call.respondText(gson.toJson(body), ContentType.Application.Json, HttpStatusCode.OK)
				}
				get("/api/status") {
					val queue = pipelineService.getQueueStatus()
					val statusMap = mapOf(
						"status" to "UP",
						"version" to "1.0-SNAPSHOT",
						"queue" to mapOf(
							"capacity" to queue.capacity,
							"queuedCount" to queue.queuedCount,
							"activeCount" to queue.activeCount,
							"completedCount" to queue.completedCount,
						),
						"pipelinesCount" to pipelineService.getPipelines().size,
						"remotesCount" to pipelineService.getRemotes().size,
					)
					call.respond(HttpStatusCode.OK, gson.toJson(statusMap))
				}
				get("/api/pipelines") {
					val metrics = pipelineService.evaluateDurationMetrics()
					val pipelinesList = pipelineService.getPipelines().map { p ->
						mapOf(
							"name" to p.name,
							"enabled" to p.enabled,
							"repository" to p.repository,
							"triggers" to p.triggers,
							"hasManualToken" to !p.manualToken.isNullOrBlank(),
							"actions" to p.actions,
							"autoTest" to p.autoTest,
							"codeStats" to p.codeStats,
							"testTool" to p.testTool,
							"testCommand" to p.testCommand,
							"testAction" to p.testAction,
							"metrics" to metrics.byPipeline[p.name],
						)
					}
					call.respond(HttpStatusCode.OK, gson.toJson(pipelinesList))
				}
				get("/api/pipelines/{name}") {
					val name = call.parameters["name"] ?: run {
						call.respond(HttpStatusCode.BadRequest, "Missing pipeline name.")
						return@get
					}
					val pipeline = pipelineService.getPipeline(name) ?: run {
						call.respond(HttpStatusCode.NotFound, "Pipeline $name not found.")
						return@get
					}
					val metrics = pipelineService.evaluateDurationMetrics()
					val responseMap = mapOf(
						"name" to pipeline.name,
						"enabled" to pipeline.enabled,
						"repository" to pipeline.repository,
						"triggers" to pipeline.triggers,
						"hasManualToken" to !pipeline.manualToken.isNullOrBlank(),
						"actions" to pipeline.actions,
						"autoTest" to pipeline.autoTest,
						"codeStats" to pipeline.codeStats,
						"testTool" to pipeline.testTool,
						"testCommand" to pipeline.testCommand,
						"testAction" to pipeline.testAction,
						"metrics" to metrics.byPipeline[name],
					)
					call.respond(HttpStatusCode.OK, gson.toJson(responseMap))
				}
				post("/api/pipelines") {
					val receivedBody = call.receiveLimitedText(cfg.maxRequestBytes) ?: ""
					// Parse through the payload shape so missing optional fields stay null
					// instead of bypassing Kotlin defaults (Gson reflection).
					val payload = runCatching { gson.fromJson(receivedBody, PipelineUpdatePayload::class.java) }.getOrNull()
					if (payload == null || payload.name.isBlank()) {
						call.respond(HttpStatusCode.BadRequest, "Invalid pipeline payload.")
						return@post
					}
					val pipeline = Config.Pipeline(
						name = payload.name,
						enabled = payload.enabled,
						repository = payload.repository,
						triggers = payload.triggers,
						manualToken = payload.manualToken?.takeIf { it.isNotBlank() },
						actions = payload.actions,
						autoTest = payload.autoTest,
						codeStats = payload.codeStats,
						testTool = payload.testTool ?: "auto",
						testCommand = payload.testCommand,
						testAction = payload.testAction,
					)
					val created = try {
						pipelineService.addPipeline(pipeline)
					} catch (e: IllegalArgumentException) {
						call.respond(HttpStatusCode.BadRequest, e.message ?: "Invalid pipeline payload.")
						return@post
					} catch (e: IllegalStateException) {
						call.respond(HttpStatusCode.InternalServerError, e.message ?: "Failed to persist configuration.")
						return@post
					}
					if (!created) {
						call.respond(HttpStatusCode.Conflict, "Pipeline ${pipeline.name} already exists.")
						return@post
					}
					call.respond(HttpStatusCode.Created, gson.toJson(mapOf("message" to "Pipeline ${pipeline.name} created.")))
				}
				put("/api/pipelines/{name}") {
					val name = call.parameters["name"] ?: run {
						call.respond(HttpStatusCode.BadRequest, "Missing pipeline name.")
						return@put
					}
					val receivedBody = call.receiveLimitedText(cfg.maxRequestBytes) ?: ""
					val payload = runCatching { gson.fromJson(receivedBody, PipelineUpdatePayload::class.java) }.getOrNull()
					if (payload == null || payload.name.isBlank()) {
						call.respond(HttpStatusCode.BadRequest, "Invalid pipeline payload.")
						return@put
					}
					val existing = pipelineService.getPipeline(name)
					val resolvedManualToken = when {
						payload.clearManualToken -> null
						!payload.manualToken.isNullOrBlank() -> payload.manualToken.trim()
						else -> existing?.manualToken
					}
					val pipeline = Config.Pipeline(
						name = payload.name,
						enabled = payload.enabled,
						repository = payload.repository,
						triggers = payload.triggers,
						manualToken = resolvedManualToken,
						actions = payload.actions,
						autoTest = payload.autoTest,
						codeStats = payload.codeStats,
						testTool = payload.testTool ?: "auto",
						testCommand = payload.testCommand,
						testAction = payload.testAction,
					)
					val updated = try {
						pipelineService.updatePipeline(name, pipeline)
					} catch (e: IllegalArgumentException) {
						call.respond(HttpStatusCode.BadRequest, e.message ?: "Invalid pipeline payload.")
						return@put
					} catch (e: IllegalStateException) {
						call.respond(HttpStatusCode.InternalServerError, e.message ?: "Failed to persist configuration.")
						return@put
					}
					if (!updated) {
						call.respond(HttpStatusCode.NotFound, "Pipeline $name not found.")
						return@put
					}
					call.respond(HttpStatusCode.OK, gson.toJson(mapOf("message" to "Pipeline ${pipeline.name} updated.")))
				}
				delete("/api/pipelines/{name}") {
					val name = call.parameters["name"] ?: run {
						call.respond(HttpStatusCode.BadRequest, "Missing pipeline name.")
						return@delete
					}
					val deleted = try {
						pipelineService.deletePipeline(name)
					} catch (e: IllegalStateException) {
						call.respond(HttpStatusCode.InternalServerError, e.message ?: "Failed to persist configuration.")
						return@delete
					}
					if (!deleted) {
						call.respond(HttpStatusCode.NotFound, "Pipeline $name not found.")
						return@delete
					}
					call.respond(HttpStatusCode.OK, gson.toJson(mapOf("message" to "Pipeline $name deleted.")))
				}
				get("/api/metrics/evaluate") {
					val metrics = pipelineService.evaluateDurationMetrics()
					call.respond(HttpStatusCode.OK, gson.toJson(metrics))
				}
				get("/api/actions") {
					val detailsParam = call.request.queryParameters["details"]
					if (detailsParam == "true") {
						call.respond(HttpStatusCode.OK, gson.toJson(pipelineService.getActionSummaries()))
					} else {
						call.respond(HttpStatusCode.OK, gson.toJson(pipelineService.getAvailableActions()))
					}
				}
				get("/api/actions/{name}") {
					val name = call.parameters["name"] ?: run {
						call.respond(HttpStatusCode.BadRequest, "Missing action name.")
						return@get
					}
					val detail = pipelineService.getActionDetail(name)
					if (detail == null) {
						call.respond(HttpStatusCode.NotFound, "Action $name not found.")
						return@get
					}
					call.respond(HttpStatusCode.OK, gson.toJson(detail))
				}
				post("/api/actions") {
					val receivedBody = call.receiveLimitedText(cfg.maxRequestBytes) ?: ""
					val payload = runCatching { gson.fromJson(receivedBody, Map::class.java) }.getOrNull()
					val name = payload?.get("name") as? String ?: ""
					val entry = payload?.get("entry") as? String ?: ""
					val scriptContent = payload?.get("scriptContent") as? String ?: (payload?.get("content") as? String ?: "")
					val manifestContent = payload?.get("manifestContent") as? String
					try {
						pipelineService.saveAction(name, entry, scriptContent, manifestContent)
						call.respond(HttpStatusCode.Created, gson.toJson(mapOf("message" to "Action $name saved successfully.")))
					} catch (e: IllegalArgumentException) {
						call.respond(HttpStatusCode.BadRequest, e.message ?: "Invalid action payload.")
					} catch (e: Exception) {
						call.respond(HttpStatusCode.InternalServerError, e.message ?: "Failed to save action.")
					}
				}
				put("/api/actions/{name}") {
					val pathName = call.parameters["name"] ?: run {
						call.respond(HttpStatusCode.BadRequest, "Missing action name.")
						return@put
					}
					val receivedBody = call.receiveLimitedText(cfg.maxRequestBytes) ?: ""
					val payload = runCatching { gson.fromJson(receivedBody, Map::class.java) }.getOrNull()
					val name = (payload?.get("name") as? String)?.ifBlank { pathName } ?: pathName
					val entry = payload?.get("entry") as? String ?: ""
					val scriptContent = payload?.get("scriptContent") as? String ?: (payload?.get("content") as? String ?: "")
					val manifestContent = payload?.get("manifestContent") as? String
					try {
						pipelineService.saveAction(name, entry, scriptContent, manifestContent)
						call.respond(HttpStatusCode.OK, gson.toJson(mapOf("message" to "Action $name updated successfully.")))
					} catch (e: IllegalArgumentException) {
						call.respond(HttpStatusCode.BadRequest, e.message ?: "Invalid action payload.")
					} catch (e: Exception) {
						call.respond(HttpStatusCode.InternalServerError, e.message ?: "Failed to save action.")
					}
				}
				delete("/api/actions/{name}") {
					val name = call.parameters["name"] ?: run {
						call.respond(HttpStatusCode.BadRequest, "Missing action name.")
						return@delete
					}
					val deleted = pipelineService.deleteAction(name)
					if (!deleted) {
						call.respond(HttpStatusCode.NotFound, "Action $name not found.")
						return@delete
					}
					call.respond(HttpStatusCode.OK, gson.toJson(mapOf("message" to "Action $name deleted.")))
				}
				get("/api/jobs") {
					val registryJobs = pipelineService.jobRegistry.allJobs()
						.sortedByDescending { it.createdAt }
						.map { job -> jobMap(job, includeLogs = false) }
					val historyJobs = jobRepository?.listJobs(limit = 200).orEmpty()
						.map { job -> storedJobMap(job) }
					// Registry holds live jobs; the database holds history. Same id: registry wins.
					val merged = (registryJobs + historyJobs)
						.distinctBy { it["id"] }
						.sortedByDescending { (it["createdAt"] as? Long) ?: 0L }
					call.respond(HttpStatusCode.OK, gson.toJson(merged))
				}
				get("/api/jobs/{jobId}") {
					val jobId = call.parameters["jobId"]
					if (jobId == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing jobId.")
						return@get
					}
					val job = pipelineService.jobRegistry.getJob(jobId)
					if (job != null) {
						val response = jobMap(job, includeLogs = true).toMutableMap()
						response["actionRuns"] = actionRunListPayload(jobId)
						call.respond(HttpStatusCode.OK, gson.toJson(response))
						return@get
					}
					val stored = jobRepository?.getJob(jobId)
					if (stored == null) {
						call.respond(HttpStatusCode.NotFound, "Job $jobId not found.")
						return@get
					}
					val storedResponse = storedJobMap(stored, logs = jobRepository?.getLogLines(jobId)?.joinToString("\n")).toMutableMap()
					storedResponse["actionRuns"] = actionRunListPayload(jobId)
					call.respond(HttpStatusCode.OK, gson.toJson(storedResponse))
				}
				get("/api/jobs/{jobId}/logs") {
					val jobId = call.parameters["jobId"]
					if (jobId == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing jobId.")
						return@get
					}
					val job = pipelineService.jobRegistry.getJob(jobId)
					if (job != null) {
						val responseMap = mapOf(
							"jobId" to job.id,
							"logs" to job.getLogs(),
							"logLines" to job.getLogLines(),
						)
						call.respond(HttpStatusCode.OK, gson.toJson(responseMap))
						return@get
					}
					val stored = jobRepository?.getJob(jobId)
					if (stored == null) {
						call.respond(HttpStatusCode.NotFound, "Job $jobId not found.")
						return@get
					}
					val logLines = jobRepository?.getLogLines(jobId).orEmpty()
					val responseMap = mapOf(
						"jobId" to stored.id,
						"logs" to logLines.joinToString("\n"),
						"logLines" to logLines,
					)
					call.respond(HttpStatusCode.OK, gson.toJson(responseMap))
				}
				get("/api/tests") {
					val repository = testRunRepository
					if (repository == null) {
						call.respond(HttpStatusCode.OK, gson.toJson(emptyList<TestRun>()))
						return@get
					}
					val pipeline = call.request.queryParameters["pipeline"]
					val repo = call.request.queryParameters["repository"]
					val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 50
					val offset = call.request.queryParameters["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
					val runs = repository.list(pipeline = pipeline, repository = repo, limit = limit, offset = offset)
						.map { testRunMap(it) }
					call.respond(HttpStatusCode.OK, gson.toJson(runs))
				}
				get("/api/tests/{id}") {
					val repository = testRunRepository
					val id = call.parameters["id"]?.toLongOrNull()
					if (id == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing or invalid test run id.")
						return@get
					}
					val run = repository?.get(id)
					if (run == null) {
						call.respond(HttpStatusCode.NotFound, "Test run $id not found.")
						return@get
					}
					call.respond(HttpStatusCode.OK, gson.toJson(testRunMap(run)))
				}
				get("/api/code-stats") {
					val repository = codeStatsRepository
					if (repository == null) {
						call.respond(HttpStatusCode.OK, gson.toJson(emptyList<CodeStatsRecord>()))
						return@get
					}
					val pipeline = call.request.queryParameters["pipeline"]
					val repo = call.request.queryParameters["repository"]
					val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 500) ?: 50
					val offset = call.request.queryParameters["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
					val stats = repository.list(pipeline = pipeline, repository = repo, limit = limit, offset = offset)
						.map { codeStatsMap(it) }
					call.respond(HttpStatusCode.OK, gson.toJson(stats))
				}
				get("/api/code-stats/{id}") {
					val repository = codeStatsRepository
					val id = call.parameters["id"]?.toLongOrNull()
					if (id == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing or invalid code stats id.")
						return@get
					}
					val record = repository?.get(id)
					if (record == null) {
						call.respond(HttpStatusCode.NotFound, "Code stats record $id not found.")
						return@get
					}
					call.respond(HttpStatusCode.OK, gson.toJson(codeStatsMap(record)))
				}
				get("/api/jobs/{jobId}/artifacts/{artifactName}") {
					val jobId = call.parameters["jobId"]
					val artifactName = call.parameters["artifactName"]
					if (jobId == null || artifactName == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing jobId or artifactName.")
						return@get
					}
					respondArtifactFile(call, jobId, artifactName)
				}
				post("/api/pipelines/{pipeline}/trigger") {
					val pipelineName = call.parameters["pipeline"]
					if (pipelineName == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing pipeline name.")
						return@post
					}
					val receivedBody = call.receiveLimitedText(cfg.maxRequestBytes) ?: ""
					val request = parseManualTriggerRequest(receivedBody) ?: PipelineService.ManualTriggerRequest()
					val explicitManualToken = request.token ?: extractManualToken(call)
					val finalRequest = request.copy(token = explicitManualToken)
					val asyncMode = call.request.queryParameters["async"]?.toBooleanStrictOrNull() == true
					val result = pipelineService.triggerPipeline(
						name = pipelineName,
						request = finalRequest,
						skipManualTokenCheck = call.attributes.contains(AUTH_PRINCIPAL_KEY),
						async = asyncMode,
					)
					val resp = mapOf(
						"jobId" to result.jobId,
						"status" to result.status.name,
						"message" to result.message,
					)
					when (result.status) {
						PipelineService.ManualTriggerStatus.QUEUED ->
							call.respond(HttpStatusCode.Accepted, gson.toJson(resp))
						PipelineService.ManualTriggerStatus.SUCCESS ->
							call.respond(HttpStatusCode.OK, gson.toJson(resp))
						PipelineService.ManualTriggerStatus.NOT_FOUND ->
							call.respond(HttpStatusCode.NotFound, gson.toJson(resp))
						PipelineService.ManualTriggerStatus.DISABLED ->
							call.respond(HttpStatusCode.Conflict, gson.toJson(resp))
						PipelineService.ManualTriggerStatus.UNAUTHORIZED ->
							call.respond(HttpStatusCode.Unauthorized, gson.toJson(resp))
						PipelineService.ManualTriggerStatus.BUSY ->
							call.respond(HttpStatusCode.TooManyRequests, gson.toJson(resp))
						PipelineService.ManualTriggerStatus.FAILED ->
							call.respond(HttpStatusCode.InternalServerError, gson.toJson(resp))
					}
				}
				get("/api/cluster/nodes") {
					val remotes = pipelineService.getRemotes().map { r ->
						mapOf(
							"name" to r.name,
							"url" to r.url,
							"hasToken" to !r.token.isNullOrBlank(),
						)
					}
					call.respond(HttpStatusCode.OK, gson.toJson(remotes))
				}
				get("/api/cluster/nodes/health") {
					call.respond(HttpStatusCode.OK, gson.toJson(pipelineService.probeRemotes()))
				}
				val systemMonitor = org.qo.cluster.NodeSystemMonitor(pipelineService.getRemotes(), clusterConfig.nodeToken)
				get("/api/cluster/system") {
					call.response.headers.append(HttpHeaders.CacheControl, "no-store")
					call.respondText(gson.toJson(systemMonitor.snapshot()), ContentType.Application.Json)
				}
				get("/remote/system") {
					call.response.headers.append(HttpHeaders.CacheControl, "no-store")
					call.respondText(gson.toJson(systemMonitor.local()), ContentType.Application.Json)
				}
					post("/webhook") {
						handleGithubWebhook(call, cfg)
					}
					post("/webhook/github") {
						handleGithubWebhook(call, cfg)
				}
				post("/trigger/{pipeline}") {
					val pipelineName = call.parameters["pipeline"]
					if (pipelineName == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing pipeline name.")
						return@post
					}
					val receivedBody = call.receiveLimitedText(cfg.maxRequestBytes)
					if (receivedBody == null) {
						call.respond(HttpStatusCode.PayloadTooLarge, "Trigger payload is too large.")
						return@post
					}
					val rawBody = receivedBody.trim()
					val request = parseManualTriggerRequest(rawBody) ?: run {
						call.respond(HttpStatusCode.BadRequest, "Invalid trigger payload.")
						return@post
					}
					val result = pipelineService.triggerPipeline(pipelineName, request)
					when (result.status) {
						PipelineService.ManualTriggerStatus.QUEUED ->
							call.respond(HttpStatusCode.Accepted, result.message)
						PipelineService.ManualTriggerStatus.SUCCESS ->
							call.respond(HttpStatusCode.OK, result.message)
						PipelineService.ManualTriggerStatus.NOT_FOUND ->
							call.respond(HttpStatusCode.NotFound, result.message)
						PipelineService.ManualTriggerStatus.DISABLED ->
							call.respond(HttpStatusCode.Conflict, result.message)
						PipelineService.ManualTriggerStatus.UNAUTHORIZED ->
							call.respond(HttpStatusCode.Unauthorized, result.message)
						PipelineService.ManualTriggerStatus.BUSY ->
							call.respond(HttpStatusCode.TooManyRequests, result.message)
						PipelineService.ManualTriggerStatus.FAILED ->
							call.respond(HttpStatusCode.InternalServerError, result.message)
					}
				}
				post("/remote/trigger/{pipeline}") {
					val pipelineName = call.parameters["pipeline"]
					if (pipelineName == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing pipeline name.")
						return@post
					}
					val token = extractToken(call)
					val receivedBody = call.receiveLimitedText(cfg.maxRequestBytes) ?: ""
					val request = parseClusterTriggerRequest(receivedBody)
					val result = pipelineService.triggerClusterPipeline(
						name = pipelineName,
						inputs = request.inputs,
						token = token,
					)
					when (result.status) {
						PipelineService.ClusterTriggerStatus.ACCEPTED -> {
							val responseMap = mapOf(
								"jobId" to result.jobId,
								"status" to "QUEUED",
								"message" to result.message,
							)
							call.respond(HttpStatusCode.Accepted, gson.toJson(responseMap))
						}
						PipelineService.ClusterTriggerStatus.NOT_FOUND ->
							call.respond(HttpStatusCode.NotFound, result.message)
						PipelineService.ClusterTriggerStatus.DISABLED ->
							call.respond(HttpStatusCode.Conflict, result.message)
						PipelineService.ClusterTriggerStatus.UNAUTHORIZED ->
							call.respond(HttpStatusCode.Unauthorized, result.message)
						PipelineService.ClusterTriggerStatus.BUSY ->
							call.respond(HttpStatusCode.TooManyRequests, result.message)
					}
				}
				get("/remote/jobs/{jobId}/status") {
					val jobId = call.parameters["jobId"]
					if (jobId == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing jobId.")
						return@get
					}
					val token = extractToken(call)
					if (!verifyClusterToken(token)) {
						call.respond(HttpStatusCode.Unauthorized, "Unauthorized")
						return@get
					}
					val job = pipelineService.jobRegistry.getJob(jobId)
					if (job == null) {
						call.respond(HttpStatusCode.NotFound, "Job $jobId not found.")
						return@get
					}
					val responseMap = mapOf(
						"id" to job.id,
						"pipeline" to job.pipelineName,
						"status" to job.status.name,
						"message" to job.message,
						"artifacts" to job.artifacts.keys.toList(),
					)
					call.respond(HttpStatusCode.OK, gson.toJson(responseMap))
				}
				get("/remote/jobs/{jobId}/artifacts/{artifactName}") {
					val jobId = call.parameters["jobId"]
					val artifactName = call.parameters["artifactName"]
					if (jobId == null || artifactName == null) {
						call.respond(HttpStatusCode.BadRequest, "Missing jobId or artifactName.")
						return@get
					}
					val token = extractToken(call)
					if (!verifyClusterToken(token)) {
						call.respond(HttpStatusCode.Unauthorized, "Unauthorized")
						return@get
					}
					respondArtifactFile(call, jobId, artifactName)
				}
			}
		}
	}

	private suspend fun respondArtifactFile(call: ApplicationCall, jobId: String, artifactName: String) {
		val job = pipelineService.jobRegistry.getJob(jobId)
		if (job == null) {
			call.respond(HttpStatusCode.NotFound, "Job $jobId not found.")
			return
		}
		val artifactPath = job.artifacts[artifactName]
		if (artifactPath == null || !artifactPath.toFile().exists()) {
			call.respond(HttpStatusCode.NotFound, "Artifact '$artifactName' not found for job $jobId.")
			return
		}
		call.respondFile(artifactPath.toFile())
	}

	private fun jobMap(job: org.qo.cluster.JobInfo, includeLogs: Boolean): Map<String, Any?> {
		val duration = job.completedAt?.let { it - job.createdAt }
		val map = linkedMapOf<String, Any?>(
			"id" to job.id,
			"pipelineName" to job.pipelineName,
			"trigger" to job.trigger,
			"inputs" to job.inputs,
			"status" to job.status.name,
			"message" to job.message,
			"artifacts" to job.artifacts.keys.toList(),
			"createdAt" to job.createdAt,
			"completedAt" to job.completedAt,
			"durationMs" to duration,
		)
		if (includeLogs) {
			map["logs"] = job.getLogs()
		}
		return map
	}

	private fun storedJobMap(job: StoredJob, logs: String? = null): Map<String, Any?> {
		val duration = job.completedAt?.let { it - job.createdAt }
		val map = linkedMapOf<String, Any?>(
			"id" to job.id,
			"pipelineName" to job.pipelineName,
			"trigger" to job.trigger,
			"inputs" to job.inputs,
			"status" to job.status,
			"message" to job.message,
			"artifacts" to emptyList<String>(),
			"createdAt" to job.createdAt,
			"completedAt" to job.completedAt,
			"durationMs" to duration,
		)
		if (logs != null) {
			map["logs"] = logs
		}
		return map
	}

	private fun testRunMap(run: TestRun): Map<String, Any?> = linkedMapOf(
		"id" to run.id,
		"jobId" to run.jobId,
		"pipelineName" to run.pipelineName,
		"repository" to run.repository,
		"ref" to run.ref,
		"commitSha" to run.commitSha,
		"status" to run.status,
		"exitCode" to run.exitCode,
		"durationMs" to run.durationMs,
		"command" to run.command,
		"summary" to run.summary,
		"createdAt" to run.createdAt,
	)

	private fun codeStatsMap(record: CodeStatsRecord): Map<String, Any?> = linkedMapOf(
		"id" to record.id,
		"jobId" to record.jobId,
		"pipelineName" to record.pipelineName,
		"repository" to record.repository,
		"ref" to record.ref,
		"commitSha" to record.commitSha,
		"totalLines" to record.totalLines,
		"fileCount" to record.fileCount,
		"languageBreakdown" to record.languageBreakdown,
		"createdAt" to record.createdAt,
	)

	private fun actionRunListPayload(jobId: String): List<Map<String, Any?>> =
		actionRunRepository?.listForJob(jobId)?.map { run -> actionRunMap(run) }.orEmpty()

	private fun actionRunMap(run: ActionRunRecord): Map<String, Any?> = linkedMapOf(
		"id" to run.id,
		"jobId" to run.jobId,
		"pipelineName" to run.pipelineName,
		"actionName" to run.actionName,
		"actionIndex" to run.actionIndex,
		"status" to run.status,
		"error" to run.error,
		"startedAt" to run.startedAt,
		"completedAt" to run.completedAt,
		"durationMs" to run.durationMs,
	)

	fun runWebhookEndpoint(cfg: Config.Webhook) {
		requireNotNull(githubAuthenticator) {
			"Github webhook authentication must be configured before starting the endpoint."
		}
		createServer(cfg).start(wait = true)
	}

	private suspend fun handleGithubWebhook(call: ApplicationCall, cfg: Config.Webhook) {
		val eventType = call.request.header(GITHUB_EVENT_HEADER)
		if (eventType != GITHUB_PUSH_EVENT && eventType != "ping") {
			call.respond(HttpStatusCode.BadRequest, "Unsupported or missing Github event type.")
			return
		}
		val payload = call.receiveLimitedText(cfg.maxRequestBytes)
		if (payload == null) {
			call.respond(HttpStatusCode.PayloadTooLarge, "Webhook payload is too large.")
			return
		}
		if (!requireNotNull(githubAuthenticator).verify(
				payload = payload,
				signatureHeader = call.request.header(GITHUB_SIGNATURE_HEADER),
			)
		) {
			logger.warn { "Rejected Github webhook with an invalid signature." }
			call.respond(HttpStatusCode.Unauthorized, "Invalid Github webhook signature.")
			return
		}
		if (eventType == "ping") {
			call.respond(HttpStatusCode.OK, "Orin webhook ready")
			return
		}
		val accepted = try {
			parseGithubWebHook(payload)
		} catch (_: PipelineService.PipelineQueueFullException) {
			call.respond(HttpStatusCode.ServiceUnavailable, "Pipeline queue is full. Retry later.")
			return
		}
		if (accepted) {
			call.respond(HttpStatusCode.Accepted)
		} else {
			call.respond(HttpStatusCode.BadRequest, "Invalid Github push payload.")
		}
	}

	private suspend fun ApplicationCall.receiveLimitedText(maxRequestBytes: Long): String? {
		val declaredLength = request.header(HttpHeaders.ContentLength)?.toLongOrNull()
		if (declaredLength != null && declaredLength > maxRequestBytes) {
			return null
		}
		val payload = receiveText()
		return payload.takeIf { it.toByteArray(Charsets.UTF_8).size <= maxRequestBytes }
	}

	fun parseGithubWebHook(payload: String): Boolean {
		val event = runCatching {
			val event = requireNotNull(gson.fromJson(payload, GithubPushEvent::class.java))
			require(event.repository.name.isNotBlank()) { "Repository name is missing." }
			require(event.sender.login.isNotBlank()) { "Sender login is missing." }
			event.commits.forEach { commit ->
				require(commit.message.isNotBlank()) { "Commit message is missing." }
				require(commit.author.name.isNotBlank()) { "Commit author is missing." }
			}
			event
		}.getOrElse { error ->
			logger.warn(error) { "Rejected invalid Github webhook payload." }
			return false
		}
		logger.info {
			"Received Github PUSH Webhook for repository: ${event.repository.name}"
		}
		logger.debug {
			"Dispatching GithubPushEvent to registered processors"
		}
		val processorCount = ActionsDiscover.dispatch(event)
		if (processorCount == 0) {
			logger.warn { "No processors registered for GithubPushEvent" }
		}
		return true
	}

	fun parseManualTriggerRequest(payload: String): PipelineService.ManualTriggerRequest? {
		if (payload.isBlank()) {
			return PipelineService.ManualTriggerRequest()
		}
		return runCatching {
			gson.fromJson(payload, PipelineService.ManualTriggerRequest::class.java)
		}.onFailure {
			logger.warn(it) { "Rejected invalid manual trigger payload." }
		}.getOrNull()
	}

	data class ClusterTriggerPayload(
		val inputs: Map<String, String> = emptyMap(),
	)

	data class PipelineUpdatePayload(
		val name: String = "",
		val enabled: Boolean = true,
		val repository: String? = null,
		val triggers: List<String> = emptyList(),
		val manualToken: String? = null,
		val clearManualToken: Boolean = false,
		val actions: List<String> = emptyList(),
		val autoTest: Boolean = false,
		val codeStats: Boolean = false,
		val testTool: String? = null,
		val testCommand: String? = null,
		val testAction: String? = null,
	)

	sealed interface RequestPrincipal {
		data object InstanceToken : RequestPrincipal
		data class CasAdmin(val principal: CasPrincipal) : RequestPrincipal
	}

	fun parseClusterTriggerRequest(payload: String): ClusterTriggerPayload {
		if (payload.isBlank()) {
			return ClusterTriggerPayload()
		}
		return runCatching {
			gson.fromJson(payload, ClusterTriggerPayload::class.java)
		}.getOrElse {
			ClusterTriggerPayload()
		}
	}

	private fun extractBearerToken(call: ApplicationCall): String? {
		val authHeader = call.request.header(HttpHeaders.Authorization) ?: return null
		if (!authHeader.startsWith("Bearer ", ignoreCase = true)) {
			return null
		}
		return authHeader.substring(7).trim().takeIf { it.isNotEmpty() }
	}

	private fun extractManualToken(call: ApplicationCall): String? {
		val customHeader = call.request.header("X-Orin-Token")
		if (!customHeader.isNullOrBlank()) {
			return customHeader.trim()
		}
		val queryToken = call.request.queryParameters["token"]
		if (!queryToken.isNullOrBlank()) {
			return queryToken.trim()
		}
		return null
	}

	private fun extractToken(call: ApplicationCall): String? {
		return extractBearerToken(call) ?: extractManualToken(call)
	}

	private fun verifyClusterToken(token: String?): Boolean {
		val expected = clusterConfig.nodeToken?.takeIf(String::isNotBlank) ?: return true
		return secureEquals(expected, token)
	}

	companion object {
		private const val GITHUB_EVENT_HEADER = "X-GitHub-Event"
		private const val GITHUB_SIGNATURE_HEADER = "X-Hub-Signature-256"
		private const val GITHUB_PUSH_EVENT = "push"
		const val INSTANCE_AUTH_ERROR_CODE = "INSTANCE_AUTH"
		private val AUTH_PRINCIPAL_KEY = AttributeKey<RequestPrincipal>("OrinAuthPrincipal")
		private val PROTECTED_ROOTS = setOf("api", "remote", "trigger")

		// GitHub deliveries authenticate with their own HMAC signature; static assets, auth discovery, and CORS preflights are public.
		internal fun requiresInstanceToken(method: HttpMethod, path: String): Boolean {
			if (method == HttpMethod.Post && path == SERVICE_LOG_INGEST_PATH) return false
			val segments = path.split('/').filter { it.isNotEmpty() }
			val root = segments.firstOrNull()?.lowercase()
			return when {
				method == HttpMethod.Options -> false
				root == "webhook" -> false
				(method == HttpMethod.Get || method == HttpMethod.Head) &&
					segments.size == 3 &&
					segments[0].equals("api", ignoreCase = true) &&
					segments[1].equals("auth", ignoreCase = true) &&
					segments[2].equals("info", ignoreCase = true) -> false
				root in PROTECTED_ROOTS -> true
				else -> method != HttpMethod.Get && method != HttpMethod.Head
			}
		}
	}
}
