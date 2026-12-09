package org.qo.persistence

import com.google.gson.Gson
import com.google.gson.JsonParser
import io.github.oshai.kotlinlogging.KotlinLogging
import org.qo.Config
import org.qo.INSTANCE_TOKEN_HEADER
import org.sqlite.SQLiteConnection
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.jar.JarFile

internal class ReleaseGuard(private val root: Path, private val config: Config.Cfg) {
	private val logger = KotlinLogging.logger("ReleaseGuard")
	private val gson = Gson()
	private val state = root.resolve(".orin-release")
	private val backups = state.resolve("backups")
	private val pending = state.resolve("pending.json")
	private val verified = state.resolve("verified.json")
	private val jobs = root.resolve(config.database.path).normalize()
	private val serviceLogs = config.serviceLogs.path.takeIf { config.serviceLogs.enabled }?.let(root::resolve)?.normalize()

	internal data class Snapshot(val snapshot: String, val jobs: Int, val buildLogLines: Long)
	internal data class Startup(val snapshot: Snapshot, val cutoff: Long)

	init {
		createPrivateDirectories(backups)
	}

	fun beforeOpen(): Startup? = lock {
		latest()?.also(::checkHistory)
	}

	fun verifyStartup(startup: Startup?, repository: JobRepository) = lock {
		val baseline = startup ?: Startup(snapshot(allowNewServiceLogs = true), Long.MIN_VALUE)
		checkHistory(baseline)
		openReadOnly(snapshotDir(baseline.snapshot).resolve("jobs.db")).use { archived ->
			archived.prepareStatement(
				"SELECT id, status, pipeline_name, EXISTS(SELECT 1 FROM job_logs WHERE job_id = jobs.id) " +
					"FROM jobs WHERE created_at >= ? ORDER BY created_at DESC LIMIT 5"
			).use { statement ->
				statement.setLong(1, baseline.cutoff)
				statement.executeQuery().use { rows ->
					while (rows.next()) {
						val id = rows.getString(1)
						val expectedStatus = rows.getString(2)
						val job = checkNotNull(repository.getJob(id)) { "Build $id is missing from the job repository." }
						check(job.pipelineName == rows.getString(3) &&
							(expectedStatus !in terminalStatuses || job.status == expectedStatus)) {
							"Build $id returned different history from the job repository."
						}
						check(!rows.getBoolean(4) || repository.getLogLines(id).isNotEmpty()) {
							"Build $id is missing its persisted output."
						}
					}
				}
			}
		}
		writeManifest(verified, baseline.snapshot)
		if (readManifest(pending)?.snapshot == baseline.snapshot.snapshot) Files.deleteIfExists(pending)
		logger.info {
			"Verified build history against ${baseline.snapshot.snapshot} " +
				"(${baseline.snapshot.jobs} builds, ${baseline.snapshot.buildLogLines} log lines in snapshot)."
		}
	}

	fun backupAfterShutdown() {
		try {
			lock { snapshot() }
		} catch (error: Exception) {
			logger.error(error) { "Could not complete the shutdown backup. Previous SQLite snapshots are still available." }
		}
	}

	fun stage(candidate: Path) = lock {
		val installed = root.resolve("Orin-all.jar")
		val source = candidate.toRealPath()
		require(!Files.isSameFile(source, installed)) { "Choose a candidate outside the live Orin-all.jar path." }
		JarFile(source.toFile()).use { jar ->
			require(jar.getJarEntry("org/qo/MainKt.class") != null &&
				jar.manifest?.mainAttributes?.getValue("Main-Class") == "org.qo.MainKt") { "Invalid Orin JAR." }
		}
		requireIdle()
		// A request can still complete during staging. The shutdown backup includes those committed changes.
		val backup = snapshot()
		val previousJar = snapshotDir(backup).resolve(installed.fileName)
		Files.copy(installed, previousJar, COPY_ATTRIBUTES)
		val temporary = Files.createTempFile(root, ".orin-candidate-", ".jar")
		try {
			// Start from the live file's attributes before writing the new bytes.
			Files.copy(installed, temporary, REPLACE_EXISTING, COPY_ATTRIBUTES)
			Files.newInputStream(source).use { input ->
				Files.newOutputStream(temporary).use { output -> input.transferTo(output) }
			}
			FileChannel.open(temporary, WRITE).use { it.force(true) }
			Files.move(temporary, installed, ATOMIC_MOVE, REPLACE_EXISTING)
		} finally {
			Files.deleteIfExists(temporary)
		}
		logger.info { "Orin candidate staged. Previous JAR at $previousJar. Restart Orin through its supervisor." }
	}

