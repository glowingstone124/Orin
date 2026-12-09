package org.qo.logs

import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal interface LogSource : AutoCloseable {
	fun poll(cursor: LogCursor?): LogBatch
	override fun close() = Unit
}

private val levelPattern = Regex("""(?:^|[\s\[/])(TRACE|DEBUG|INFO|WARN(?:ING)?|ERROR|SEVERE|FATAL)(?=$|[\s\]:])""")
private const val TRUNCATED = " [truncated]"

private fun logEvent(service: String, time: Long, message: String, fallbackLevel: String = "UNKNOWN"): LogEvent {
	val level = when (val match = levelPattern.find(message.take(120))?.groupValues?.get(1)) {
		"WARNING" -> "WARN"
		"SEVERE" -> "ERROR"
		else -> match ?: fallbackLevel
	}
	val bytes = message.toByteArray(Charsets.UTF_8)
	val bounded = if (bytes.size <= MAX_LOG_MESSAGE_BYTES) message else {
		var length = MAX_LOG_MESSAGE_BYTES - TRUNCATED.length
		while ((bytes[length].toInt() and 0xc0) == 0x80) length--
		String(bytes, 0, length, Charsets.UTF_8) + TRUNCATED
	}
	return LogEvent(UUID.randomUUID().toString(), service, time, level, bounded)
}

private data class SourceLine(val text: String, val size: Long, val complete: Boolean, val truncated: Boolean)

private fun InputStream.readSourceLine(limit: Int): SourceLine? {
	val bytes = ByteArrayOutputStream()
	var size = 0L
	while (true) {
		val byte = read()
		val complete = byte == '\n'.code
		if (complete || byte == -1) {
			if (size == 0L && !complete) return null
			return SourceLine(bytes.toString(Charsets.UTF_8).removeSuffix("\r"), size + if (complete) 1 else 0,
				complete, size > limit)
		}
		if (size < limit) bytes.write(byte)
		size++
	}
}

internal class FileLogSource(private val service: String, private val path: Path) : LogSource {
	private var channel: FileChannel? = null
	private var marker: String? = null

	override fun poll(cursor: LogCursor?): LogBatch {
		val currentMarker = try {
			val attributes = Files.readAttributes(path, BasicFileAttributes::class.java)
			if (!attributes.isRegularFile) throw IOException("Log target is not a regular file.")
			"${attributes.fileKey()}:${attributes.creationTime()}"
		} catch (missing: NoSuchFileException) {
			if (channel == null) throw missing
			null
		}
		val current = channel ?: open(requireNotNull(currentMarker))
		val fileSize = current.size()
		var position = when {
			cursor != null && cursor.marker == marker && cursor.position <= fileSize -> cursor.position
			cursor == null -> (fileSize - 65_536).coerceAtLeast(0)
			else -> 0
		}
		current.position((position - 1).coerceAtLeast(0))
		val input = Channels.newInputStream(current).buffered()
		if (position > 0) {
			val priorByte = input.read()
			if (cursor == null && priorByte != '\n'.code) {
				val partial = input.readSourceLine(0)
				if (partial?.complete == true) position += partial.size
				else return LogBatch(null)
			}
		}
		val events = mutableListOf<LogEvent>()
		while (events.size < MAX_LOG_BATCH) {
			val line = input.readSourceLine(MAX_LOG_MESSAGE_BYTES + 1) ?: break
			if (!line.complete) break
			position += line.size
			events.add(logEvent(service, System.currentTimeMillis(), line.text))
		}
		if (events.isEmpty() && currentMarker != null && currentMarker != marker) {
			open(currentMarker)
			return LogBatch(LogCursor(currentMarker))
		}
		return LogBatch(LogCursor(requireNotNull(marker), position), events)
	}

	private fun open(identity: String): FileChannel {
		val next = FileChannel.open(path)
		channel?.close()
		channel = next
		marker = identity
		return next
	}

	override fun close() {
		channel?.close()
	}
}

internal class CommandLogSource(private val source: LogSourceConfig) : LogSource {
	private val timeouts = Executors.newSingleThreadScheduledExecutor { task ->
		Thread(task, "orin-log-source-timeouts").apply { isDaemon = true }
	}

	override fun poll(cursor: LogCursor?): LogBatch {
		val docker = source.type == "docker"
		val dockerSince = if (docker && cursor != null) Instant.parse(cursor.marker) else null
		val args = if (docker) {
			val start = if (dockerSince == null) "--tail=200" else "--since=${dockerSince.minusNanos(1)}"
			listOf("docker", "logs", "--timestamps", start, "--", source.target)
		} else {
			val start = if (cursor == null) "--lines=200" else "--after-cursor=${cursor.marker}"
			listOf("journalctl", "--quiet", "--no-pager", "--output=json", "--output-fields=MESSAGE,PRIORITY",
				"--unit=${source.target}", start)
		}
		val process = ProcessBuilder(args).redirectErrorStream(true).start()
		process.outputStream.close()
		val timeout = timeouts.schedule({ process.destroyForcibly() }, 10, TimeUnit.SECONDS)
		try {
			val events = mutableListOf<LogEvent>()
			var next = cursor
			var alreadyRead = cursor?.position ?: 0
			process.inputStream.buffered().use { input ->
				while (events.size < MAX_LOG_BATCH) {
					val line = input.readSourceLine(if (docker) MAX_LOG_MESSAGE_BYTES + 64 else 65_536) ?: break
					if (docker) {
						val stamp = line.text.substringBefore(' ')
						val time = runCatching { Instant.parse(stamp) }.getOrNull() ?: continue
						val normalized = time.toString()
						if (dockerSince != null && time < dockerSince) continue
						if (cursor?.marker == normalized && alreadyRead > 0) {
							alreadyRead--
							continue
						}
						val position = if (next?.marker == normalized) next.position + 1 else 1
						next = LogCursor(normalized, position)
						events.add(logEvent(source.service, time.toEpochMilli(), line.text.substringAfter(' ', "")))
					} else if (!line.truncated) {
						val record = runCatching { JsonParser.parseString(line.text).asJsonObject }.getOrNull() ?: continue
						fun field(name: String) = record[name]?.takeIf { it.isJsonPrimitive }?.asString
						val marker = field("__CURSOR") ?: continue
						val time = field("__REALTIME_TIMESTAMP")?.toLongOrNull() ?: continue
						val message = field("MESSAGE") ?: "[binary journal message]"
						val level = when (field("PRIORITY")?.toIntOrNull()) {
							0, 1, 2 -> "FATAL"
							3 -> "ERROR"
							4 -> "WARN"
							5, 6 -> "INFO"
							7 -> "DEBUG"
							else -> "UNKNOWN"
						}
						next = LogCursor(marker)
						events.add(logEvent(source.service, time / 1_000, message, level))
					}
				}
			}
			if (events.size < MAX_LOG_BATCH && process.waitFor() != 0) {
				throw IOException("Log command ${args.first()} exited with status ${process.exitValue()}.")
			}
			return LogBatch(next, events)
		} finally {
			timeout.cancel(false)
			if (process.isAlive) process.destroyForcibly()
		}
	}

	override fun close() {
		timeouts.shutdownNow()
	}
}
