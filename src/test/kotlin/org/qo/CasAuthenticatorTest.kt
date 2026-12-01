package org.qo

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class CasAuthenticatorTest {
	@Test
	fun `allows unfrozen qo account in uid allowlist and caches lookup`() {
		var currentTime = 1_000L
		var calls = 0
		val authenticator = CasAuthenticator(
			authConfig = Config.Auth(
				casEnabled = true,
				allowedUids = listOf(1294915648L),
				cacheTtlSeconds = 60,
			),
			accountClient = QapiAccountClient { _, token ->
				calls++
				assertEquals("qo-valid-token", token)
				QapiAccountLookupResult.Valid(
					QapiAccountProfile(
						username = "Glowingstone",
						uid = 1294915648L,
						accountType = "qo",
						frozen = false,
						clientId = "orin",
					)
				)
			},
			clockMillis = { currentTime },
		)

		val first = authenticator.authenticate("qo-valid-token")
		assertIs<CasAuthResult.Allowed>(first)
		assertEquals(1294915648L, first.principal.uid)
		assertEquals("Glowingstone", first.principal.username)
		assertEquals("orin", first.principal.clientId)
		assertEquals(1, calls)

		// Within TTL, cached lookup is reused.
		currentTime += 30_000L
		val second = authenticator.authenticate("qo-valid-token")
		assertIs<CasAuthResult.Allowed>(second)
		assertEquals(1, calls)

		// Past TTL, upstream is queried again.
		currentTime += 40_000L
		val third = authenticator.authenticate("qo-valid-token")
		assertIs<CasAuthResult.Allowed>(third)
		assertEquals(2, calls)
	}

	@Test
	fun `rejects non-allowlisted, ta, guest, and frozen accounts`() {
		val cases = listOf(
			QapiAccountProfile("Stranger", 999999L, "qo", false, "orin") to "USER_NOT_ALLOWED",
			QapiAccountProfile("TaPlayer", 1294915648L, "ta", false, "orin") to "USER_NOT_ALLOWED",
			QapiAccountProfile("QQ 1294915648", 1294915648L, "guest", false, "orin") to "USER_NOT_ALLOWED",
			QapiAccountProfile("Glowingstone", 1294915648L, "qo", true, "orin") to "ACCOUNT_FROZEN",
		)

		for ((profile, expectedCode) in cases) {
			val authenticator = CasAuthenticator(
				authConfig = Config.Auth(
					casEnabled = true,
					allowedUids = listOf(1294915648L),
					allowedUsernames = listOf("Glowingstone"),
				),
				accountClient = QapiAccountClient { _, _ -> QapiAccountLookupResult.Valid(profile) },
			)
			val result = authenticator.authenticate("some-token")
			val forbidden = assertIs<CasAuthResult.Forbidden>(result)
			assertEquals(expectedCode, forbidden.code)
		}
	}

	@Test
	fun `distinguishes invalid token from upstream failure`() {
		val invalidAuth = CasAuthenticator(
			authConfig = Config.Auth(casEnabled = true, allowedUids = listOf(1294915648L)),
			accountClient = QapiAccountClient { _, _ -> QapiAccountLookupResult.InvalidToken("Expired") },
		)
		assertIs<CasAuthResult.Unauthorized>(invalidAuth.authenticate("bad-token"))

		val upstreamDown = CasAuthenticator(
			authConfig = Config.Auth(casEnabled = true, allowedUids = listOf(1294915648L)),
			accountClient = QapiAccountClient { _, _ -> QapiAccountLookupResult.Error("Connection timed out") },
		)
		assertIs<CasAuthResult.UpstreamError>(upstreamDown.authenticate("good-token"))
	}
}