	private fun latest(): Startup? {
		readManifest(pending)?.let { return Startup(it, Long.MIN_VALUE) }
		val retentionDays = config.database.retentionDays
		val cutoff = if (retentionDays > 0) Instant.now().minus(Duration.ofDays(retentionDays.toLong())).toEpochMilli()
			else Long.MIN_VALUE
		return readManifest(verified)?.let { Startup(it, cutoff) }
	}

	private fun snapshot(allowNewServiceLogs: Boolean = false): Snapshot {
		latest()?.let(::checkHistory)
		val directory = Files.createTempDirectory(backups, "${System.currentTimeMillis()}-")
		val jobsCopy = directory.resolve("jobs.db")
		copyDatabase(jobs, jobsCopy)
		if (serviceLogs != null && (!allowNewServiceLogs || Files.exists(serviceLogs))) {
			copyDatabase(serviceLogs, directory.resolve("service-logs.db"))
		}
		val result = openReadOnly(jobsCopy).use {
			Snapshot(directory.fileName.toString(), count(it, "jobs").toInt(), count(it, "job_logs"))
		}
		writeManifest(directory.resolve("manifest.json"), result)
		writeManifest(pending, result)
		logger.info { "SQLite backup $directory has ${result.jobs} builds and ${result.buildLogLines} build log lines." }
		return result
	}

	private fun checkHistory(startup: Startup) {
		val directory = snapshotDir(startup.snapshot)
		val archived = directory.resolve("jobs.db")
		openReadOnly(jobs).use { live ->
			checkIntegrity(live, jobs)
			live.prepareStatement("ATTACH DATABASE ? AS archived").use { attach ->
				attach.setString(1, archived.toUri().toASCIIString() + "?mode=ro")
				attach.execute()
			}
			requireNoMissing(live, startup.cutoff, """
				SELECT COUNT(*) FROM archived.jobs AS old WHERE old.created_at >= ? AND NOT EXISTS (
					SELECT 1 FROM main.jobs AS current
					WHERE current.id = old.id AND current.pipeline_name = old.pipeline_name
						AND current.trigger = old.trigger AND current.created_at = old.created_at
						AND current.inputs_json = old.inputs_json
						AND (old.status NOT IN ('SUCCESS', 'FAILED') OR (
							current.status = old.status AND current.completed_at IS old.completed_at
							AND current.message IS old.message
						))
				)
			""".trimIndent(), "builds", archived)
			requireNoMissing(live, startup.cutoff, """
				SELECT COUNT(*) FROM archived.job_logs AS old
				WHERE (? = -9223372036854775808 OR EXISTS (
					SELECT 1 FROM archived.jobs WHERE id = old.job_id AND created_at >= ?
				)) AND NOT EXISTS (
					SELECT 1 FROM main.job_logs AS current
					WHERE current.job_id = old.job_id AND current.seq = old.seq AND current.line = old.line
				)
			""".trimIndent(), "build log lines", archived, parameters = 2)
		}
		if (serviceLogs != null && Files.isRegularFile(directory.resolve("service-logs.db"))) {
			openReadOnly(serviceLogs).use { checkIntegrity(it, serviceLogs) }
		}
	}

