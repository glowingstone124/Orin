package org.qo.cluster

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.qo.Config
import org.qo.INSTANCE_TOKEN_HEADER
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

private const val SHELL_PEER_HEADER = "X-Orin-Shell-Token"
private const val MAX_INPUT = 16_384
private const val MAX_BODY = 24_576
private const val MAX_SESSIONS = 4
private const val READ_BYTES = 16_384
private const val KEEP_BYTES = 262_144
private const val HEARTBEAT_MS = 15_000L
private const val PEER_READ_TIMEOUT_MS = 23_000L
private const val STREAM_DURATION_MS = 60_000L
private val EVENT_STREAM = ContentType.Text.EventStream
private val SHELL_ID = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
private val TERMINAL_GSON = GsonBuilder().serializeNulls().create()

private class ShellFailure(val status: HttpStatusCode, message: String) : RuntimeException(message)
private fun fail(status: HttpStatusCode, message: String): Nothing = throw ShellFailure(status, message)
private fun badInput(): Nothing = fail(HttpStatusCode.BadRequest, "Invalid terminal request")
private fun notFound(): Nothing = fail(HttpStatusCode.NotFound, "Terminal session not found")

private data class TerminalSize(val rows: Int, val cols: Int)
private data class TerminalOutput(val data: String, val offset: Long, val closed: Boolean,
								  val exitCode: Int?, val dropped: Boolean)
private data class ShellReply(val status: HttpStatusCode, val json: String? = null)
private fun jsonReply(value: Any, status: HttpStatusCode = HttpStatusCode.OK) =
	ShellReply(status, TERMINAL_GSON.toJson(value))
private val noContent = ShellReply(HttpStatusCode.NoContent)

internal class NodeShells(private val config: Config.Shell, remotes: List<Config.Remote>) : AutoCloseable {
	private val workers = remotes.associateBy { it.name }
	private val sessions = ConcurrentHashMap<String, Session>()
	private val limit = Any()
	private var closed = false
	private val gson = Gson()
	private val client = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build()
	private val reaper = if (config.enabled) Executors.newSingleThreadScheduledExecutor {
		Thread(it, "orin-shell-cleanup").apply { isDaemon = true }
	}.also { it.scheduleWithFixedDelay(::reap, 10, 10, TimeUnit.SECONDS) } else null

	private data class Session(val owner: String, val terminal: Terminal, val created: Long = System.nanoTime()) {
		val readers = Semaphore(2) // Allow brief overlap during stream renewal.
		@Volatile
		var lastInput: Long = created
		fun expired(now: Long): Boolean =
			now - lastInput > TimeUnit.MINUTES.toNanos(5) || now - created > TimeUnit.MINUTES.toNanos(30)
	}

	internal fun operator(uid: Long?): String {
		if (!config.enabled) fail(HttpStatusCode.Forbidden, "Interactive Shell is disabled")
		if (uid == null || uid <= 0 || uid !in config.allowedUids)
			fail(HttpStatusCode.Forbidden, "Interactive Shell is restricted to explicitly authorized CAS operators")
		return "cas:$uid"
	}

