package org.qo.action

import io.github.oshai.kotlinlogging.KLogger
import org.qo.Config
import org.qo.cluster.JobRegistry
import org.qo.cluster.RemoteNode
import org.qo.persistence.TestRun
import org.qo.persistence.TestRunRepository
import org.qo.pipeline.ActionExecutionContext
import org.qo.systemUtils.ProgressLogger
import org.qo.systemUtils.SystemCmdExecutor
import java.nio.file.Files
import java.nio.file.Path

class KtsActionApi(
	private val logger: KLogger,
	private val executionContext: ActionExecutionContext,
	private val sys: SystemCmdExecutor = SystemCmdExecutor(),
	private val clusterConfig: Config.Cluster = Config.Cluster(),
	private val remotes: List<Config.Remote> = emptyList(),
	private val jobRegistry: JobRegistry? = null,
	private val testRunRepository: TestRunRepository? = null,
) {
	data class CommandContext(
		val pipeline: String,
		val action: String,
		val trigger: String,
		val workspaceDir: String,
		val actionDir: String,
		val entryPath: String,
		val extra: Map<String, String>,
	)

	data class CommandResult(
		val success: Boolean,
		val exitCode: Int,
		val command: String,
		val stdout: String,
		val stderr: String,
		val timedOut: Boolean,
		val stdoutTruncated: Boolean,
		val stderrTruncated: Boolean,
		val durationMs: Long = 0L,
		val context: CommandContext,
	) {
		val stdoutTrimmed: String
			get() = stdout.trim()

		val stderrTrimmed: String
			get() = stderr.trim()

			fun requireSuccess(): CommandResult {
				if (!success) {
					throw IllegalStateException(
						"Command failed with exitCode=$exitCode timedOut=$timedOut command=$command stderr=${stderrTrimmed.ifBlank { "<empty>" }}"
					)
			}
			return this
		}
	}

	/**
	 * Test-result upload API for user-orchestrated tests. Available in every KTS action:
	 * run whatever tool the script needs, then report the aggregate outcome.
	 */
	val testing: TestingApi by lazy { TestingApi(testRunRepository, executionContext) }

	fun log(message: String) {
		logger.info { message }
	}

	fun warn(message: String) {
		logger.warn { message }
	}

	fun fail(message: String): Nothing {
		throw IllegalStateException(message)
	}

	fun executeByBash(
		command: String,
		context: Map<String, String> = emptyMap(),
	): CommandResult {
		logger.info { "Starting bash command for action=${executionContext.actionName}" }
		val env = executionContext.environmentVariables(context)
		val startedAt = System.currentTimeMillis()
		val result = sys.executeByBash(
			cmd = command,
			environment = env,
			workingDirectory = executionContext.actionDirectory,
			onOutput = { channel, output ->
				if (output.isBlank()) {
					return@executeByBash
				}
				val message = "Action=${executionContext.actionName} bash ${channel.name.lowercase()}: ${output.trimEnd()}"
				if (channel == SystemCmdExecutor.OutputChannel.STDERR) {
					logger.warn { message }
				} else {
					logger.info { message }
				}
			},
		).getOrElse { error ->
			throw IllegalStateException("Failed to start bash command: $command", error)
		}
		return CommandResult(
			success = result.code == 0 && !result.timedOut,
			exitCode = result.code,
			command = command,
			stdout = result.stdout,
			stderr = result.stderr,
			timedOut = result.timedOut,
			stdoutTruncated = result.stdoutTruncated,
			stderrTruncated = result.stderrTruncated,
			durationMs = System.currentTimeMillis() - startedAt,
			context = commandContext(context),
		)
	}

	fun executeSh(
		scriptPath: String,
		context: Map<String, String> = emptyMap(),
	): CommandResult {
		val resolvedScript = resolveScriptPath(scriptPath)
		val env = executionContext.environmentVariables(context)
		val startedAt = System.currentTimeMillis()
		val result = sys.executeBinary(
			cmd = arrayOf("bash", resolvedScript.fileName.toString()),
			environment = env,
			workingDirectory = executionContext.actionDirectory,
		).getOrElse { error ->
			throw IllegalStateException("Failed to start shell script: $scriptPath", error)
		}
		return CommandResult(
			success = result.code == 0 && !result.timedOut,
			exitCode = result.code,
			command = resolvedScript.toString(),
			stdout = result.stdout,
			stderr = result.stderr,
			timedOut = result.timedOut,
			stdoutTruncated = result.stdoutTruncated,
			stderrTruncated = result.stderrTruncated,
			durationMs = System.currentTimeMillis() - startedAt,
			context = commandContext(context),
		)
	}

	fun remote(nodeName: String): RemoteNode {
		val remoteConfig = remotes.firstOrNull { it.name == nodeName }
			?: throw IllegalArgumentException(
				"Remote node '$nodeName' not found in configuration. Available remotes: ${remotes.map { it.name }}"
			)
		return RemoteNode(
			remote = remoteConfig,
			defaultToken = clusterConfig.nodeToken,
		)
	}

	fun remoteByUrl(name: String, url: String, token: String? = null, instanceToken: String? = null): RemoteNode {
		return RemoteNode(
			remote = Config.Remote(name = name, url = url, token = token, instanceToken = instanceToken),
			defaultToken = clusterConfig.nodeToken,
		)
	}

	fun publishArtifact(artifactName: String, filePath: String): Path {
		require(artifactName.isNotBlank()) { "Artifact name cannot be blank." }
		require(filePath.isNotBlank()) { "Artifact filePath cannot be blank." }
		val registry = jobRegistry
			?: throw IllegalStateException("JobRegistry is not configured; cannot publish artifact '$artifactName'.")
		val jobId = executionContext.pipelineContext.jobId
			?: throw IllegalStateException("Current execution is not associated with a job ID; cannot publish artifact '$artifactName'.")

		val candidateAction = executionContext.actionDirectory.resolve(filePath).normalize()
		val candidateWorkspace = executionContext.workspaceRoot.resolve(filePath).normalize()
		val resolvedPath = when {
			candidateAction.toFile().exists() -> candidateAction
			candidateWorkspace.toFile().exists() -> candidateWorkspace
			else -> throw IllegalArgumentException(
				"Artifact file not found: $filePath (checked action dir: $candidateAction, workspace: $candidateWorkspace)"
			)
		}

		val artifactSize = Files.size(resolvedPath)
		val progress = ProgressLogger(
			label = "Publishing artifact '$artifactName'",
			log = { message -> logger.info { message } },
		)
		logger.info {
			"Publishing artifact '$artifactName' by registering existing file $resolvedPath (size=$artifactSize bytes)"
		}
		progress.report(0, artifactSize, force = true)
		registry.registerArtifact(jobId, artifactName, resolvedPath)
		progress.report(artifactSize, artifactSize, force = true)
		logger.info { "Published artifact '$artifactName' for job $jobId from $resolvedPath" }
		return resolvedPath
	}

	private fun resolveScriptPath(scriptPath: String): Path {
		val resolved = executionContext.actionDirectory.resolve(scriptPath).normalize()
		require(resolved.startsWith(executionContext.actionDirectory)) {
			"Script path resolves outside action directory: $scriptPath"
		}
		require(resolved.toFile().isFile) {
			"Shell script not found: $resolved"
		}
		return resolved
	}

	class TestingApi(
		private val repository: TestRunRepository?,
		private val executionContext: ActionExecutionContext,
	) {
		/**
		 * Uploads an aggregate test result. Valid statuses: PASSED, FAILED, ERROR.
		 * Repository/ref/commit are filled from the triggering push event when present.
		 */
		fun submit(
			status: String,
			durationMs: Long,
			exitCode: Int? = null,
			command: String? = null,
			summary: String? = null,
		) {
			val store = repository
				?: throw IllegalStateException("Test result storage is not configured; cannot submit test results.")
			val normalized = status.trim().uppercase()
			require(normalized in TestRun.VALID_STATUSES) {
				"Invalid test status '$status'. Use one of ${TestRun.VALID_STATUSES}."
			}
			val pipelineContext = executionContext.pipelineContext
			val event = pipelineContext.githubPushEvent
			store.insert(
				TestRun(
					id = 0L,
					jobId = pipelineContext.jobId,
					pipelineName = pipelineContext.pipeline.name,
					repository = event?.repository?.name ?: "",
					ref = event?.ref,
					commitSha = event?.after ?: "",
					status = normalized,
					exitCode = exitCode,
					durationMs = durationMs,
					command = command ?: "",
					summary = summary,
					createdAt = System.currentTimeMillis(),
				)
			)
		}

		/** Derives status/exit code/command from a [CommandResult] and uploads it. */
		fun submitFrom(result: CommandResult, durationMs: Long = result.durationMs, summary: String? = null) {
			val status = when {
				result.timedOut -> TestRun.STATUS_ERROR
				result.success -> TestRun.STATUS_PASSED
				else -> TestRun.STATUS_FAILED
			}
			submit(
				status = status,
				durationMs = durationMs,
				exitCode = result.exitCode,
				command = result.command,
				summary = summary,
			)
		}
	}

	private fun commandContext(extra: Map<String, String>): CommandContext {
		return CommandContext(
			pipeline = executionContext.pipelineContext.pipeline.name,
			action = executionContext.actionName,
			trigger = executionContext.pipelineContext.trigger,
			workspaceDir = executionContext.workspaceRoot.toString(),
			actionDir = executionContext.actionDirectory.toString(),
			entryPath = executionContext.entryPath.toString(),
			extra = extra,
		)
	}
}
