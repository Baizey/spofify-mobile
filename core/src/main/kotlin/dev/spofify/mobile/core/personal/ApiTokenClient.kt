package dev.spofify.mobile.core.personal

import dev.spofify.mobile.core.auth.AuthFailure
import dev.spofify.mobile.core.auth.OnlineGrant
import dev.spofify.mobile.core.auth.SessionRepository
import dev.spofify.mobile.core.http.FeatureResponse
import dev.spofify.mobile.core.http.isTransientReadStatus
import dev.spofify.mobile.core.json.StrictJsonObject
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

/** Creation offers known scopes; existing tokens still display scopes added by a newer server. */
enum class TokenPermission(val wire: String) { READ("read"), WRITE("write") }

fun validTokenName(name: String): Boolean {
    val trimmed = name.trim()
    return trimmed.codePointCount(0, trimmed.length) in 1..80 && trimmed.none(Char::isISOControl) &&
        trimmed.codePoints().noneMatch { it in 0xD800..0xDFFF }
}

private val tokenId = Regex("[a-zA-Z0-9._~-]+")
private fun validId(id: String) = id != "." && id != ".." && tokenId.matches(id)

@Serializable
data class ApiToken(
    val id: String, val name: String, val permissions: List<String>, val createdAt: Long,
    val expiresAt: Long?, val lastUsedAt: Long?,
) {
    init {
        require(validId(id) && name == name.trim() && validTokenName(name))
        require(permissions.isNotEmpty() && permissions.all { it.isNotBlank() && it.none(Char::isISOControl) })
        require(permissions.distinct().size == permissions.size)
        // Bound to dates the app can format, even after applying the local offset.
        listOfNotNull(createdAt, expiresAt, lastUsedAt).forEach { require(it in 0..253402300799L) }
    }
}

@Serializable
class IssuedToken(val token: ApiToken, val secret: String) {
    init { require(secret.isNotBlank() && secret.none(Char::isISOControl)) }
    override fun toString() = "IssuedToken(redacted)"
}

class TokenLimitReached : IOException("API token limit reached")

@Serializable private class TokenList(val tokens: List<ApiToken>)
@Serializable private class CreateToken(val name: String, val permissions: List<String>, val expiresAt: Long?)
private val path = listOf("api", "me", "tokens")
private val wire = Json { ignoreUnknownKeys = true }

private inline fun <reified T> FeatureResponse.decode(): T = try {
    wire.decodeFromJsonElement<T>(StrictJsonObject.parse(bytes, 2 * 1024 * 1024, maxDepth = 8))
} catch (_: Exception) {
    // Serialization errors can quote the response, including the one-time credential.
    throw AuthFailure(AuthFailure.Kind.INVALID_RESPONSE)
} finally {
    bytes.fill(0)
}

/** A single validated session generation owns calls, delayed reads and response parsing. */
class ApiTokenClient(private val sessions: SessionRepository, private val grant: OnlineGrant) {
    private val reads = PersonalReadRecovery()

    suspend fun list(): List<ApiToken> = sessions.withOnlineGrant(grant) {
        withContext(Dispatchers.Default) {
            val response = reads.read(grant) {
                val result = sessions.get(grant.identity, path, requiredGrant = grant)
                if (result.status != 200) throw AuthFailure(AuthFailure.Kind.UNAVAILABLE,
                    isTransientReadStatus(result.status) || result.status == 429, result.retryAfterMs ?: 0L)
                result
            }
            val tokens = response.decode<TokenList>().tokens
            require(tokens.distinctBy { it.id }.size == tokens.size)
            tokens
        }
    }

    suspend fun create(name: String, permissions: Set<TokenPermission>, expiresAt: Long?): IssuedToken =
        sessions.withOnlineGrant(grant) {
            require(validTokenName(name) && permissions.isNotEmpty())
            require(expiresAt == null || expiresAt > Instant.now().epochSecond)
            val request = CreateToken(name.trim(), TokenPermission.entries.filter { it in permissions }.map { it.wire }, expiresAt)
            val result = sessions.postJson(grant.identity, path, wire.encodeToString(request), requiredGrant = grant)
            if (result.status == 409) throw TokenLimitReached()
            require(result.status == 201)
            val issued = result.decode<IssuedToken>()
            // Never hand out credentials for a different grant, including a longer lifetime.
            if (issued.token.name != request.name || issued.token.expiresAt != request.expiresAt ||
                issued.token.permissions.toSet() != request.permissions.toSet()) {
                throw AuthFailure(AuthFailure.Kind.INVALID_RESPONSE)
            }
            issued
        }

    suspend fun revoke(id: String) = sessions.withOnlineGrant(grant) {
        require(validId(id))
        val result = sessions.mutate(grant.identity, path + id, "DELETE", "", requiredGrant = grant)
        require(result.status == 204)
    }
}
