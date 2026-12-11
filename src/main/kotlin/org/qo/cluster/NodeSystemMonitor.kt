package org.qo.cluster

import com.google.gson.Gson
import com.sun.management.OperatingSystemMXBean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.qo.Config
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit

data class NodeSystemMetrics(
	val osName: String,
	val kernelVersion: String,
	val logicalCpuCount: Int,
	val cpuUsagePercent: Double?,
	val memoryTotalBytes: Long?,
	val memoryUsedBytes: Long?,
	val networkRxBytes: Long?,
	val networkTxBytes: Long?,
	val networkRxBytesPerSecond: Double?,
	val networkTxBytesPerSecond: Double?,
	val timestampMs: Long,
)

data class NodeSystemSnapshot(
	val name: String,
	val local: Boolean,
	val status: String,
	val metrics: NodeSystemMetrics? = null,
	val error: String? = null,
)

class NodeSystemMonitor(remotes: List<Config.Remote>, defaultToken: String?) {
	private val probeLimit = Semaphore(8)
	private val client = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(2))
		.followRedirects(HttpClient.Redirect.NEVER)
		.build()
	private val remoteNodes = remotes.map { RemoteNode(it, defaultToken, client) }
	private val gson = Gson()
	private val sampler = NodeSystemSampler()

	fun local(): NodeSystemMetrics = sampler.sample()

	suspend fun snapshot(): List<NodeSystemSnapshot> = coroutineScope {
		val localNode = NodeSystemSnapshot("local", true, "ok", local())
		val workers = remoteNodes.map { node ->
			async(Dispatchers.IO) { probeLimit.withPermit { readWorker(node) } }
		}
		listOf(localNode) + workers.awaitAll()
	}

	private fun readWorker(node: RemoteNode): NodeSystemSnapshot {
		fun failed(reason: String) = NodeSystemSnapshot(node.remote.name, false, "unavailable", error = reason)
		val request = try {
			val uri = URI.create("${node.baseUrl}/remote/system")
			node.authenticate(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(2)).GET()).build()
		} catch (_: IllegalArgumentException) {
			return failed("Invalid worker URL")
		}
		val pending = client.sendAsync(request) { BoundedNodeBody(16_384) }
		return try {
			val response = pending.get(2, TimeUnit.SECONDS)
			when (response.statusCode()) {
				200 -> {
					val metrics = gson.fromJson(response.body().toString(Charsets.UTF_8), NodeSystemMetrics::class.java)
					if (metrics == null || metrics.logicalCpuCount < 1 || metrics.timestampMs < 1 ||
						metrics.osName.isNullOrBlank() || metrics.kernelVersion.isNullOrBlank()
					) failed("Invalid worker metrics")
					else NodeSystemSnapshot(node.remote.name, false, "ok", metrics)
				}
				401, 403 -> failed("Worker rejected authentication")
				404, 405 -> failed("Worker does not support system metrics")
				else -> failed("Worker returned HTTP ${response.statusCode()}")
			}
		} catch (error: InterruptedException) {
			Thread.currentThread().interrupt()
			failed("Worker request interrupted")
		} catch (_: Exception) {
			failed("Worker metrics unavailable")
		} finally {
			if (!pending.isDone) pending.cancel(true)
		}
	}
}

internal class BoundedNodeBody(private val limit: Int) : HttpResponse.BodySubscriber<ByteArray> {
	private val result = CompletableFuture<ByteArray>()
	private val output = ByteArrayOutputStream()
	private lateinit var subscription: Flow.Subscription

	override fun getBody() = result
	override fun onSubscribe(value: Flow.Subscription) {
		subscription = value
		subscription.request(1)
	}

	override fun onNext(buffers: List<ByteBuffer>) {
		for (buffer in buffers) {
			if (buffer.remaining() > limit - output.size()) {
				subscription.cancel()
				result.completeExceptionally(IllegalArgumentException("System snapshot too large"))
				return
			}
			val bytes = ByteArray(buffer.remaining())
			buffer.get(bytes)
			output.write(bytes)
		}
		subscription.request(1)
	}

	override fun onError(error: Throwable) { result.completeExceptionally(error) }
	override fun onComplete() { result.complete(output.toByteArray()) }
}

internal data class CpuTicks(val total: Long, val idle: Long)
internal data class NetworkBytes(val rx: Long, val tx: Long)

