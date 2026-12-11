package org.qo.cluster

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NodeSystemSamplerTest {
	@Test
	fun `Linux totals exclude guest CPU ticks already counted in user time`() {
		assertEquals(CpuTicks(150, 105), linuxCpuTicks("cpu 20 2 10 100 5 3 4 6 12 1\ncpu0 1 2 3 4"))
		assertNull(linuxCpuTicks("cpu 20 oops 3 4"))
	}

	@Test
	fun `Linux memory uses available memory rather than free memory`() {
		assertEquals(2_048_000L to 1_536_000L, linuxMemory("MemTotal: 2000 kB\nMemFree: 10 kB\nMemAvailable: 500 kB"))
		assertEquals(2_048_000L to null, linuxMemory("MemTotal: 2000 kB\nMemFree: 10 kB"))
	}

	@Test
	fun `Linux receive and transmit totals exclude loopback`() {
		val stat = """
			Inter-| Receive | Transmit
			    lo: 1000 0 0 0 0 0 0 0 2000 0 0 0 0 0 0 0
			  eth0:   20 0 0 0 0 0 0 0   34 0 0 0 0 0 0 0
			 wlan0:   14 0 0 0 0 0 0 0   21 0 0 0 0 0 0 0
		""".trimIndent()
		assertEquals(NetworkBytes(34, 55), linuxNetwork(stat))
		assertNull(linuxNetwork("eth0: 1 2"))
	}
}
