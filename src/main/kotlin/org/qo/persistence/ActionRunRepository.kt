package org.qo.persistence

data class ActionRunRecord(
	val id: Long,
	val jobId: String,
	val pipelineName: String,
	val actionName: String,
	val actionIndex: Int,
	val status: String,
	val error: String?,
	val startedAt: Long,
	val completedAt: Long,
	val durationMs: Long,
)

class ActionRunRepository {
	fun insert(record: ActionRunRecord): Long? {
		return Database.withConnection { conn ->
			conn.prepareStatement(
				"INSERT INTO action_runs (job_id, pipeline_name, action_name, action_index, status, error, started_at, completed_at, duration_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
				java.sql.Statement.RETURN_GENERATED_KEYS
			).use { statement ->
				statement.setString(1, record.jobId)
				statement.setString(2, record.pipelineName)
				statement.setString(3, record.actionName)
				statement.setInt(4, record.actionIndex)
				statement.setString(5, record.status)
				statement.setString(6, record.error)
				statement.setLong(7, record.startedAt)
				statement.setLong(8, record.completedAt)
				statement.setLong(9, record.durationMs)
				statement.executeUpdate()
				statement.generatedKeys.use { keys ->
					if (keys.next()) keys.getLong(1) else null
				}
			}
		}
	}

	fun listForJob(jobId: String): List<ActionRunRecord> {
		return Database.withConnection { conn ->
			conn.prepareStatement(
				"SELECT id, job_id, pipeline_name, action_name, action_index, status, error, started_at, completed_at, duration_ms FROM action_runs WHERE job_id = ? ORDER BY action_index ASC, id ASC"
			).use { statement ->
				statement.setString(1, jobId)
				statement.executeQuery().use { resultSet ->
					val records = mutableListOf<ActionRunRecord>()
					while (resultSet.next()) {
						records += readRecord(resultSet)
					}
					records
				}
			}
		}.orEmpty()
	}

	private fun readRecord(resultSet: java.sql.ResultSet): ActionRunRecord {
		return ActionRunRecord(
			id = resultSet.getLong("id"),
			jobId = resultSet.getString("job_id"),
			pipelineName = resultSet.getString("pipeline_name"),
			actionName = resultSet.getString("action_name"),
			actionIndex = resultSet.getInt("action_index"),
			status = resultSet.getString("status"),
			error = resultSet.getString("error"),
			startedAt = resultSet.getLong("started_at"),
			completedAt = resultSet.getLong("completed_at"),
			durationMs = resultSet.getLong("duration_ms"),
		)
	}
}
