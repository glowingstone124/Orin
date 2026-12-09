package org.qo.logs

import com.akuleshov7.ktoml.Toml
import com.google.gson.Gson
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.FileChannel
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.time.Duration

@Serializable
internal data class LogCollectorConfig(
	val node: String,
	val url: String,
	val stateDir: String = "log-collector-state",
	val tokenEnv: String = "ORIN_LOG_TOKEN",
	@SerialName("Source")
	val sources: List<LogSourceConfig> = emptyList(),
)

@Serializable
internal data class LogSourceConfig(val service: String, val type: String, val target: String)

internal data class LogCursor(val marker: String, val position: Long = 0)
internal data class LogBatch(val cursor: LogCursor?, val events: List<LogEvent> = emptyList())
private data class CollectorState(val cursor: LogCursor? = null, val pending: LogBatch? = null)

private val logger = KotlinLogging.logger("LogCollector")
private val gson = Gson()
private val commandTarget = Regex("[A-Za-z0-9][A-Za-z0-9_.@:-]{0,127}")

internal fun runLogCollector(configPath: Path) {
	val cfg = Toml.decodeFromString<LogCollectorConfig>(Files.readString(configPath))
	val base = URI.create(cfg.url)
	require(base.host != null && base.userInfo == null && base.query == null && base.fragment == null &&
		(base.path.isEmpty() || base.path == "/") &&
		(base.scheme == "https" || (base.scheme == "http" && base.host in setOf("127.0.0.1", "localhost", "[::1]")))) {
		"Collector URL must be an HTTPS origin. Loopback HTTP is supported for local use."
	}
	val token = System.getenv(cfg.tokenEnv)
	require(token != null && LOG_TOKEN.matches(token)) { "Missing or invalid collector token in ${cfg.tokenEnv}." }
	require(LOG_LABEL.matches(cfg.node) && cfg.stateDir.isNotBlank())
	require(cfg.sources.isNotEmpty() && cfg.sources.map { it.service }.toSet().size == cfg.sources.size) {
		"Configure at least one log source and use a unique service name for each source."
	}
	for (source in cfg.sources) {
		require(LOG_LABEL.matches(source.service)) { "Invalid service name." }
		require(when (source.type) {
			"file" -> Path.of(source.target).isAbsolute
			"docker", "journald" -> commandTarget.matches(source.target)
			else -> false
		}) { "Invalid type or target for service ${source.service}." }
	}

	val stateDir = configPath.toAbsolutePath().parent.resolve(cfg.stateDir)
	Files.createDirectories(stateDir)
	val destination = base.resolve(SERVICE_LOG_INGEST_PATH)
	val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
	FileChannel.open(stateDir.resolve(".lock"), CREATE, WRITE).use { lockFile ->
		val lock = requireNotNull(lockFile.tryLock()) { "Another Orin collector is using this state directory." }
		lock.use {
			runBlocking {
				for (source in cfg.sources) {
					launch(Dispatchers.IO) {
						val statePath = stateDir.resolve("${cfg.node}+${source.service}.json")
						collectLogs(source, statePath) { events ->
							val request = HttpRequest.newBuilder(destination)
								.timeout(Duration.ofSeconds(15))
								.header(SERVICE_LOG_NODE_HEADER, cfg.node)
								.header("Authorization", "Bearer $token")
								.header("Content-Type", "application/json")
								.POST(HttpRequest.BodyPublishers.ofString(gson.toJson(events)))
								.build()
							val status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
							if (status != 204) throw IOException("Orin returned HTTP $status")
						}
					}
				}
			}
		}
	}
}

private suspend fun collectLogs(source: LogSourceConfig, statePath: Path, send: (List<LogEvent>) -> Unit) {
	val reader = when (source.type) {
		"file" -> FileLogSource(source.service, Path.of(source.target))
		else -> CommandLogSource(source)
	}
	reader.use {
		var state = if (Files.exists(statePath)) {
			requireNotNull(gson.fromJson(Files.readString(statePath), CollectorState::class.java))
		} else {
			CollectorState()
		}
		var retryDelay = 1_000L
		while (true) {
			try {
				val pending = state.pending
				if (pending != null) {
					send(pending.events)
					val acknowledged = CollectorState(cursor = pending.cursor)
					saveState(statePath, acknowledged)
					state = acknowledged
				}
				val batch = reader.poll(state.cursor)
				if (batch.events.isNotEmpty() || batch.cursor != state.cursor) {
					val updated = if (batch.events.isEmpty()) CollectorState(cursor = batch.cursor) else state.copy(pending = batch)
					saveState(statePath, updated)
					state = updated
				}
				retryDelay = 1_000L
				if (batch.events.size < MAX_LOG_BATCH && state.pending == null) delay(2_000)
			} catch (error: IOException) {
				logger.warn { "Log collection for ${source.service} will retry: ${error.message}" }
				delay(retryDelay)
				retryDelay = (retryDelay * 2).coerceAtMost(30_000)
			}
		}
	}
}

private fun saveState(path: Path, state: CollectorState) {
	val temp = Files.createTempFile(path.parent, ".log-state-", ".tmp")
	try {
		FileChannel.open(temp, WRITE).use { channel ->
			val bytes = ByteBuffer.wrap(gson.toJson(state).toByteArray(Charsets.UTF_8))
			while (bytes.hasRemaining()) channel.write(bytes)
			channel.force(true)
		}
		Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING)
	} finally {
		Files.deleteIfExists(temp)
	}
}
