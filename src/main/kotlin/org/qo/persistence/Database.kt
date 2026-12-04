package org.qo.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import java.sql.Connection
import java.sql.DriverManager

/**
 * Single-connection SQLite wrapper. All access is serialized through [withConnection];
 * write volume is low (job transitions and log lines), so a plain lock is sufficient.
 */
object Database {
	private val logger = KotlinLogging.logger("Database")
	private val lock = Any()
	private var connection: Connection? = null

	/**
	 * Opens (or reuses) the SQLite database and creates the schema.
	 * Returns false when persistence is unavailable; callers should degrade gracefully.
	 */
	fun init(path: String): Boolean = synchronized(lock) {
		if (connection != null) return true
		try {
			Class.forName("org.sqlite.JDBC")
			val conn = DriverManager.getConnection("jdbc:sqlite:$path")
			conn.createStatement().use { statement ->
				statement.execute("PRAGMA journal_mode=WAL")
				statement.execute("PRAGMA busy_timeout=5000")
			}
			createSchema(conn)
			connection = conn
			logger.info { "SQLite persistence enabled at $path" }
			true
		} catch (error: Exception) {
			logger.error(error) { "Failed to initialize SQLite persistence at $path; continuing without persistence." }
			false
		}
	}

	/** Runs [block] with the shared connection, or returns null when persistence is disabled. */
	fun <T> withConnection(block: (Connection) -> T): T? = synchronized(lock) {
		val conn = connection ?: return null
		conn.autoCommit = true
		block(conn)
	}

	fun close() = synchronized(lock) {
		runCatching { connection?.close() }
		connection = null
	}

	val isReady: Boolean
		get() = synchronized(lock) { connection != null }

	private fun createSchema(conn: Connection) {
		conn.createStatement().use { statement ->
			statement.executeUpdate(
				"""
				CREATE TABLE IF NOT EXISTS jobs (
					id TEXT PRIMARY KEY,
					pipeline_name TEXT NOT NULL,
					trigger TEXT NOT NULL,
					inputs_json TEXT NOT NULL,
					status TEXT NOT NULL,
					message TEXT,
					created_at INTEGER NOT NULL,
					completed_at INTEGER
				)
				""".trimIndent()
			)
			statement.executeUpdate(
				"""
				CREATE TABLE IF NOT EXISTS job_logs (
					job_id TEXT NOT NULL,
					seq INTEGER NOT NULL,
					line TEXT NOT NULL,
					PRIMARY KEY (job_id, seq)
				)
				""".trimIndent()
			)
			statement.executeUpdate(
				"""
				CREATE TABLE IF NOT EXISTS test_runs (
					id INTEGER PRIMARY KEY AUTOINCREMENT,
					job_id TEXT,
					pipeline_name TEXT NOT NULL,
					repository TEXT NOT NULL,
					ref TEXT,
					commit_sha TEXT NOT NULL,
					status TEXT NOT NULL,
					exit_code INTEGER,
					duration_ms INTEGER NOT NULL,
					command TEXT NOT NULL,
					summary TEXT,
					created_at INTEGER NOT NULL
				)
				""".trimIndent()
			)
			statement.executeUpdate(
				"""
				CREATE TABLE IF NOT EXISTS code_stats (
					id INTEGER PRIMARY KEY AUTOINCREMENT,
					job_id TEXT,
					pipeline_name TEXT NOT NULL,
					repository TEXT NOT NULL,
					ref TEXT,
					commit_sha TEXT NOT NULL,
					total_lines INTEGER NOT NULL,
					file_count INTEGER NOT NULL,
					language_breakdown TEXT NOT NULL,
					created_at INTEGER NOT NULL
				)
				""".trimIndent()
			)
			statement.executeUpdate(
				"""
				CREATE TABLE IF NOT EXISTS action_runs (
					id INTEGER PRIMARY KEY AUTOINCREMENT,
					job_id TEXT NOT NULL,
					pipeline_name TEXT NOT NULL,
					action_name TEXT NOT NULL,
					action_index INTEGER NOT NULL,
					status TEXT NOT NULL,
					error TEXT,
					started_at INTEGER NOT NULL,
					completed_at INTEGER NOT NULL,
					duration_ms INTEGER NOT NULL
				)
				""".trimIndent()
			)
			statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_jobs_created ON jobs(created_at)")
			statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_tests_created ON test_runs(created_at)")
			statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_tests_job ON test_runs(job_id)")
			statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_code_stats_created ON code_stats(created_at)")
			statement.executeUpdate("CREATE INDEX IF NOT EXISTS idx_action_runs_job ON action_runs(job_id)")
		}
	}
}
