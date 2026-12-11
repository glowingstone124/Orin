package org.qo

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

class Config {
	@Serializable
	data class Cfg(
		@SerialName("Webhook")
		val webhook: Webhook,
		@SerialName("Pipeline")
		val pipelines: List<Pipeline> = emptyList(),
		@SerialName("Runner")
		val runner: Runner = Runner(),
		@SerialName("Cluster")
		val cluster: Cluster = Cluster(),
		@SerialName("Remote")
		val remotes: List<Remote> = emptyList(),
		@SerialName("Instance")
		val instance: Instance = Instance(),
		@SerialName("Auth")
		val auth: Auth = Auth(),
		@SerialName("WebUI")
		val webUi: WebUI = WebUI(),
		@SerialName("Shell")
		val shell: Shell = Shell(),
		@SerialName("Database")
		val database: Database = Database(),
		@SerialName("Git")
		val git: Git = Git(),
		@SerialName("ServiceLogs")
		val serviceLogs: ServiceLogs = ServiceLogs(),
		@SerialName("LogCollector")
		val logCollectors: List<LogCollector> = emptyList(),
		@SerialName("Release")
		val release: Release = Release(),
	)

	@Serializable
	data class Instance(
		val token: String? = null,
	)

	@Serializable
	data class Auth(
		val casEnabled: Boolean = false,
		val qapiBaseUrl: String = "https://api.qoriginal.vip",
		val allowedUids: List<Long> = emptyList(),
		val allowedUsernames: List<String> = emptyList(),
		val allowInstanceTokenFallback: Boolean = true,
		val cacheTtlSeconds: Long = 60,
	)

	@Serializable
	data class Shell(
		val enabled: Boolean = false,
		val allowedUids: List<Long> = emptyList(),
		val remoteToken: String? = null,
		val pythonExecutable: String = "python3",
		val executable: String = "/bin/bash",
	)

	@Serializable
	data class WebUI(
		val allowedOrigins: List<String> = listOf(
			"https://orin.qoriginal.vip",
			"http://localhost:5173",
			"http://127.0.0.1:5173",
		),
		val allowAnyOrigin: Boolean = false,
	)
	@Serializable
	data class Webhook(
		val enabled: Boolean,
		val endpoint: String,
		val port: Int,
		val githubSecret: String,
		val maxRequestBytes: Long = 1_048_576,
	)

	@Serializable
	data class Runner(
		val queueCapacity: Int = 100,
		val actionTimeoutSeconds: Long = 900,
		val maxOutputBytes: Int = 1_048_576,
	)

	@Serializable
	data class Pipeline(
		val name: String,
		val enabled: Boolean = true,
		val repository: String? = null,
		val triggers: List<String> = emptyList(),
		val manualToken: String? = null,
		val actions: List<String> = emptyList(),
		val autoTest: Boolean = false,
		val codeStats: Boolean = false,
		val testTool: String = "auto",
		val testCommand: String? = null,
		val testAction: String? = null,
	)

	@Serializable
	data class Cluster(
		val nodeToken: String? = null,
	)

	@Serializable
	data class Remote(
		val name: String,
		val url: String,
		val token: String? = null,
		val instanceToken: String? = null,
		val shellToken: String? = null,
	)

	@Serializable
	data class Database(
		val path: String = "orin.db",
		val retentionDays: Int = 30,
	)

	@Serializable
	data class Git(
		val token: String? = null,
	)

	@Serializable
	data class ServiceLogs(
		val enabled: Boolean = false,
		val path: String = "orin-service-logs.db",
		val retentionDays: Int = 7,
		val maxEntries: Int = 100_000,
	)

	@Serializable
	data class LogCollector(
		val node: String,
		val token: String,
		val services: List<String>,
	)

	@Serializable
	data class Release(val enabled: Boolean = false)
}