	internal fun peer(secret: String?, instanceCredential: String?): String {
		val expected = config.remoteToken?.takeIf { it.length >= 32 }
		if (!config.enabled || expected == null || secret == null || expected == instanceCredential?.trim() ||
			!MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), secret.toByteArray(Charsets.UTF_8))
		) fail(HttpStatusCode.Forbidden, "Remote interactive Shell is disabled or peer authorization failed")
		return "worker-peer"
	}

	private fun open(owner: String, node: String?, size: TerminalSize): String = synchronized(limit) {
		if (closed) fail(HttpStatusCode.ServiceUnavailable, "Interactive Shell is stopping")
		if (sessions.size >= MAX_SESSIONS) fail(HttpStatusCode.TooManyRequests, "Terminal capacity reached")
		val terminal = if (node == null) {
			val helper = javaClass.getResourceAsStream("/orin/pty_bridge.py")?.use { it.readAllBytes().toString(Charsets.UTF_8) }
				?: fail(HttpStatusCode.ServiceUnavailable, "PTY helper is unavailable")
			if (!config.executable.startsWith('/')) fail(HttpStatusCode.ServiceUnavailable, "The configured shell must be an absolute path")
			try {
				LocalTerminal(config, helper, size)
			} catch (_: IOException) {
				fail(HttpStatusCode.ServiceUnavailable, "Unable to start PTY helper; check the Python 3 and Shell executable configuration")
			}
		} else {
			val remote = workers[node] ?: fail(HttpStatusCode.NotFound, "Unknown worker")
			val instanceToken = remote.instanceToken?.takeIf(String::isNotBlank)
			val shellToken = remote.shellToken?.takeIf { it.length >= 32 }
			if (instanceToken == null || shellToken == null || shellToken == instanceToken.trim())
				fail(HttpStatusCode.Forbidden, "Interactive Shell is not configured for this worker")
			val transport = WorkerTransport(remote.url.trimEnd('/'), instanceToken, shellToken)
			val started = transport.call("POST", "", gson.toJson(size))
			val id = runCatching { JsonParser.parseString(started.json).asJsonObject["sessionId"].asString }.getOrNull()
			if (id == null || !SHELL_ID.matches(id)) fail(HttpStatusCode.BadGateway, "Invalid worker terminal response")
			RemoteTerminal(transport, id)
		}
		val id = UUID.randomUUID().toString()
		sessions[id] = Session(owner, terminal)
		id
	}

	private fun find(owner: String, id: String): Session {
		if (!SHELL_ID.matches(id)) notFound()
		val entry = sessions[id] ?: notFound()
		if (entry.owner != owner || entry.expired(System.nanoTime())) notFound()
		return entry
	}

	private fun reap() {
		val now = System.nanoTime()
		for ((id, entry) in sessions) {
			if (entry.expired(now) && sessions.remove(id, entry)) runCatching { entry.terminal.close() }
		}
	}

	override fun close() {
		synchronized(limit) { closed = true }
		reaper?.shutdownNow()
		for ((id, entry) in sessions) {
			if (sessions.remove(id, entry)) runCatching { entry.terminal.close() }
		}
	}

	private inner class WorkerTransport(val url: String, val instanceToken: String, val shellToken: String) {
		private fun request(suffix: String): HttpRequest.Builder =
			try {
				val uri = URI.create("$url/remote/shell/sessions$suffix")
				// Terminal credentials must not traverse cleartext networks.
				if (uri.scheme != "https" && !(uri.scheme == "http" && uri.host in setOf("localhost", "127.0.0.1", "[::1]")))
					fail(HttpStatusCode.Forbidden, "Worker Shell requires HTTPS (except loopback)")
				HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(4))
					.header(INSTANCE_TOKEN_HEADER, instanceToken)
					.header(SHELL_PEER_HEADER, shellToken)
			} catch (_: IllegalArgumentException) {
				fail(HttpStatusCode.BadGateway, "Invalid worker terminal URL")
			}

		fun call(method: String, suffix: String, payload: String? = null): ShellReply {
			val request = request(suffix).header(HttpHeaders.ContentType, "application/json")
				.method(method, if (payload == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(payload))
				.build()
			val pending = client.sendAsync(request) { BoundedNodeBody(24_576) }
			val reply = try { pending.get(4, TimeUnit.SECONDS) }
			catch (_: Exception) { fail(HttpStatusCode.BadGateway, "Worker terminal is unavailable") }
			finally { if (!pending.isDone) pending.cancel(true) }
			return when (val status = HttpStatusCode.fromValue(reply.statusCode())) {
				HttpStatusCode.OK, HttpStatusCode.Created -> ShellReply(status, reply.body().toString(Charsets.UTF_8))
				HttpStatusCode.NoContent -> noContent
				HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden -> fail(HttpStatusCode.Forbidden, "Worker rejected Shell authorization")
				HttpStatusCode.NotFound -> fail(HttpStatusCode.NotFound, "Worker terminal unavailable or expired")
				HttpStatusCode.Conflict -> fail(HttpStatusCode.Conflict, "Worker terminal is closed or busy")
				HttpStatusCode.TooManyRequests -> fail(status, "Worker terminal capacity reached")
				else -> fail(HttpStatusCode.BadGateway, "Worker terminal request failed")
			}
		}

		suspend fun events(suffix: String): InputStream {
			val request = request(suffix).header(HttpHeaders.Accept, EVENT_STREAM.toString())
				.header(HttpHeaders.AcceptEncoding, "identity").GET().build()
			val reply = try {
				client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).await()
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				fail(HttpStatusCode.BadGateway, "Worker terminal stream is unavailable")
			}
			val mime = reply.headers().firstValue(HttpHeaders.ContentType).orElse("").substringBefore(';').trim()
			if (reply.statusCode() == 200 && mime.equals(EVENT_STREAM.toString(), ignoreCase = true)) return reply.body()
			reply.body().close()
			when (reply.statusCode()) {
				401, 403 -> fail(HttpStatusCode.Forbidden, "Worker rejected Shell authorization")
				404 -> notFound()
				409, 429 -> fail(HttpStatusCode.Conflict, "Worker terminal stream is busy")
				else -> fail(HttpStatusCode.BadGateway, "Worker did not provide a terminal event stream")
			}
		}
	}

	fun install(route: Route, casUid: (ApplicationCall) -> Long?) {
		fun register(path: String, worker: Boolean) {
			route.route(path) {
				fun ApplicationCall.owner() = if (worker) peer(request.header(SHELL_PEER_HEADER), request.header(INSTANCE_TOKEN_HEADER)) else operator(casUid(this))
				post {
					call.reply {
						val owner = call.owner()
						val request = call.shellBody()
						val value = request["node"]
						val node = if (value == null || value.isJsonNull) null
							else value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotBlank() } ?: badInput()
						if (worker && node != null) badInput()
						jsonReply(mapOf("sessionId" to open(owner, node, request.terminalSize())), HttpStatusCode.Created)
					}
				}
				route("/{id}") {
					get("/output") {
						call.reply {
							val id = call.parameters["id"] ?: notFound()
							val entry = find(call.owner(), id)
							val raw = call.request.queryParameters["offset"] ?: "0"
							val offset = raw.toLongOrNull()?.takeIf { it >= 0 } ?: badInput()
							entry.terminal.read(offset)
						}
					}
					get("/events") {
						call.events { find(call.owner(), call.parameters["id"] ?: notFound()) }
					}
					post("/input") {
						call.reply {
							val entry = find(call.owner(), call.parameters["id"] ?: notFound())
							val data = call.shellBody()["data"]
							if (data == null || !data.isJsonPrimitive || !data.asJsonPrimitive.isString) badInput()
							val bytes = try { Base64.getDecoder().decode(data.asString) } catch (_: IllegalArgumentException) { badInput() }
							if (bytes.isEmpty() || bytes.size > MAX_INPUT) badInput()
							entry.terminal.input(bytes).also { entry.lastInput = System.nanoTime() }
						}
					}
					post("/resize") {
						call.reply {
							val entry = find(call.owner(), call.parameters["id"] ?: notFound())
							entry.terminal.resize(call.shellBody().terminalSize())
						}
					}
					delete {
						call.reply {
							val id = call.parameters["id"] ?: notFound()
							val entry = find(call.owner(), id)
							if (sessions.remove(id, entry)) entry.terminal.close()
							noContent
						}
					}
				}
			}
		}
		register("/api/cluster/shell/sessions", false)
		register("/remote/shell/sessions", true)
	}

	private suspend fun ApplicationCall.events(session: () -> Session) {
		try {
			val entry = session()
			val offset = (request.queryParameters["offset"] ?: "0").toLongOrNull()?.takeIf { it >= 0 } ?: badInput()
			if (!entry.readers.tryAcquire()) fail(HttpStatusCode.Conflict, "Terminal stream is busy")
			try {
				when (val terminal = entry.terminal) {
					is LocalTerminal -> {
						terminal.validateOffset(offset)
						respondEvents { terminal.events(this, offset) { entry.expired(System.nanoTime()) } }
					}
					is RemoteTerminal -> terminal.events(offset).use { upstream ->
						respondEvents {
							val buffer = ByteArray(READ_BYTES)
							while (true) {
								val count = withTimeoutOrNull(PEER_READ_TIMEOUT_MS) {
									runInterruptible(Dispatchers.IO) { upstream.read(buffer) }
								} ?: break
								if (count == -1) break
								writeFully(buffer, 0, count)
								flush()
							}
						}
					}
				}
			} finally {
				entry.readers.release()
			}
		} catch (e: ShellFailure) {
			reply { throw e }
		}
	}

	private suspend fun ApplicationCall.respondEvents(write: suspend ByteWriteChannel.() -> Unit) {
		response.header(HttpHeaders.CacheControl, "no-store, no-transform")
		response.header("X-Accel-Buffering", "no")
		respondBytesWriter(EVENT_STREAM, producer = write)
	}

	private suspend fun ApplicationCall.reply(block: suspend () -> ShellReply) {
		response.header(HttpHeaders.CacheControl, "no-store")
		val value = try { withContext(Dispatchers.IO) { block() } }
		catch (e: ShellFailure) { jsonReply(mapOf("message" to e.message), e.status) }
		if (value.json == null) respond(value.status)
		else respondText(value.json, ContentType.Application.Json, value.status)
	}

	private suspend fun ApplicationCall.shellBody(): JsonObject {
		if (request.header(HttpHeaders.ContentLength)?.toLongOrNull()?.let { it > MAX_BODY } == true)
			fail(HttpStatusCode.PayloadTooLarge, "Terminal request too large")
		val channel = receiveChannel()
		val data = withTimeoutOrNull(5_000) {
			val buffer = ByteArray(4096)
			val bytes = ByteArrayOutputStream()
			while (true) {
				val count = channel.readAvailable(buffer, 0, buffer.size)
				if (count < 0) break
				if (count > MAX_BODY - bytes.size()) fail(HttpStatusCode.PayloadTooLarge, "Terminal request too large")
				bytes.write(buffer, 0, count)
			}
			bytes.toString(Charsets.UTF_8)
		} ?: fail(HttpStatusCode.RequestTimeout, "Terminal request timed out")
		return runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: badInput()
	}

	private fun JsonObject.terminalSize(): TerminalSize {
		fun dimension(name: String) = get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
			?.asString?.toIntOrNull()?.takeIf { it in 1..500 } ?: badInput()
		return TerminalSize(dimension("rows"), dimension("cols"))
	}

	private sealed interface Terminal : AutoCloseable {
		fun read(offset: Long): ShellReply
		fun input(data: ByteArray): ShellReply
		fun resize(size: TerminalSize): ShellReply
	}

	private inner class RemoteTerminal(val worker: WorkerTransport, val id: String) : Terminal {
		override fun read(offset: Long) = worker.call("GET", "/$id/output?offset=$offset")
		suspend fun events(offset: Long) = worker.events("/$id/events?offset=$offset")
		override fun input(data: ByteArray) = worker.call("POST", "/$id/input",
			gson.toJson(mapOf("data" to Base64.getEncoder().encodeToString(data))))
		override fun resize(size: TerminalSize) = worker.call("POST", "/$id/resize", gson.toJson(size))
		override fun close() { runCatching { worker.call("DELETE", "/$id") } }
	}

	private class LocalTerminal(config: Config.Shell, helper: String, size: TerminalSize) : Terminal {
		private val process = ProcessBuilder(config.pythonExecutable, "-I", "-u", "-c", helper,
			config.executable, size.rows.toString(), size.cols.toString()).apply {
			redirectError(ProcessBuilder.Redirect.DISCARD)
			environment().apply {
				clear()
				put("PATH", "/usr/local/bin:/opt/homebrew/bin:/usr/bin:/bin")
				put("HOME", System.getProperty("user.home"))
				put("TERM", "xterm-256color")
				put("LANG", "C.UTF-8")
			}
		}.start()
		private val writer = DataOutputStream(process.outputStream)
		private val writerLock = ReentrantLock()
		private val ring = ByteArray(KEEP_BYTES)
		private val changes = MutableStateFlow(0L)
		private var written = 0L
		@Volatile private var finished = false

		init {
			Thread.startVirtualThread {
				try {
					process.inputStream.use {
						val chunk = ByteArray(8192)
						while (true) {
							val n = it.read(chunk)
							if (n < 0) break
							synchronized(ring) {
								for (i in 0 until n) ring[((written + i) % ring.size).toInt()] = chunk[i]
								written += n
							}
								changes.update { it + 1 }
						}
					}
				} catch (_: IOException) {
					// Closing the session releases the pipe.
				} finally {
					// The exit code may not be available until the helper actually exits.
					process.waitFor()
					finished = true
					changes.update { it + 1 }
				}
			}
		}

		fun validateOffset(offset: Long) = synchronized(ring) {
			if (offset > written) badInput()
		}

		private fun snapshot(offset: Long): TerminalOutput = synchronized(ring) {
			if (offset > written) badInput()
			val from = maxOf(offset, written - ring.size)
			val size = minOf(written - from, READ_BYTES.toLong()).toInt()
			val data = ByteArray(size) { i -> ring[((from + i) % ring.size).toInt()] }
			val closed = finished && !process.isAlive && from + size == written
			TerminalOutput(Base64.getEncoder().encodeToString(data), from + size, closed,
				if (closed) process.exitValue() else null, from > offset)
		}

		override fun read(offset: Long) = jsonReply(snapshot(offset))

		suspend fun events(output: ByteWriteChannel, start: Long, expired: () -> Boolean) {
			val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STREAM_DURATION_MS)
			var offset = start
			output.writeStringUtf8(": connected\n\n")
			output.flush()
			while (true) {
				if (expired()) {
					output.writeStringUtf8("event: expired\ndata:\n\n")
					break
				}
				val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
				if (remaining <= 0) {
					output.writeStringUtf8("event: renew\ndata:\n\n")
					break
				}
				val revision = changes.value
				val result = snapshot(offset)
				if (result.data.isNotEmpty() || result.closed || result.dropped) {
					output.writeStringUtf8("data: " + TERMINAL_GSON.toJson(result) + "\n\n")
					output.flush()
					offset = result.offset
					if (result.closed) return
				} else if (withTimeoutOrNull(minOf(remaining, HEARTBEAT_MS)) { changes.first { it != revision } } == null &&
					remaining > HEARTBEAT_MS) {
					output.writeStringUtf8(": heartbeat\n\n")
					output.flush()
				}
			}
			output.flush()
		}

		private fun frame(op: Int, bytes: ByteArray): ShellReply {
			if (!writerLock.tryLock()) fail(HttpStatusCode.Conflict, "Terminal input is busy")
			try {
				if (!process.isAlive) fail(HttpStatusCode.Conflict, "Terminal is closed")
				writer.writeByte(op)
				writer.writeInt(bytes.size)
				writer.write(bytes)
				writer.flush()
			} catch (_: IOException) {
				fail(HttpStatusCode.Conflict, "Terminal is closed")
			} finally { writerLock.unlock() }
			return noContent
		}

		override fun input(data: ByteArray) = frame(0, data)
		override fun resize(size: TerminalSize) = frame(1, ByteBuffer.allocate(4)
			.putShort(size.rows.toShort()).putShort(size.cols.toShort()).array())

		override fun close() {
			if (process.isAlive) {
				process.destroy()
				if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroyForcibly()
			}
		}
	}
}

internal fun Route.clusterShellRoutes(shells: NodeShells, uid: (ApplicationCall) -> Long?) = shells.install(this, uid)
