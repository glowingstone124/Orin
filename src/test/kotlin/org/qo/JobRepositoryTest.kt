package org.qo

import org.qo.cluster.JobRegistry
import org.qo.cluster.JobStatus
import org.qo.persistence.Database
import org.qo.persistence.JobRepository
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JobRepositoryTest {
	private lateinit var dbFile: java.nio.file.Path
	private lateinit var repository: JobRepository

	@BeforeTest
	fun setup() {
		dbFile = Files.createTempDirectory("orin-jobrepo").resolve("orin-test.db")
		assertTrue(Database.init(dbFile.toString()))
		repository = JobRepository(retentionDays = 30)
	}

	@AfterTest
	fun tearDown() {
		Database.close()
		dbFile.parent.toFile().deleteRecursively()
	}

	@Test
	fun `job lifecycle events persist and can be read back`() {
		val registry = JobRegistry(repository)
		val job = registry.createJob(
			pipelineName = "demo",
			trigger = "github.push",
			inputs = mapOf("ref" to "refs/heads/main", "commit" to "abc123"),
		)

		val stored = repository.getJob(job.id)
		assertNotNull(stored)
		assertEquals("demo", stored.pipelineName)
		assertEquals("github.push", stored.trigger)
		assertEquals("QUEUED", stored.status)
		assertEquals("abc123", stored.inputs["commit"])

		registry.appendLog(job.id, "first line")
		registry.appendLog(job.id, "second line")
		registry.updateStatus(job.id, JobStatus.RUNNING, "Executing")
		registry.updateStatus(job.id, JobStatus.SUCCESS, "completed")

		val finished = repository.getJob(job.id)
		assertNotNull(finished)
		assertEquals("SUCCESS", finished.status)
		assertEquals("completed", finished.message)
		assertNotNull(finished.completedAt)

		val logs = repository.getLogLines(job.id)
		assertEquals(
			listOf("first line", "second line", "[RUNNING] Executing", "[SUCCESS] completed"),
			logs,
		)
	}

	@Test
	fun `listJobs filters by pipeline and newest first`() {
		val registry = JobRegistry(repository)
		val first = registry.createJob("alpha", "manual", emptyMap())
		Thread.sleep(5)
		registry.createJob("beta", "manual", emptyMap())
		registry.updateStatus(first.id, JobStatus.FAILED, "boom")

		assertEquals(listOf("beta", "alpha"), repository.listJobs().map { it.pipelineName })
		assertEquals(listOf("alpha"), repository.listJobs(pipeline = "alpha").map { it.pipelineName })
		assertEquals(1, repository.listJobs(status = "FAILED").size)
	}

	@Test
	fun `jobs created before the retention cutoff are pruned`() {
		// Seed an outdated row directly, then let the next job creation prune it.
		val cutoff = System.currentTimeMillis() - 40L * 24 * 60 * 60 * 1000
		Database.withConnection { conn ->
			conn.prepareStatement(
				"INSERT INTO jobs (id, pipeline_name, trigger, inputs_json, status, created_at) VALUES ('old-job', 'old', 'manual', '{}', 'SUCCESS', ?)"
			).use { statement ->
				statement.setLong(1, cutoff)
				statement.executeUpdate()
			}
		}
		assertNotNull(repository.getJob("old-job"))

		val registry = JobRegistry(repository)
		val job = registry.createJob("fresh", "manual", emptyMap())

		assertNull(repository.getJob("old-job"))
		assertNotNull(repository.getJob(job.id))
	}

	@Test
	fun `persistence survives a restart on the same database file`() {
		val registry = JobRegistry(repository)
		val job = registry.createJob("restart", "manual", emptyMap())
		registry.updateStatus(job.id, JobStatus.SUCCESS, "done")

		Database.close()
		assertTrue(Database.init(dbFile.toString()))
		val reopened = JobRepository(retentionDays = 30)

		val stored = reopened.getJob(job.id)
		assertNotNull(stored)
		assertEquals("SUCCESS", stored.status)
		assertEquals("done", stored.message)
		assertTrue(reopened.getLogLines(job.id).isNotEmpty())
	}
}
