package org.qo.persistence

data class TestRun(
	val id: Long,
	val jobId: String?,
	val pipelineName: String,
	val repository: String,
	val ref: String?,
	val commitSha: String,
	val status: String,
	val exitCode: Int?,
	val durationMs: Long,
	val command: String,
	val summary: String?,
	val createdAt: Long,
) {
	companion object {
		const val STATUS_PASSED = "PASSED"
		const val STATUS_FAILED = "FAILED"
		const val STATUS_ERROR = "ERROR"
		val VALID_STATUSES = setOf(STATUS_PASSED, STATUS_FAILED, STATUS_ERROR)
	}
}

class TestRunRepository {
	fun insert(run: TestRun): Long? {
		return Database.withConnection { conn ->
			conn.prepareStatement(
				"INSERT INTO test_runs (job_id, pipeline_name, repository, ref, commit_sha, status, exit_code, duration_ms, command, summary, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
				java.sql.Statement.RETURN_GENERATED_KEYS
			).use { statement ->
				statement.setString(1, run.jobId)
				statement.setString(2, run.pipelineName)
				statement.setString(3, run.repository)
				statement.setString(4, run.ref)
				statement.setString(5, run.commitSha)
				statement.setString(6, run.status)
				if (run.exitCode != null) statement.setInt(7, run.exitCode) else statement.setNull(7, java.sql.Types.INTEGER)
				statement.setLong(8, run.durationMs)
				statement.setString(9, run.command)
				statement.setString(10, run.summary)
				statement.setLong(11, run.createdAt)
				statement.executeUpdate()
				statement.generatedKeys.use { keys ->
					if (keys.next()) keys.getLong(1) else null
				}
			}
		}
	}

	fun list(
		pipeline: String? = null,
		repository: String? = null,
		limit: Int = 50,
		offset: Int = 0,
	): List<TestRun> {
		return Database.withConnection { conn ->
			val filters = mutableListOf<String>()
			val params = mutableListOf<Any>()
			if (!pipeline.isNullOrBlank()) {
				filters += "pipeline_name = ?"
				params += pipeline
			}
			if (!repository.isNullOrBlank()) {
				filters += "repository = ?"
				params += repository
			}
			val where = if (filters.isEmpty()) "" else "WHERE ${filters.joinToString(" AND ")}"
			conn.prepareStatement(
				"SELECT id, job_id, pipeline_name, repository, ref, commit_sha, status, exit_code, duration_ms, command, summary, created_at FROM test_runs $where ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?"
			).use { statement ->
				params.forEachIndexed { index, value ->
					when (value) {
						is String -> statement.setString(index + 1, value)
						else -> statement.setObject(index + 1, value)
					}
				}
				statement.setInt(params.size + 1, limit.coerceIn(1, 500))
				statement.setInt(params.size + 2, offset.coerceAtLeast(0))
				statement.executeQuery().use { resultSet ->
					val runs = mutableListOf<TestRun>()
					while (resultSet.next()) {
						runs += readRun(resultSet)
					}
					runs
				}
			}
		}.orEmpty()
	}

	fun get(id: Long): TestRun? {
		return Database.withConnection { conn ->
			conn.prepareStatement(
				"SELECT id, job_id, pipeline_name, repository, ref, commit_sha, status, exit_code, duration_ms, command, summary, created_at FROM test_runs WHERE id = ?"
			).use { statement ->
				statement.setLong(1, id)
				statement.executeQuery().use { resultSet ->
					if (resultSet.next()) readRun(resultSet) else null
				}
			}
		}
	}

	fun existsForJob(jobId: String): Boolean {
		return Database.withConnection { conn ->
			conn.prepareStatement("SELECT 1 FROM test_runs WHERE job_id = ? LIMIT 1").use { statement ->
				statement.setString(1, jobId)
				statement.executeQuery().use { it.next() }
			}
		} ?: false
	}

	private fun readRun(resultSet: java.sql.ResultSet): TestRun {
		return TestRun(
			id = resultSet.getLong("id"),
			jobId = resultSet.getString("job_id"),
			pipelineName = resultSet.getString("pipeline_name"),
			repository = resultSet.getString("repository"),
			ref = resultSet.getString("ref"),
			commitSha = resultSet.getString("commit_sha"),
			status = resultSet.getString("status"),
			exitCode = resultSet.getObject("exit_code") as? Int,
			durationMs = resultSet.getLong("duration_ms"),
			command = resultSet.getString("command"),
			summary = resultSet.getString("summary"),
			createdAt = resultSet.getLong("created_at"),
		)
	}
}