	private fun requireNoMissing(
		live: Connection, cutoff: Long, sql: String, label: String, archived: Path, parameters: Int = 1,
	) {
		val missing = live.prepareStatement(sql).use { statement ->
			for (index in 1..parameters) statement.setLong(index, cutoff)
			statement.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) }
		}
		check(missing == 0L) { "$missing archived $label are missing or changed. SQLite snapshot: $archived" }
	}

	private fun copyDatabase(source: Path, target: Path) {
		openReadOnly(source).use { read ->
			check(read.unwrap(SQLiteConnection::class.java).database.backup("main", target.toString(), null) == 0) {
				"SQLite backup failed for $source."
			}
		}
		openReadOnly(target).use { checkIntegrity(it, target) }
	}

	private fun openReadOnly(path: Path): Connection {
		check(Files.isRegularFile(path)) { "SQLite file is missing: $path" }
		return DriverManager.getConnection("jdbc:sqlite:${path.toUri().toASCIIString()}?mode=ro")
	}

	private fun checkIntegrity(conn: Connection, path: Path) {
		conn.createStatement().use { statement ->
			statement.executeQuery("PRAGMA quick_check").use { rows ->
				check(rows.next() && rows.getString(1) == "ok" && !rows.next()) { "SQLite integrity check failed: $path" }
			}
		}
	}

	private fun count(conn: Connection, table: String): Long =
		conn.createStatement().use { statement ->
			statement.executeQuery("SELECT COUNT(*) FROM $table").use { rows -> check(rows.next()); rows.getLong(1) }
		}

	private fun snapshotDir(snapshot: Snapshot): Path {
		val name = snapshot.snapshot
		require(name.matches(Regex("[A-Za-z0-9_-]+"))) { "Invalid backup reference." }
		return backups.resolve(name)
	}

	private fun readManifest(path: Path): Snapshot? =
		if (Files.exists(path)) checkNotNull(gson.fromJson(Files.readString(path), Snapshot::class.java)) else null

	private fun writeManifest(path: Path, snapshot: Snapshot) {
		val temporary = Files.createTempFile(path.parent, ".manifest-", ".tmp")
		try {
			Files.writeString(temporary, gson.toJson(snapshot) + "\n")
			FileChannel.open(temporary, WRITE).use { it.force(true) }
			Files.move(temporary, path, ATOMIC_MOVE, REPLACE_EXISTING)
		} finally {
			Files.deleteIfExists(temporary)
		}
	}

	private fun requireIdle() {
		val token = requireNotNull(config.instance.token) { "[Instance] token is required for staging." }
		val host = when (config.webhook.endpoint) {
			"0.0.0.0" -> "127.0.0.1"
			"::", "[::]" -> "::1"
			else -> config.webhook.endpoint
		}
		HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().use { client ->
			fun get(path: String): String {
				val request = HttpRequest.newBuilder(URI("http", null, host, config.webhook.port, path, null, null))
					.header(INSTANCE_TOKEN_HEADER, token)
					.timeout(Duration.ofSeconds(5)).build()
				val response = client.send(request, HttpResponse.BodyHandlers.ofString())
				check(response.statusCode() == 200) { "Orin management API returned HTTP ${response.statusCode()}." }
				return response.body()
			}
			val status = JsonParser.parseString(get("/api/status")).asJsonObject
			val queue = status.getAsJsonObject("queue")
			check(status["status"].asString == "UP" && queue["queuedCount"].asInt == 0 && queue["activeCount"].asInt == 0) {
				"Wait for active and queued pipelines before staging an update."
			}
			val jobs = JsonParser.parseString(get("/api/jobs")).asJsonArray
			check(jobs.none { it.asJsonObject["status"].asString in setOf("QUEUED", "RUNNING") }) {
				"Orin is still reporting queued or running jobs."
			}
		}
	}

	private fun <T> lock(block: () -> T): T =
		FileChannel.open(state.resolve("release.lock"), CREATE, WRITE).use { channel ->
			channel.lock().use { block() }
		}

	private fun createPrivateDirectories(path: Path) {
		if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
			Files.createDirectories(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
		} else {
			Files.createDirectories(path)
		}
	}

	private companion object {
		val terminalStatuses = setOf("SUCCESS", "FAILED")
	}
}
