package org.qo.git

import io.github.oshai.kotlinlogging.KotlinLogging
import org.qo.systemUtils.SystemCmdExecutor
import java.nio.file.Files
import java.nio.file.Path

/**
 * Maintains one clone per repository under [reposRoot] and checks out pushed commits.
 * All commands run through the bounded [SystemCmdExecutor]; the access token is passed
 * to git via an environment variable so it never appears in the command line or logs.
 */
class GitService(
	private val executor: SystemCmdExecutor,
	private val reposRoot: Path,
	private val token: String? = null,
) {
	private val logger = KotlinLogging.logger("GitService")
	private val lock = Any()

	fun repositoryDir(fullName: String): Path = reposRoot.resolve(repoNameOf(fullName))

	/**
	 * Clones the repository on first use, then fetches on every subsequent call.
	 * Pass [cloneUrl] to override the GitHub URL (used by tests with file:// remotes).
	 * Returns the local repository directory.
	 */
	fun ensureRepository(fullName: String, log: (String) -> Unit, cloneUrl: String? = null): Path = synchronized(lock) {
		val dir = repositoryDir(fullName)
		if (Files.isDirectory(dir.resolve(".git"))) {
			runGit("git fetch --prune origin", dir, emptyMap(), log)
		} else {
			Files.createDirectories(reposRoot)
			if (Files.exists(dir)) {
				dir.toFile().deleteRecursively()
			}
			val url = cloneUrl ?: cloneUrlFor(fullName)
			runGit(
				script = "git clone \"\$ORIN_GIT_URL\" \"${dir.fileName}\"",
				workingDirectory = reposRoot,
				environment = mapOf("ORIN_GIT_URL" to url),
				log = log,
			)
		}
		dir
	}

	/** Fetches the pushed commit (falling back to a full fetch) and detaches HEAD onto it. */
	fun checkout(repoDir: Path, sha: String, log: (String) -> Unit): Unit = synchronized(lock) {
		try {
			runGit("git fetch origin \"$sha\"", repoDir, emptyMap(), log)
		} catch (error: IllegalStateException) {
			log("Shallow fetch of $sha failed, falling back to a full fetch.")
			runGit("git fetch origin", repoDir, emptyMap(), log)
		}
		runGit("git checkout --detach \"$sha\"", repoDir, emptyMap(), log)
	}

	fun cloneUrlFor(fullName: String): String {
		val trimmed = fullName.trim().trimEnd('/')
		val t = token?.takeIf { it.isNotBlank() } ?: return "https://github.com/$trimmed.git"
		return "https://x-access-token:$t@github.com/$trimmed.git"
	}

	fun repoNameOf(fullName: String): String =
		fullName.trim().trimEnd('/').substringAfterLast('/').ifBlank { "repository" }

	private fun runGit(
		script: String,
		workingDirectory: Path,
		environment: Map<String, String>,
		log: (String) -> Unit,
	) {
		val env = buildMap {
			put("GIT_TERMINAL_PROMPT", "0")
			put("GIT_ASKPASS", "echo")
			putAll(environment)
		}
		val result = executor.executeByBash(
			cmd = script,
			environment = env,
			workingDirectory = workingDirectory,
			onOutput = { _, output ->
				output.lineSequence()
					.map { sanitize(it.trimEnd()) }
					.filter { it.isNotBlank() }
					.forEach(log)
			},
		).getOrElse { error ->
			throw IllegalStateException("Failed to start git command: $script", error)
		}
		if (result.code != 0 || result.timedOut) {
			val detail = sanitize(result.stderr.ifBlank { result.stdout }).trim().take(500)
			logger.warn { "git command failed (code=${result.code} timedOut=${result.timedOut}): $detail" }
			throw IllegalStateException("git command failed (code=${result.code}): $detail")
		}
	}

	private fun sanitize(text: String): String {
		val t = token?.takeIf { it.isNotBlank() } ?: return text
		return text.replace(t, "***")
	}
}
