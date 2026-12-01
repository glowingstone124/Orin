package org.qo

import com.google.gson.JsonParser
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

data class CasPrincipal(
	val uid: Long?,
	val username: String,
	val clientId: String,
)

sealed interface CasAuthResult {
	data class Allowed(val principal: CasPrincipal) : CasAuthResult
	data class Unauthorized(val code: String, val message: String) : CasAuthResult
	data class Forbidden(val code: String, val message: String) : CasAuthResult
	data class UpstreamError(val message: String) : CasAuthResult
}

data class QapiAccountProfile(
	val username: String?,
	val uid: Long?,
	val accountType: String?,
	val frozen: Boolean,
	val clientId: String?,
)

fun interface QapiAccountClient {
	fun fetchAccount(qapiBaseUrl: String, token: String): QapiAccountLookupResult
}

sealed interface QapiAccountLookupResult {
	data class Valid(val profile: QapiAccountProfile) : QapiAccountLookupResult
	data class InvalidToken(val message: String) : QapiAccountLookupResult
	data class Error(val message: String) : QapiAccountLookupResult
}

class DefaultQapiAccountClient(
	private val httpClient: HttpClient = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(5))
		.build(),
) : QapiAccountClient {
	override fun fetchAccount(qapiBaseUrl: String, token: String): QapiAccountLookupResult {
		val endpoint = "${qapiBaseUrl.trimEnd('/')}/qo/authorization/account"
		val request = HttpRequest.newBuilder(URI.create(endpoint))
			.timeout(Duration.ofSeconds(8))
			.header("Authorization", "Bearer $token")
			.GET()
			.build()

		val response = try {
			httpClient.send(request, HttpResponse.BodyHandlers.ofString())
		} catch (e: Exception) {
			return QapiAccountLookupResult.Error("Failed to contact QAPI3: ${e.message ?: e::class.simpleName}")
		}

		if (response.statusCode() == 401) {
			return QapiAccountLookupResult.InvalidToken("QuantumOriginal session is invalid or expired.")
		}
		if (response.statusCode() !in 200..299) {
			return QapiAccountLookupResult.Error("QAPI3 returned HTTP ${response.statusCode()}.")
		}

		val json = runCatching { JsonParser.parseString(response.body()).asJsonObject }.getOrNull()
			?: return QapiAccountLookupResult.Error("QAPI3 returned invalid account JSON.")

		val errorField = json.get("error")
		if (errorField != null && !errorField.isJsonNull) {
			val msg = json.get("message")?.takeIf { it.isJsonPrimitive }?.asString
				?: "QuantumOriginal session is invalid or expired."
			return QapiAccountLookupResult.InvalidToken(msg)
		}

		val username = json.get("username")?.takeIf { it.isJsonPrimitive }?.asString
		val uid = json.get("uid")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong
		val accountType = json.get("account_type")?.takeIf { it.isJsonPrimitive }?.asString
		val frozen = json.get("frozen")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
		val clientId = json.get("clientId")?.takeIf { it.isJsonPrimitive }?.asString

		return QapiAccountLookupResult.Valid(
			QapiAccountProfile(
				username = username,
				uid = uid,
				accountType = accountType,
				frozen = frozen,
				clientId = clientId,
			)
		)
	}
}

class CasAuthenticator(
	private val authConfig: Config.Auth,
	private val accountClient: QapiAccountClient = DefaultQapiAccountClient(),
	private val clockMillis: () -> Long = System::currentTimeMillis,
) {
	private val logger = KotlinLogging.logger("CasAuthenticator")
	private val allowedUids = authConfig.allowedUids.toSet()
	private val allowedUsernamesLower = authConfig.allowedUsernames
		.map { it.trim().lowercase() }
		.filter { it.isNotEmpty() }
		.toSet()
	private val cache = ConcurrentHashMap<String, CachedEntry>()

	private data class CachedEntry(
		val profile: QapiAccountProfile,
		val expiresAtMillis: Long,
	)

	fun authenticate(rawToken: String?): CasAuthResult {
		val token = rawToken?.trim().orEmpty()
		if (token.isEmpty()) {
			return CasAuthResult.Unauthorized("INSTANCE_AUTH", "Authentication token is missing.")
		}

		val now = clockMillis()
		val tokenHash = sha256Hex(token)
		val ttlMillis = authConfig.cacheTtlSeconds.coerceAtLeast(0L) * 1000L

		val cachedProfile = if (ttlMillis > 0L) {
			cache[tokenHash]?.takeIf { it.expiresAtMillis > now }?.profile
		} else {
			null
		}
		val profile = if (cachedProfile != null) {
			cachedProfile
		} else {
			cache.remove(tokenHash)
			when (val lookup = accountClient.fetchAccount(authConfig.qapiBaseUrl, token)) {
				is QapiAccountLookupResult.Valid -> {
					if (ttlMillis > 0L) {
						cacheProfile(tokenHash, lookup.profile, now + ttlMillis)
					}
					lookup.profile
				}
				is QapiAccountLookupResult.InvalidToken -> {
					return CasAuthResult.Unauthorized("INSTANCE_AUTH", lookup.message)
				}
				is QapiAccountLookupResult.Error -> {
					logger.warn { lookup.message }
					return CasAuthResult.UpstreamError(lookup.message)
				}
			}
		}

		return authorizeProfile(profile)
	}

	private fun authorizeProfile(profile: QapiAccountProfile): CasAuthResult {
		if (profile.frozen) {
			return CasAuthResult.Forbidden("ACCOUNT_FROZEN", "QuantumOriginal account is frozen.")
		}
		if (!profile.accountType.equals("qo", ignoreCase = true)) {
			return CasAuthResult.Forbidden(
				"USER_NOT_ALLOWED",
				"Only full QuantumOriginal accounts in the allowlist may access Orin.",
			)
		}
		val uidAllowed = profile.uid != null && profile.uid in allowedUids
		val nameAllowed = !profile.username.isNullOrBlank() &&
			profile.username.trim().lowercase() in allowedUsernamesLower

		if (!uidAllowed && !nameAllowed) {
			return CasAuthResult.Forbidden(
				"USER_NOT_ALLOWED",
				"Account ${profile.username ?: profile.uid ?: "unknown"} is not in the Orin allowlist.",
			)
		}

		val resolvedName = profile.username?.takeIf { it.isNotBlank() } ?: "uid:${profile.uid}"
		return CasAuthResult.Allowed(
			CasPrincipal(
				uid = profile.uid,
				username = resolvedName,
				clientId = profile.clientId?.takeIf { it.isNotBlank() } ?: "game",
			)
		)
	}

	private fun cacheProfile(tokenHash: String, profile: QapiAccountProfile, expiresAtMillis: Long) {
		if (cache.size >= MAX_CACHE_ENTRIES) {
			val now = clockMillis()
			cache.entries.removeIf { it.value.expiresAtMillis <= now }
			if (cache.size >= MAX_CACHE_ENTRIES) {
				cache.clear()
			}
		}
		cache[tokenHash] = CachedEntry(profile, expiresAtMillis)
	}

	private fun sha256Hex(value: String): String {
		val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(StandardCharsets.UTF_8))
		return digest.joinToString("") { "%02x".format(it) }
	}

	companion object {
		private const val MAX_CACHE_ENTRIES = 256
	}
}