internal fun linuxCpuTicks(text: String): CpuTicks? {
	val cpu = text.lineSequence().firstOrNull { it.startsWith("cpu ") } ?: return null
	val ticks = cpu.trim().split(Regex("\\s+")).drop(1).take(8).map { it.toLongOrNull() ?: return null }
	if (ticks.size < 4 || ticks.any { it < 0 }) return null
	// guest and guest_nice are already included in user and nice.
	return CpuTicks(ticks.sum(), ticks[3] + ticks.getOrElse(4) { 0 })
}

internal fun linuxMemory(text: String): Pair<Long?, Long?> {
	val values = text.lineSequence().mapNotNull { line ->
		val key = line.substringBefore(':')
		if (key !in setOf("MemTotal", "MemAvailable")) null
		else line.substringAfter(':').trim().substringBefore(' ').toLongOrNull()
			?.takeIf { it in 0..Long.MAX_VALUE / 1024 }
			?.let { key to it * 1024 }
	}.toMap()
	val total = values["MemTotal"]?.takeIf { it > 0 }
	val available = values["MemAvailable"]
	return total to if (total != null && available != null && available <= total) total - available else null
}

internal fun linuxNetwork(text: String): NetworkBytes? {
	var rx = 0L
	var tx = 0L
	var count = 0
	for (line in text.lineSequence()) {
		val delimiter = line.indexOf(':')
		if (delimiter < 0 || line.substring(0, delimiter).trim() == "lo") continue
		val counters = line.substring(delimiter + 1).trim().split(Regex("\\s+"))
		val receive = counters.getOrNull(0)?.toLongOrNull()?.takeIf { it >= 0 } ?: continue
		val transmit = counters.getOrNull(8)?.toLongOrNull()?.takeIf { it >= 0 } ?: continue
		if (receive > Long.MAX_VALUE - rx || transmit > Long.MAX_VALUE - tx) return null
		rx += receive
		tx += transmit
		count++
	}
	return if (count > 0) NetworkBytes(rx, tx) else null
}

private class NodeSystemSampler {
	private val os = ManagementFactory.getOperatingSystemMXBean()
	private val platform = os as? OperatingSystemMXBean
	private val linux = os.name.equals("Linux", ignoreCase = true)
	private var previousCpu: CpuTicks? = null
	private var previousNet: NetworkBytes? = null
	private var previousTime: Long? = null
	private var last: NodeSystemMetrics? = null

	@Synchronized
	fun sample(): NodeSystemMetrics {
		val now = System.nanoTime()
		val elapsed = previousTime?.let { (now - it) / 1_000_000_000.0 }
		if (elapsed != null && elapsed < 0.75) last?.let { return it }

		val cpu = if (linux) readProc("stat")?.let(::linuxCpuTicks) else null
		val oldCpu = previousCpu
		val cpuPercent = if (linux) {
			if (cpu != null && oldCpu != null && cpu.total > oldCpu.total) {
				val total = cpu.total - oldCpu.total
				val idle = cpu.idle - oldCpu.idle
				if (idle in 0..total) (total - idle) * 100.0 / total else null
			} else null
		} else platform?.cpuLoad?.takeIf { it in 0.0..1.0 }?.times(100)

		val (totalMemory, usedMemory) = if (linux) readProc("meminfo")?.let(::linuxMemory) ?: (null to null)
		else {
			val total = platform?.totalMemorySize?.takeIf { it > 0 }
			val free = platform?.freeMemorySize
			total to if (total != null && free != null && free in 0..total) total - free else null
		}
		val net = if (linux) readProc("net/dev")?.let(::linuxNetwork) else null
		fun rate(current: Long?, previous: Long?): Double? =
			if (current != null && previous != null && current >= previous && elapsed != null && elapsed > 0)
				(current - previous) / elapsed else null

		val result = NodeSystemMetrics(
			os.name, os.version, os.availableProcessors, cpuPercent, totalMemory, usedMemory,
			net?.rx, net?.tx, rate(net?.rx, previousNet?.rx), rate(net?.tx, previousNet?.tx),
			System.currentTimeMillis(),
		)
		previousCpu = cpu
		previousNet = net
		previousTime = now
		last = result
		return result
	}

	private fun readProc(name: String): String? =
		runCatching { Files.readString(Path.of("/proc", name)) }.getOrNull()
}
