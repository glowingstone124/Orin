package org.qo

import com.akuleshov7.ktoml.Toml
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.decodeFromString
import org.qo.action.DefaultGithubPreprocessor
import org.qo.git.GitService
import org.qo.logs.runLogCollector
import org.qo.persistence.ActionRunRepository
import org.qo.persistence.CodeStatsRepository
import org.qo.persistence.Database
import org.qo.persistence.JobRepository
import org.qo.persistence.ReleaseGuard
import org.qo.persistence.TestRunRepository
import org.qo.pipeline.PipelineService
import org.qo.systemUtils.SystemCmdExecutor
import org.qo.systemUtils.Util
import java.nio.file.Files
import java.nio.file.Paths
import java.time.Duration

private val logger = KotlinLogging.logger("Main")

fun main(args: Array<String>) {
	if (args.firstOrNull() == "--collect-logs") {
		require(args.size == 2) { "Usage: orin --collect-logs /path/to/collector.toml" }
		runLogCollector(Paths.get(args[1]))
		return
	}
	logger.info { "Project Orin starting..." }
	if (!Util.isPosixLikeOs()) {
		logger.warn { "OS is not supported. Some features may not work properly." }
	}
	if (!Util.hasBash()) {
		logger.warn { "Bash not found. Some features may not work properly." }
	}
	val cfg = Toml.decodeFromString<Config.Cfg>(Files.readString(Paths.get("config.toml")))
	val workspaceRoot = Paths.get("").toAbsolutePath().normalize()
	val releaseGuard = if (cfg.release.enabled) ReleaseGuard(workspaceRoot, cfg) else null
	if (args.firstOrNull() == "--stage-release") {
		require(args.size == 2) { "Usage: orin --stage-release /path/to/Orin-all.jar" }
		requireNotNull(releaseGuard) { "[Release] enabled must be true." }.stage(Paths.get(args[1]))
		return
	}
	cfg.pipelines
		.filter { it.enabled && it.triggers.contains(PipelineService.MANUAL_TRIGGER) }
		.forEach { pipeline ->
			require(!pipeline.manualToken.isNullOrBlank()) {
				"Manual trigger authentication is not configured for pipeline ${pipeline.name}."
			}
		}
	cfg.pipelines
		.filter { it.enabled && it.autoTest }
		.forEach { pipeline ->
			val tool = pipeline.testTool.trim().lowercase().ifBlank { "auto" }
			require(tool in PipelineService.TEST_TOOLS) {
				"Pipeline ${pipeline.name} has invalid testTool '$tool'."
			}
			if (tool == "custom") {
				require(!pipeline.testCommand.isNullOrBlank()) {
					"Pipeline ${pipeline.name} uses testTool=custom but testCommand is missing."
				}
			}
			if (tool == "action") {
				require(!pipeline.testAction.isNullOrBlank()) {
					"Pipeline ${pipeline.name} uses testTool=action but testAction is missing."
				}
			}
		}
	if (cfg.pipelines.any { it.enabled && it.autoTest } && !Util.hasGit()) {
		logger.warn { "Git not found. Auto test jobs require the git CLI and will fail until it is installed." }
	}
	val releaseSnapshot = releaseGuard?.beforeOpen()
	val persistenceReady = Database.init(cfg.database.path)
	require(releaseGuard == null || persistenceReady) { "Release protection requires the jobs database." }
	val jobRepository = if (persistenceReady) JobRepository(cfg.database.retentionDays) else null
	if (releaseGuard != null) releaseGuard.verifyStartup(releaseSnapshot, requireNotNull(jobRepository))
	val testRunRepository = if (persistenceReady) TestRunRepository() else null
	val codeStatsRepository = if (persistenceReady) CodeStatsRepository() else null
	val actionRunRepository = if (persistenceReady) ActionRunRepository() else null
	val gitService = GitService(
		executor = SystemCmdExecutor(
			timeout = Duration.ofSeconds(cfg.runner.actionTimeoutSeconds),
			maxOutputBytes = cfg.runner.maxOutputBytes,
		),
		reposRoot = workspaceRoot.resolve("repos"),
		token = cfg.git.token,
	)
	val pipelineService = PipelineService(
		pipelines = cfg.pipelines,
		systemCmdExecutor = SystemCmdExecutor(
			timeout = Duration.ofSeconds(cfg.runner.actionTimeoutSeconds),
			maxOutputBytes = cfg.runner.maxOutputBytes,
		),
		clusterConfig = cfg.cluster,
		remotes = cfg.remotes,
		jobRegistry = org.qo.cluster.JobRegistry(jobRepository),
		queueCapacity = cfg.runner.queueCapacity,
		gitService = gitService,
		testRunRepository = testRunRepository,
		codeStatsRepository = codeStatsRepository,
		actionRunRepository = actionRunRepository,
	)
	ActionsDiscover.register(GithubPushEvent::class.java, DefaultGithubPreprocessor(pipelineService))
	if (cfg.auth.casEnabled) {
		require(cfg.auth.qapiBaseUrl.isNotBlank()) {
			"[Auth] qapiBaseUrl must not be empty when CAS authentication is enabled."
		}
		require(cfg.auth.cacheTtlSeconds >= 0) {
			"[Auth] cacheTtlSeconds must be non-negative."
		}
		require(cfg.auth.allowedUids.isNotEmpty() || cfg.auth.allowedUsernames.isNotEmpty()) {
			"[Auth] allowedUids or allowedUsernames must be configured when CAS authentication is enabled."
		}
	}
	if (cfg.webhook.enabled) {
		require(cfg.webhook.githubSecret.isNotBlank()) {
			"Webhook is enabled but githubSecret is missing or empty."
		}
		require(!cfg.instance.token.isNullOrBlank()) {
			"[Instance] token is missing or empty. It is required to protect the management API."
		}
		logger.info { "Webhook enabled" }
		WebHook(
			pipelineService = pipelineService,
			githubAuthenticator = GithubWebhookAuthenticator(cfg.webhook.githubSecret),
			clusterConfig = cfg.cluster,
			instanceToken = cfg.instance.token,
			authConfig = cfg.auth,
			webUiConfig = cfg.webUi,
			shellConfig = cfg.shell,
			casAuthenticator = if (cfg.auth.casEnabled) CasAuthenticator(cfg.auth) else null,
			jobRepository = jobRepository,
			testRunRepository = testRunRepository,
			codeStatsRepository = codeStatsRepository,
			actionRunRepository = actionRunRepository,
			serviceLogsConfig = cfg.serviceLogs,
			logCollectors = cfg.logCollectors,
			onStopped = releaseGuard?.let { guard ->
				{
					pipelineService.drainForShutdown()
					guard.backupAfterShutdown()
				}
			},
		).runWebhookEndpoint(cfg.webhook)
	}
}
