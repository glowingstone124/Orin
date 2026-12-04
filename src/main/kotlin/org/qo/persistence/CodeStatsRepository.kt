package org.qo.persistence

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

data class CodeStatsRecord(
	val id: Long,
	val jobId: String?,
	val pipelineName: String,
	val repository: String,
	val ref: String?,
	val commitSha: String,
	val totalLines: Long,
	val fileCount: Long,
	val languageBreakdown: Map<String, Long>,
	val createdAt: Long,
)

class CodeStatsRepository {
	private val gson = Gson()
	private val breakdownType = object : TypeToken<Map<String, Long>>() {}.type

	fun insert(record: CodeStatsRecord): Long? {
		return Database.withConnection { conn ->
			conn.prepareStatement(
				"INSERT INTO code_stats (job_id, pipeline_name, repository, ref, commit_sha, total_lines, file_count, language_breakdown, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
				java.sql.Statement.RETURN_GENERATED_KEYS
			).use { statement ->
				statement.setString(1, record.jobId)
				statement.setString(2, record.pipelineName)
				statement.setString(3, record.repository)
				statement.setString(4, record.ref)
				statement.setString(5, record.commitSha)
				statement.setLong(6, record.totalLines)
				statement.setLong(7, record.fileCount)
				statement.setString(8, gson.toJson(record.languageBreakdown))
				statement.setLong(9, record.createdAt)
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
	): List<CodeStatsRecord> {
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
				"SELECT id, job_id, pipeline_name, repository, ref, commit_sha, total_lines, file_count, language_breakdown, created_at FROM code_stats $where ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?"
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
					val records = mutableListOf<CodeStatsRecord>()
					while (resultSet.next()) {
						records += readRecord(resultSet)
					}
					records
				}
			}
		}.orEmpty()
	}

	fun get(id: Long): CodeStatsRecord? {
		return Database.withConnection { conn ->
			conn.prepareStatement(
				"SELECT id, job_id, pipeline_name, repository, ref, commit_sha, total_lines, file_count, language_breakdown, created_at FROM code_stats WHERE id = ?"
			).use { statement ->
				statement.setLong(1, id)
				statement.executeQuery().use { resultSet ->
					if (resultSet.next()) readRecord(resultSet) else null
				}
			}
		}
	}

	private fun readRecord(resultSet: java.sql.ResultSet): CodeStatsRecord {
		val breakdownJson = resultSet.getString("language_breakdown")
		val breakdown: Map<String, Long> = runCatching {
			gson.fromJson<Map<String, Long>>(breakdownJson, breakdownType)
		}.getOrNull() ?: emptyMap()
		return CodeStatsRecord(
			id = resultSet.getLong("id"),
			jobId = resultSet.getString("job_id"),
			pipelineName = resultSet.getString("pipeline_name"),
			repository = resultSet.getString("repository"),
			ref = resultSet.getString("ref"),
			commitSha = resultSet.getString("commit_sha"),
			totalLines = resultSet.getLong("total_lines"),
			fileCount = resultSet.getLong("file_count"),
			languageBreakdown = breakdown,
			createdAt = resultSet.getLong("created_at"),
		)
	}
}
