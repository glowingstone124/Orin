package org.qo.logs

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.Strictness
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.qo.Config
import org.qo.secureEquals
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.sql.SQLException
import java.util.UUID

internal const val SERVICE_LOG_INGEST_PATH = "/ingest/service-logs"
internal const val SERVICE_LOG_NODE_HEADER = "X-Orin-Log-Node"
internal val LOG_TOKEN = Regex("[A-Za-z0-9_-]{32,128}")
private const val MAX_BODY_BYTES = 1_048_576
private val logger = KotlinLogging.logger("ServiceLogs")
private val gson = GsonBuilder().setStrictness(Strictness.STRICT).create()

internal fun Route.installServiceLogs(
	application: Application,
	config: Config.ServiceLogs,
	collectors: List<Config.LogCollector>,
	instanceToken: String,
) {
	if (config.enabled) {
		require(collectors.isNotEmpty()) { "[ServiceLogs] requires at least one [[LogCollector]]." }
		require(collectors.map { it.node }.toSet().size == collectors.size) { "Duplicate log collector node." }
		require(collectors.map { it.token }.toSet().size == collectors.size) { "Duplicate log collector token." }
		for (collector in collectors) {
			require(LOG_LABEL.matches(collector.node) && collector.services.isNotEmpty() &&
				collector.services.all(LOG_LABEL::matches)) { "Invalid log collector node or service names." }
			require(LOG_TOKEN.matches(collector.token) && collector.token != instanceToken) {
				"Log collectors require dedicated tokens of 32–128 URL-safe characters."
			}
		}
	}
	val store = if (config.enabled) ServiceLogStore(config) else null
	if (store != null) {
		val maintenance = application.launch(Dispatchers.IO) {
			while (true) {
				delay(60_000)
				try {
					store.maintain()
				} catch (error: SQLException) {
					logger.warn { "Log retention failed (SQLite code ${error.errorCode})." }
				}
			}
		}
		application.monitor.subscribe(ApplicationStopped) {
			maintenance.cancel()
			store.close()
		}
	}
	val byNode = collectors.associateBy { it.node }

	get("/api/service-logs/sources") {
		call.logResponse(
			collectors.sortedBy { it.node }.map { mapOf("node" to it.node, "services" to it.services.distinct().sorted()) }
				.takeIf { store != null }
		)
	}
	get("/api/service-logs") {
		if (store == null) {
			call.logResponse(null)
			return@get
		}
		val query = runCatching { call.logQuery() }.getOrNull()
		if (query == null) {
			call.logError(HttpStatusCode.BadRequest, "Invalid log query.")
			return@get
		}
		try {
			call.logResponse(withContext(Dispatchers.IO) { store.query(query) })
		} catch (error: SQLException) {
			logger.warn { "Log query failed (SQLite code ${error.errorCode})." }
			call.logError(HttpStatusCode.ServiceUnavailable, "Log storage unavailable.")
		}
	}
	post(SERVICE_LOG_INGEST_PATH) {
		if (store == null) {
			call.logError(HttpStatusCode.NotFound, "Service logs are disabled.")
			return@post
		}
		val collector = byNode[call.request.header(SERVICE_LOG_NODE_HEADER)]
		val authorization = call.request.header(HttpHeaders.Authorization)
		val token = authorization?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)
		if (collector == null || !secureEquals(collector.token, token)) {
			call.logError(HttpStatusCode.Unauthorized, "Invalid log collector credentials.")
			return@post
		}
		try {
			val bytes = withTimeoutOrNull(10_000) { call.readLogBatch() }
			if (bytes == null) {
				call.logError(HttpStatusCode.RequestTimeout, "Log batch timed out.")
				return@post
			}
			val events = runCatching { decodeLogBatch(bytes, collector.services.toSet()) }.getOrNull()
			if (events == null) {
				call.logError(HttpStatusCode.BadRequest, "Invalid log batch or unregistered service.")
				return@post
			}
			withContext(Dispatchers.IO) { store.append(collector.node, events) }
			call.response.header(HttpHeaders.CacheControl, "no-store")
			call.respond(HttpStatusCode.NoContent)
		} catch (_: OversizedLogBatch) {
			call.logError(HttpStatusCode.PayloadTooLarge, "Log batch is too large.")
		} catch (error: SQLException) {
			logger.warn { "Log write failed (SQLite code ${error.errorCode})." }
			call.logError(HttpStatusCode.ServiceUnavailable, "Log storage unavailable.")
		}
	}
}

private fun ApplicationCall.logQuery(): ServiceLogQuery {
	val params = request.queryParameters
	val before = params["before"]?.let { it.toLong().also { id -> require(id > 0) } }
	val after = params["after"]?.let { it.toLong().also { id -> require(id >= 0) } }
	require(before == null || after == null)
	return ServiceLogQuery(
		node = params["node"]?.also { require(LOG_LABEL.matches(it)) },
		service = params["service"]?.also { require(LOG_LABEL.matches(it)) },
		level = params["level"]?.also { require(it in LOG_LEVELS) },
		text = params["q"]?.trim()?.takeIf(String::isNotEmpty)?.also { require(it.length <= 200) },
		before = before,
		after = after,
		limit = params["limit"]?.toInt()?.also { require(it in 1..100) } ?: 100,
	)
}

private suspend fun ApplicationCall.logResponse(body: Any?) {
	if (body == null) {
		logError(HttpStatusCode.NotFound, "Service logs are disabled.")
		return
	}
	response.header(HttpHeaders.CacheControl, "no-store")
	respondText(gson.toJson(body), ContentType.Application.Json)
}

private suspend fun ApplicationCall.logError(status: HttpStatusCode, message: String) {
	response.header(HttpHeaders.CacheControl, "no-store")
	respondText(gson.toJson(mapOf("message" to message)), ContentType.Application.Json, status)
}

private class OversizedLogBatch : RuntimeException()

private suspend fun ApplicationCall.readLogBatch(): ByteArray {
	if ((request.header(HttpHeaders.ContentLength)?.toLongOrNull() ?: 0) > MAX_BODY_BYTES) throw OversizedLogBatch()
	val channel = receiveChannel()
	val buffer = ByteArray(8192)
	val output = ByteArrayOutputStream()
	while (true) {
		val count = channel.readAvailable(buffer, 0, buffer.size)
		if (count < 0) return output.toByteArray()
		if (count > MAX_BODY_BYTES - output.size()) throw OversizedLogBatch()
		output.write(buffer, 0, count)
	}
}

private fun decodeLogBatch(bytes: ByteArray, services: Set<String>): List<LogEvent> {
	val json = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
	val records = gson.fromJson(json, JsonElement::class.java).asJsonArray
	require(records.size() in 1..MAX_LOG_BATCH)
	return records.map { element ->
		val record = element.asJsonObject
		fun string(name: String): String {
			val value = record.getAsJsonPrimitive(name)
			require(value.isString)
			return value.asString
		}
		val id = string("id").also { require(UUID.fromString(it).toString() == it) }
		val timestamp = record.getAsJsonPrimitive("timestamp")
		require(timestamp.isNumber)
		LogEvent(
			id,
			string("service").also { require(it in services) },
			timestamp.asString.toLong().also { require(it in 0..253_402_300_799_999L) },
			string("level").also { require(it in LOG_LEVELS) },
			string("message").also { require(it.toByteArray(Charsets.UTF_8).size <= MAX_LOG_MESSAGE_BYTES) },
		)
	}
}
