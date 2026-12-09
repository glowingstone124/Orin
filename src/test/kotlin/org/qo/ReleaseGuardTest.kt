package org.qo

import org.qo.cluster.JobRegistry
import org.qo.cluster.JobStatus
import org.qo.persistence.Database
import org.qo.persistence.JobRepository
import org.qo.persistence.ReleaseGuard
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReleaseGuardTest {
	@Test
	fun `checks persisted build output before serving after a restart`() {
		val root = Files.createTempDirectory("orin-release-test")
		val config = Config.Cfg(webhook = Config.Webhook(true, "127.0.0.1", 0, "fixture"))
		val database = root.resolve(config.database.path).toString()
		try {
			assertTrue(Database.init(database))
			val repository = JobRepository()
			val first = ReleaseGuard(root, config)
			first.verifyStartup(null, repository)
			val registry = JobRegistry(repository)
			val job = registry.createJob("test", "github.push", emptyMap())
			registry.appendLog(job.id, "preserved build output")
			registry.updateStatus(job.id, JobStatus.SUCCESS, "Finished")
			first.backupAfterShutdown()
			Database.close()

			val next = ReleaseGuard(root, config)
			val pending = assertNotNull(next.beforeOpen())
			assertTrue(Database.init(database))
			next.verifyStartup(pending, JobRepository())
			Database.withConnection { it.createStatement().use { statement -> statement.execute("DELETE FROM job_logs") } }
			Database.close()
			val error = assertFailsWith<IllegalStateException> { ReleaseGuard(root, config).beforeOpen() }
			assertContains(error.message.orEmpty(), "build log lines are missing")
		} finally {
			Database.close()
			root.toFile().deleteRecursively()
		}
	}
}
