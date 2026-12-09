package org.qo.logs

import org.qo.Config
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration

internal const val MAX_LOG_BATCH = 32
internal const val MAX_LOG_MESSAGE_BYTES = 4096
internal val LOG_LABEL = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}")
internal val LOG_LEVELS = setOf("TRACE", "DEBUG", "INFO", "WARN", "ERROR", "FATAL", "UNKNOWN")

internal data class LogEvent(
	val id: String,
	val service: String,
	val timestamp: Long,
	val level: String,
	val message: String,
)

internal data class ServiceLogEntry(
	val id: Long,
	val node: String,
	val service: String,
	val timestamp: Long,
	val level: String,
	val message: String,
)

internal data class ServiceLogQuery(
	val node: String?,
	val service: String?,
	val level: String?,
	val text: String?,
	val before: Long?,
	val after: Long?,
	val limit: Int,
)

internal data class ServiceLogPage(
	val entries: List<ServiceLogEntry>,
	val cursor: Long,
	val hasMore: Boolean,
)

internal class ServiceLogStore(private val config: Config.ServiceLogs) : AutoCloseable {
	private val connection: Connection
	private val retentionMillis: Long

	init {
		require(config.path.isNotBlank()) { "[ServiceLogs] path is required." }
		require(config.retentionDays in 1..365 && config.maxEntries in 1..1_000_000) {
			"[ServiceLogs] retentionDays must be 1–365 and maxEntries must be 1–1000000."
		}
		retentionMillis = Duration.ofDays(config.retentionDays.toLong()).toMillis()
		Class.forName("org.sqlite.JDBC")
		connection = DriverManager.getConnection("jdbc:sqlite:${config.path}")
		try {
			connection.createStatement().use { statement ->
				statement.execute("PRAGMA busy_timeout=5000")
				statement.execute("PRAGMA auto_vacuum=INCREMENTAL")
				statement.execute("PRAGMA journal_mode=WAL")
				statement.executeUpdate(
					"""
					CREATE TABLE IF NOT EXISTS service_logs (
						id INTEGER PRIMARY KEY AUTOINCREMENT,
						node TEXT NOT NULL,
						event_key TEXT NOT NULL,
						service TEXT NOT NULL,
						timestamp INTEGER NOT NULL,
						received_at INTEGER NOT NULL,
						level TEXT NOT NULL,
						message TEXT NOT NULL,
						UNIQUE(node, event_key)
					)
					""".trimIndent()
				)
				statement.executeUpdate("CREATE INDEX IF NOT EXISTS service_logs_received ON service_logs(received_at)")
				statement.executeUpdate("CREATE INDEX IF NOT EXISTS service_logs_node_id ON service_logs(node, id)")
				statement.executeUpdate("CREATE INDEX IF NOT EXISTS service_logs_service_id ON service_logs(service, id)")
			}
			maintain()
		} catch (error: Exception) {
			connection.close()
			throw error
		}
	}

	@Synchronized
	fun append(node: String, events: List<LogEvent>) {
		connection.autoCommit = false
		try {
			connection.prepareStatement(
				"""
				INSERT INTO service_logs (node, event_key, service, timestamp, received_at, level, message)
				SELECT ?, ?, ?, ?, ?, ?, ?
				WHERE NOT EXISTS (SELECT 1 FROM service_logs WHERE node = ? AND event_key = ?)
				""".trimIndent()
			).use { statement ->
				val now = System.currentTimeMillis()
				for (event in events) {
					statement.setString(1, node)
					statement.setString(2, event.id)
					statement.setString(3, event.service)
					statement.setLong(4, event.timestamp)
					statement.setLong(5, now)
					statement.setString(6, event.level)
					statement.setString(7, event.message)
					statement.setString(8, node)
					statement.setString(9, event.id)
					statement.addBatch()
				}
				statement.executeBatch()
			}
			pruneCount()
			connection.commit()
		} catch (error: Exception) {
			connection.rollback()
			throw error
		} finally {
			connection.autoCommit = true
		}
	}

	// Skipped retries do not advance sqlite_sequence. Gaps from age-based deletion are safe.
	private fun pruneCount() {
		connection.prepareStatement(
			"DELETE FROM service_logs WHERE id <= (SELECT seq FROM sqlite_sequence WHERE name = 'service_logs') - ?"
		).use { statement ->
			statement.setInt(1, config.maxEntries)
			statement.executeUpdate()
		}
	}

	@Synchronized
	fun maintain() {
		connection.prepareStatement("DELETE FROM service_logs WHERE received_at < ?").use { statement ->
			statement.setLong(1, System.currentTimeMillis() - retentionMillis)
			statement.executeUpdate()
		}
		pruneCount()
		connection.createStatement().use { it.execute("PRAGMA incremental_vacuum(256)") }
	}

	@Synchronized
	fun query(query: ServiceLogQuery): ServiceLogPage {
		val watermark = connection.createStatement().use { statement ->
			statement.executeQuery(
				"SELECT COALESCE((SELECT seq FROM sqlite_sequence WHERE name = 'service_logs'), 0)"
			).use { result ->
				result.next()
				result.getLong(1)
			}
		}
		val clauses = mutableListOf<String>()
		val values = mutableListOf<Any>()
		fun filter(clause: String, value: Any?) {
			if (value == null) return
			clauses.add(clause)
			values.add(value)
		}
		filter("node = ?", query.node)
		filter("service = ?", query.service)
		filter("level = ?", query.level)
		filter("instr(lower(message), lower(?)) > 0", query.text)
		filter("id < ?", query.before)
		filter("id > ?", query.after)
		val where = if (clauses.isEmpty()) "" else clauses.joinToString(" AND ", prefix = "WHERE ")
		val order = if (query.after == null) "DESC" else "ASC"
		val entries = mutableListOf<ServiceLogEntry>()
		connection.prepareStatement(
			"SELECT id, node, service, timestamp, level, message FROM service_logs $where ORDER BY id $order LIMIT ?"
		).use { statement ->
			for ((index, value) in values.withIndex()) statement.setObject(index + 1, value)
			statement.setInt(values.size + 1, query.limit + 1)
			statement.executeQuery().use { result ->
				while (result.next()) {
					entries.add(
						ServiceLogEntry(
							result.getLong("id"),
							result.getString("node"),
							result.getString("service"),
							result.getLong("timestamp"),
							result.getString("level"),
							result.getString("message"),
						)
					)
				}
			}
		}
		val hasMore = entries.size > query.limit
		if (hasMore) entries.removeLast()
		val cursor = if (query.after != null && hasMore) entries.last().id else watermark
		return ServiceLogPage(entries, cursor, hasMore)
	}

	@Synchronized
	override fun close() = connection.close()
}
