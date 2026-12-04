package org.qo.persistence

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.qo.cluster.JobInfo
import org.qo.cluster.JobStatus

/**
 * Write-side contract implemented by [JobRepository]; [org.qo.cluster.JobRegistry] pushes
 * every job lifecycle event through it. Keeping it an interface lets tests swap in a no-op.
 */
interface JobEventSink {
	fun onJobCreated(job: JobInfo)
	fun onJobStatusChanged(jobId: String, status: JobStatus, message: String?, completedAt: Long?)
	fun onJobLogAppended(jobId: String, seq: Int, line: String)
}

data class StoredJob(
	val id: String,
	val pipelineName: String,
	val trigger: String,
	val inputs: Map<String, String>,
	val status: String,
	val message: String?,
	val createdAt: Long,
	val completedAt: Long?,
)

class JobRepository(private val retentionDays: Int = 30) : JobEventSink {
	private val gson = Gson()
	private val inputsType = object : TypeToken<Map<String, String>>() {}.type

	override fun onJobCreated(job: JobInfo) {
		Database.withConnection { conn ->
			if (retentionDays > 0) {
				val cutoff = System.currentTimeMillis() - retentionDays * 24L * 60L * 60L * 1000L
				conn.prepareStatement("DELETE FROM jobs WHERE created_at < ?").use { statement ->
					statement.setLong(1, cutoff)
					statement.executeUpdate()
				}
			}
			conn.prepareStatement(
				"INSERT OR REPLACE INTO jobs (id, pipeline_name, trigger, inputs_json, status, message, created_at, completed_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
			).use { statement ->
				statement.setString(1, job.id)
				statement.setString(2, job.pipelineName)
				statement.setString(3, job.trigger)
				statement.setString(4, gson.toJson(job.inputs))
				statement.setString(5, job.status.name)
				statement.setString(6, job.message)
				statement.setLong(7, job.createdAt)
				statement.setObject(8, job.completedAt)
				statement.executeUpdate()
			}
		}
	}

	override fun onJobStatusChanged(jobId: String, status: JobStatus, message: String?, completedAt: Long?) {
		Database.withConnection { conn ->
			conn.prepareStatement("UPDATE jobs SET status = ?, message = ?, completed_at = ? WHERE id = ?").use { statement ->
				statement.setString(1, status.name)
				statement.setString(2, message)
				statement.setObject(3, completedAt)
				statement.setString(4, jobId)
				statement.executeUpdate()
			}
		}
	}

	override fun onJobLogAppended(jobId: String, seq: Int, line: String) {
		Database.withConnection { conn ->
			conn.prepareStatement("INSERT OR IGNORE INTO job_logs (job_id, seq, line) VALUES (?, ?, ?)").use { statement ->
				statement.setString(1, jobId)
				statement.setInt(2, seq)
				statement.setString(3, line)
				statement.executeUpdate()
			}
		}
	}

	fun listJobs(pipeline: String? = null, status: String? = null, limit: Int = 200, offset: Int = 0): List<StoredJob> {
		return Database.withConnection { conn ->
			val filters = mutableListOf<String>()
			val params = mutableListOf<Any>()
			if (!pipeline.isNullOrBlank()) {
				filters += "pipeline_name = ?"
				params += pipeline
			}
			if (!status.isNullOrBlank()) {
				filters += "status = ?"
				params += status
			}
			val where = if (filters.isEmpty()) "" else "WHERE ${filters.joinToString(" AND ")}"
			val sql = "SELECT id, pipeline_name, trigger, inputs_json, status, message, created_at, completed_at FROM jobs $where ORDER BY created_at DESC LIMIT ? OFFSET ?"
			conn.prepareStatement(sql).use { statement ->
				params.forEachIndexed { index, value ->
					when (value) {
						is String -> statement.setString(index + 1, value)
						else -> statement.setObject(index + 1, value)
					}
				}
				statement.setInt(params.size + 1, limit.coerceIn(1, 1000))
				statement.setInt(params.size + 2, offset.coerceAtLeast(0))
				statement.executeQuery().use { resultSet ->
					val jobs = mutableListOf<StoredJob>()
					while (resultSet.next()) {
						jobs += readJob(resultSet)
					}
					jobs
				}
			}
		}.orEmpty()
	}

	fun getJob(id: String): StoredJob? {
		return Database.withConnection { conn ->
			conn.prepareStatement(
				"SELECT id, pipeline_name, trigger, inputs_json, status, message, created_at, completed_at FROM jobs WHERE id = ?"
			).use { statement ->
				statement.setString(1, id)
				statement.executeQuery().use { resultSet ->
					if (resultSet.next()) readJob(resultSet) else null
				}
			}
		}
	}

	fun getLogLines(jobId: String): List<String> {
		return Database.withConnection { conn ->
			conn.prepareStatement("SELECT line FROM job_logs WHERE job_id = ? ORDER BY seq ASC").use { statement ->
				statement.setString(1, jobId)
				statement.executeQuery().use { resultSet ->
					val lines = mutableListOf<String>()
					while (resultSet.next()) {
						lines += resultSet.getString(1) ?: ""
					}
					lines
				}
			}
		}.orEmpty()
	}

	private fun readJob(resultSet: java.sql.ResultSet): StoredJob {
		val inputsJson = resultSet.getString("inputs_json")
		val inputs: Map<String, String> = runCatching {
			gson.fromJson<Map<String, String>>(inputsJson, inputsType)
		}.getOrNull() ?: emptyMap()
		return StoredJob(
			id = resultSet.getString("id"),
			pipelineName = resultSet.getString("pipeline_name"),
			trigger = resultSet.getString("trigger"),
			inputs = inputs,
			status = resultSet.getString("status"),
			message = resultSet.getString("message"),
			createdAt = resultSet.getLong("created_at"),
			completedAt = resultSet.getObject("completed_at") as? Long,
		)
	}
}
