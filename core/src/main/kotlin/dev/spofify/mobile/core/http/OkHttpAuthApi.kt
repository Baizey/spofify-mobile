package dev.spofify.mobile.core.http

import dev.spofify.mobile.core.auth.*
import dev.spofify.mobile.core.origin.ServerOrigin
import dev.spofify.mobile.core.auth.FeatureAuthority
import dev.spofify.mobile.core.playback.PlaybackConnection
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import okio.GzipSource
import okio.buffer

/** Shares the connection pool without exposing OkHttp types across the app composition boundary. */
class OkHttpAuthApiFactory : AuthApiFactory {
    private val client = OkHttpAuthApi.defaultClient()
    override fun create(origin: ServerOrigin): AuthApi = OkHttpAuthApi(origin, client)
}

/** No global cookie jar, redirects, retry, HTTP logging or private-response disk cache. */
internal class OkHttpAuthApi(
    override val origin: ServerOrigin,
    private val client: OkHttpClient = defaultClient(),
    versionedAudioTimeouts: VersionedAudioTimeouts = VersionedAudioTimeouts(),
) : AuthApi, FeatureTransport {
    private val json = Json { ignoreUnknownKeys = true }
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    private val cookieName = cookieName(origin)

    init {
        require(!client.followRedirects && !client.followSslRedirects && !client.retryOnConnectionFailure)
        require(client.cache == null && client.cookieJar === CookieJar.NO_COOKIES)
        require(client.interceptors.isEmpty() && client.networkInterceptors.isEmpty())
        require(client.authenticator === Authenticator.NONE && client.proxyAuthenticator === Authenticator.NONE)
    }

    // Intercept status follow-ups even when OkHttp's connection recovery is disabled.
    private val sessionClient = client.newBuilder().addNetworkInterceptor { chain ->
        val response = chain.proceed(chain.request())
        if (response.code in NO_FOLLOW_UP) throw response.use { failure(it) }
        response
    }.build()

    // Ordinary GET connection recovery is safe; HTTP status responses are never replayed.
    private enum class UnavailableBodyPolicy { DISCARD, BOUNDED_JSON }
    // Only the raw exchange reports failures here. Transparent gzip decoding can
    // throw IOException (even EOFException) after a perfectly complete response.
    private class OfflineRead : EventListener() {
        private var multiplexed = false
        var wireFailure: IOException? = null
            private set

        override fun connectionAcquired(call: Call, connection: Connection) {
            multiplexed = connection.protocol() in setOf(Protocol.HTTP_2, Protocol.H2_PRIOR_KNOWLEDGE)
        }
        override fun requestFailed(call: Call, ioe: IOException) { wireFailure = ioe }
        override fun responseFailed(call: Call, ioe: IOException) { wireFailure = ioe }
        fun streamFailed(error: IOException) = multiplexed && wireFailure === error
    }
    internal class ReadStatus(val response: FeatureResponse) : ProtocolException("Read status received")
    private val readClient = client.newBuilder()
        .retryOnConnectionFailure(true)
        .eventListenerFactory { call -> call.request().tag(OfflineRead::class.java) ?: client.eventListenerFactory.create(call) }
        .addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            if (response.code in NO_FOLLOW_UP) {
                // Throw before OkHttp's status follow-up logic. Only opted-in JSON reads and
                // versioned audio without a cooldown need the bounded 503 error envelope.
                val request = chain.request()
                val boundedJson = request.header("Accept") == "application/json" &&
                    request.tag(UnavailableBodyPolicy::class.java) == UnavailableBodyPolicy.BOUNDED_JSON
                val versionedAudio = request.tag(OriginMediaTransport.VersionedAudioRead::class.java) != null
                val rejected = response.use {
                    val retryAfterMs = it.headers.retryAfterMs()
                    val readVersionedError = it.code == 503 && versionedAudio && retryAfterMs == null
                    if (readVersionedError || it.code == 503 && boundedJson) {
                        if (readVersionedError) {
                            // An absolute deadline caps trickle reads as well as a completely silent body.
                            it.body.source().timeout().deadline(versionedAudioTimeouts.errorBodyMs.toLong(), TimeUnit.MILLISECONDS)
                        }
                        featureErrorResponse(it, artwork = false)
                    } else FeatureResponse(it.code, byteArrayOf(), null, retryAfterMs)
                }
                throw ReadStatus(rejected)
            }
            response
        }.build()

    private val media = OriginMediaTransport(origin, readClient, ::cookieHeader, ::renewedCookie, versionedAudioTimeouts)

    override suspend fun socket(
        cookie: String, hello: String, authority: FeatureAuthority, onHeaders: (Int, String?) -> Unit,
    ): PlaybackConnection = media.socket(cookie, hello, authority, onHeaders)

    override suspend fun audio(
        trackId: String, position: Long, length: Long?, cookie: String,
        authority: FeatureAuthority, onHeaders: (Int, String?) -> Unit,
    ): AudioStream = media.audio(trackId, position, length, cookie, authority, onHeaders)

    override suspend fun versionedAudio(
        media: dev.spofify.mobile.core.offline.OfflineMediaDescriptor, cookie: String,
        authority: FeatureAuthority, onHeaders: (Int, String?) -> Unit,
    ) = this.media.audio(media.trackId, 0, null, cookie, authority, onHeaders, media)

    override suspend fun get(
        segments: List<String>,
        query: List<Pair<String, String>>,
        cookie: String,
        artwork: Boolean,
        preserveUnavailableBody: Boolean,
        onHeaders: (Int, String?) -> Unit,
    ): FeatureResponse {
        val policy = if (preserveUnavailableBody) UnavailableBodyPolicy.BOUNDED_JSON else UnavailableBodyPolicy.DISCARD
        val offline = segments.take(4) == listOf("api", "me", "offline", "v1")
        val request = featureRequest(segments, query, cookie, artwork)
            .tag(OfflineRead::class.java, if (offline) OfflineRead() else null)
            .tag(UnavailableBodyPolicy::class.java, policy).get().build()
        val bundle = offline && segments.size == 7 && segments[4] == "tracks" && segments.last() == "bundle"
        return try {
            execute(request, readClient) { featureResponse(it, artwork, onHeaders, bundle) }
        } catch (status: ReadStatus) {
            onHeaders(status.response.status, null)
            status.response
        }
    }

    override suspend fun mutate(
        segments: List<String>, method: String, body: String, cookie: String, csrfToken: String,
        onHeaders: (Int, String?) -> Unit,
    ): FeatureResponse {
        require(segments.take(2) == listOf("api", "me"))
        require(method in setOf("POST", "PATCH", "PUT", "DELETE"))
        require(body.toByteArray().size <= 65536)
        val request = featureRequest(segments, emptyList(), cookie, false)
            .header("X-CSRF-Token", csrfToken)
            .method(method, OneShotBody(body.toRequestBody(JSON))).build()
        return execute(request) { featureResponse(it, false, onHeaders) }
    }

    private fun featureRequest(
        segments: List<String>, query: List<Pair<String, String>>, cookie: String, artwork: Boolean,
    ): Request.Builder {
        val url = origin.url.newBuilder().apply {
            segments.forEach { segment ->
                require(segment.isNotEmpty() && segment != "." && segment != ".." && segment.none(Char::isISOControl))
                addPathSegment(segment)
            }
            query.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        check(origin.contains(url))
        return Request.Builder().url(url).header("Origin", origin.value)
            .header("Cookie", cookieHeader(cookie))
            .header("Accept", if (artwork) "image/jpeg, image/png" else "application/json")
            .header("Cache-Control", "no-store")
    }

    private fun featureResponse(
        response: Response, artwork: Boolean, onHeaders: (Int, String?) -> Unit, bundle: Boolean = false,
    ): FeatureResponse {
        onHeaders(response.code, renewedCookie(response))
        if (response.code == 204) return FeatureResponse(response.code, byteArrayOf(), null)
        val body = response.body
        val mime = body.contentType()
        if (!response.isSuccessful) return featureErrorResponse(response, artwork)
        val validType = if (artwork) mime?.type == "image" && mime.subtype in setOf("jpeg", "png")
            else mime?.type == "application" && mime.subtype == "json"
        val bound = when {
            bundle -> dev.spofify.mobile.core.offline.OFFLINE_BUNDLE_BYTES.toLong()
            artwork -> 8L * 1024 * 1024
            else -> 2L * 1024 * 1024
        }
        val source = body.source()
        // A bad successful bundle is unusable, but it does not invalidate legacy media admission.
        if (bundle && (!validType || body.contentLength() > bound)) return FeatureResponse(response.code, byteArrayOf(), mime?.toString())
        require(validType)
        val oversized = source.request(bound + 1)
        if (bundle && oversized) return FeatureResponse(response.code, byteArrayOf(), mime?.toString())
        require(!oversized)
        return FeatureResponse(response.code, source.readByteArray(), mime.toString())
    }

    private fun featureErrorResponse(response: Response, artwork: Boolean): FeatureResponse {
        // Keep one bound for semantic read/mutation errors; never retain arbitrary HTML.
        val body = response.body
        val mime = body.contentType()
        val bound = 8L * 1024
        val retryAfterMs = response.headers.retryAfterMs()
        fun statusOnly() = FeatureResponse(response.code, byteArrayOf(), null, retryAfterMs)
        if (artwork || mime?.type != "application" || mime.subtype != "json" || body.contentLength() > bound)
            return statusOnly()
        // A broken error body must not turn a permanent or throttled status into a transport retry.
        return try {
            // For intercepted 503s, OkHttp hasn't run its transparent gzip decoder yet.
            val encoding = response.header("Content-Encoding")
            val source = when {
                encoding.equals("gzip", ignoreCase = true) -> {
                    // Bound compressed input too, including chunked bodies and long gzip headers.
                    val raw = body.source()
                    if (raw.request(bound + 1) || raw.buffer.size > bound) return statusOnly()
                    GzipSource(raw.buffer).buffer()
                }
                encoding == null || encoding.equals("identity", ignoreCase = true) -> body.source()
                else -> return statusOnly()
            }
            source.use {
                it.request(bound + 1)
                if (it.buffer.size > bound) statusOnly()
                else FeatureResponse(response.code, it.readByteArray(), mime.toString(), retryAfterMs)
            }
        } catch (_: IOException) {
            statusOnly()
        }
    }

    @Serializable
    private class LoginBody(val username: String, val password: String)

    override suspend fun login(username: String, password: String): AuthReply {
        val body = json.encodeToString(LoginBody(username, password)).toRequestBody(JSON)
        val request = request("/api/auth/login").header("X-Spofify-Login", "1")
            .header("X-Spofify-Session-Mode", "rolling-v1").post(OneShotBody(body)).build()
        return exchange(request, requireCookie = true)
    }

    override suspend fun session(cookie: String): AuthReply =
        exchange(request("/api/auth/session").header("Cookie", cookieHeader(cookie)).get().build(), transport = sessionClient)

    override suspend fun logout(cookie: String, csrfToken: String) {
        val request = request("/api/auth/logout").header("Cookie", cookieHeader(cookie))
            .header("X-CSRF-Token", csrfToken).post(OneShotBody("".toRequestBody(JSON))).build()
        execute(request) { response ->
            if (response.code != 204) throw failure(response)
            // Logout never publishes Set-Cookie or rolling renewal.
        }
    }

    override fun validateCookie(cookie: String) { parseCookie(cookie) }

    override fun closeRetiredStreams() = media.closeRetiredStreams()

    override fun cancel() {
        media.cancel()
        calls.forEach(Call::cancel)
    }

    private fun renewedCookie(response: Response): String? =
        if (response.isSuccessful) response.headers.values("Set-Cookie")
            .filter { it.substringBefore(';').substringBefore('=').trim() == cookieName }
            .also { require(it.size <= 1) }.singleOrNull()
            ?.let { parseCookie(it, requireAbsoluteExpiry = true).toString() } else null

    private fun request(path: String): Request.Builder {
        val url = origin.url.newBuilder().encodedPath(path).build()
        check(origin.contains(url))
        return Request.Builder().url(url).header("Origin", origin.value)
            .header("Accept", "application/json").header("Cache-Control", "no-store")
    }

    private suspend fun exchange(request: Request, requireCookie: Boolean = false, transport: OkHttpClient = client): AuthReply =
        execute(request, transport) { response ->
            if (response.code != 200) throw failure(response)
            try {
                // Parse the server's absolute cookie attributes at headers, before body I/O.
                val modes = response.headers.values("X-Spofify-Session-Mode")
                require(modes.isEmpty() || modes == listOf("rolling-v1"))
                val cookies = response.headers.values("Set-Cookie").filter { raw ->
                    raw.substringBefore(';').substringBefore('=').trim() == cookieName
                }
                require(cookies.size <= 1)
                val cookie = cookies.singleOrNull()?.let { parseCookie(it, requireAbsoluteExpiry = true).toString() }
                require(!requireCookie || cookie != null)
                val body = response.body ?: throw AuthFailure(AuthFailure.Kind.INVALID_RESPONSE)
                val source = body.source()
                source.request(MAX_BODY + 1)
                if (source.buffer.size > MAX_BODY) throw AuthFailure(AuthFailure.Kind.INVALID_RESPONSE)
                val bytes = source.readByteArray()
                require(body.contentType()?.subtype == "json")
                val summary = json.decodeFromString<SessionSummary>(bytes.decodeToString(throwOnInvalidSequence = true)).validated()
                require(summary.sessionMode == null || modes == listOf(summary.sessionMode))
                AuthReply(summary, cookie, modes.singleOrNull())
            } catch (error: SerializationException) {
                throw AuthFailure(AuthFailure.Kind.INVALID_RESPONSE)
            } catch (error: IllegalArgumentException) {
                throw AuthFailure(AuthFailure.Kind.INVALID_RESPONSE)
            }
        }

    private fun parseCookie(raw: String, requireAbsoluteExpiry: Boolean = false): Cookie =
        parseSessionCookie(origin, raw, requireAbsoluteExpiry)

    private fun cookieHeader(raw: String): String = parseCookie(raw).let { "${it.name}=${it.value}" }

    /** Keep the continuation and Call owned until body consumption AND close finish. */
    private suspend fun <T> execute(
        request: Request,
        transport: OkHttpClient = client,
        consume: (Response) -> T,
    ): T {
        check(origin.contains(request.url))
        val offline = request.tag(OfflineRead::class.java)
        val recoverRoute = transport === sessionClient || offline != null
        val call = transport.newCall(request)
        calls.add(call)
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            val callback = object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    calls.remove(call)
                    if (continuation.isActive) continuation.resumeWithException(
                        if (e is ReadStatus || e is AuthFailure) e
                        else transportFailure(e, call.isCanceled(), recoverRoute, streamFailed = offline?.streamFailed(e) == true),
                    )
                }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        if (!continuation.isActive) {
                            // Cancel before close: do not drain a retired slow response body.
                            call.cancel()
                            response.close()
                            return
                        }
                        val result = response.use(consume)
                        // Only a fully consumed, already closed value crosses the suspension.
                        continuation.resumeWith(Result.success(result))
                    } catch (error: Exception) {
                        if (continuation.isActive) continuation.resumeWithException(when {
                            error !is IOException || error is AuthFailure -> error
                            offline != null && response.isSuccessful && offline.wireFailure !== error && error !is InterruptedIOException ->
                                AuthFailure(AuthFailure.Kind.INVALID_RESPONSE)
                            else -> transportFailure(error, call.isCanceled(), recoverRoute,
                                readingBody = response.isSuccessful && (offline != null || response.body.contentLength() >= 0),
                                streamFailed = response.isSuccessful && offline?.streamFailed(error) == true)
                        })
                    } finally {
                        calls.remove(call)
                    }
                }
            }
            try { call.enqueue(callback) } catch (error: Exception) {
                call.cancel()
                calls.remove(call)
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }
    }

    private fun failure(response: Response): AuthFailure {
        if (response.code == 401) return AuthFailure(AuthFailure.Kind.UNAUTHORIZED)
        val cooldown = response.headers.retryAfterMs()
        val retryable = if (response.request.method == "GET")
            cooldown != Long.MAX_VALUE && (response.code == 429 || isTransientReadStatus(response.code))
        else isTransientReadStatus(response.code, cooldown != null)
        return AuthFailure(AuthFailure.Kind.UNAVAILABLE, retryable, cooldown ?: 0L)
    }

    private fun transportFailure(
        error: IOException, cancelled: Boolean, recoverRoute: Boolean, readingBody: Boolean = false, streamFailed: Boolean = false,
    ) = AuthFailure(
        AuthFailure.Kind.UNAVAILABLE,
        // A whole-call timeout cancels its own Call. Session probes and offline GETs
        // can recover route loss and call timeouts, but never a rejected TLS peer.
        transient = recoverRoute && error is InterruptedIOException || !cancelled && when (error) {
            is SSLException -> false
            is UnknownHostException, is SocketException -> recoverRoute || error.cause is EOFException
            is SocketTimeoutException, is EOFException -> true
            is ProtocolException -> readingBody && error.message == "unexpected end of stream"
            else -> streamFailed || error.cause is EOFException // Peer reset or wrapped HTTP/1 header EOF.
        },
    )

    /** OkHttp otherwise may follow up some 408/503/421 responses despite retry=false. */
    private class OneShotBody(private val delegate: RequestBody) : RequestBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) = delegate.writeTo(sink)
    }

    companion object {
        private const val MAX_BODY = 64L * 1024
        private val NO_FOLLOW_UP = setOf(408, 421, 503)
        private val JSON = "application/json; charset=utf-8".toMediaType()
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .cookieJar(CookieJar.NO_COOKIES).cache(null)
            .connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS).build()
    }
}
