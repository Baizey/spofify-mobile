package dev.spofify.mobile.core.http

import dev.spofify.mobile.core.auth.FeatureAuthority
import dev.spofify.mobile.core.playback.PlaybackConnection

/** Internal, session-owned transport. Credentials never become feature or UI state. */
internal interface FeatureTransport {
    /** After authority retirement and Call.cancel(), finish transferred bodies off the authority monitor. */
    fun closeRetiredStreams() {}

    suspend fun get(
        segments: List<String>,
        query: List<Pair<String, String>>,
        cookie: String,
        artwork: Boolean,
        // Opt-in bounded JSON 503 diagnostics; never enables automatic status replay.
        preserveUnavailableBody: Boolean = false,
        onHeaders: (status: Int, renewedCookie: String?) -> Unit,
    ): FeatureResponse

    suspend fun socket(
        cookie: String,
        hello: String,
        authority: FeatureAuthority,
        onHeaders: (status: Int, renewedCookie: String?) -> Unit,
    ): PlaybackConnection

    suspend fun audio(
        trackId: String,
        position: Long,
        length: Long?,
        cookie: String,
        authority: FeatureAuthority,
        onHeaders: (status: Int, renewedCookie: String?) -> Unit,
    ): AudioStream

    suspend fun versionedAudio(
        media: dev.spofify.mobile.core.offline.OfflineMediaDescriptor, cookie: String,
        authority: FeatureAuthority, onHeaders: (Int, String?) -> Unit,
    ): AudioStream = throw UnsupportedOperationException()

    suspend fun post(
        segments: List<String>, body: String, cookie: String, csrfToken: String,
        onHeaders: (status: Int, renewedCookie: String?) -> Unit,
    ): FeatureResponse = mutate(segments, "POST", body, cookie, csrfToken, onHeaders)

    suspend fun mutate(
        segments: List<String>, method: String, body: String, cookie: String, csrfToken: String,
        onHeaders: (status: Int, renewedCookie: String?) -> Unit,
    ): FeatureResponse
}

internal class FeatureResponse(val status: Int, val bytes: ByteArray, val mediaType: String?, val retryAfterMs: Long? = null) {
    val retryAfter: Boolean get() = retryAfterMs != null
}

/** Only known temporary HTTP failures are candidates; never race a server's Retry-After. */
internal fun isTransientReadStatus(status: Int, retryAfter: Boolean = false): Boolean =
    !retryAfter && status in setOf(408, 502, 503, 504)
