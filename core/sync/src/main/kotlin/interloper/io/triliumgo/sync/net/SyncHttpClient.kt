package interloper.io.triliumgo.sync.net

import interloper.io.triliumgo.sync.EntityIds
import interloper.io.triliumgo.sync.SyncConstants
import interloper.io.triliumgo.sync.auth.SyncAuth
import interloper.io.triliumgo.sync.protocol.ChangedResponse
import interloper.io.triliumgo.sync.protocol.CheckResponse
import interloper.io.triliumgo.sync.protocol.EntityChangeRecord
import interloper.io.triliumgo.sync.protocol.LoginRequest
import interloper.io.triliumgo.sync.protocol.LoginResponse
import interloper.io.triliumgo.sync.protocol.SetupStatus
import interloper.io.triliumgo.sync.protocol.SyncJson
import interloper.io.triliumgo.sync.protocol.SyncSeed
import interloper.io.triliumgo.sync.protocol.SyncStats
import interloper.io.triliumgo.sync.protocol.UpdateRequest
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.time.Clock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * HTTP client for Trilium's sync endpoints. One instance per server; it keeps the login session
 * cookie in memory. See docs/sync-protocol.md.
 *
 * @param baseUrl the server root, e.g. `https://notes.example.org/`
 * @param httpClient shared OkHttp client (TLS, proxies, timeouts); this class adds its own cookie jar
 */
public class SyncHttpClient(
    baseUrl: HttpUrl,
    httpClient: OkHttpClient = OkHttpClient(),
    private val clock: Clock = Clock.systemUTC(),
    private val pageSize: Int = SyncConstants.PAGE_SIZE,
) {
    private val root: HttpUrl = baseUrl.newBuilder().encodedPath(baseUrl.encodedPath.trimEnd('/') + "/").build()
    private val cookies = SessionCookieJar()
    private val client: OkHttpClient = httpClient.newBuilder().cookieJar(cookies).build()

    /** `GET /api/setup/status`, no login needed: tells us the server's sync version. */
    public suspend fun setupStatus(): SetupStatus = getJson("api/setup/status")

    /**
     * `GET /api/setup/sync-seed`: exchanges the password (and two-factor code) for the document
     * secret. Call once when adding the server; keep the secret, not the password.
     */
    public suspend fun fetchSyncSeed(password: String, totpCode: String? = null): SyncSeed {
        val request = Request.Builder()
            .url(url("api/setup/sync-seed"))
            .header("trilium-cred", SyncAuth.credentialHeader(password))
            .apply { if (!totpCode.isNullOrBlank()) header("trilium-totp", totpCode) }
            .get()
            .build()
        return execute(request) { SyncJson.decodeFromString(it) }
    }

    /**
     * `POST /api/login/sync`. Starts a new session; [syncVersion] must equal the server's.
     * Throws [SyncException] with a [SyncException.Reason] on the known failures.
     */
    public suspend fun login(documentSecret: String, syncVersion: Int): LoginResponse {
        cookies.clear()
        val timestamp = SyncAuth.utcTimestamp(clock)
        val body = LoginRequest(timestamp, syncVersion, SyncAuth.loginHash(documentSecret, timestamp))
        return postJson("api/login/sync", SyncJson.encodeToString(LoginRequest.serializer(), body))
    }

    /** `GET /api/sync/changed`: the next page of changes after [lastEntityChangeId]. */
    public suspend fun changed(
        instanceId: String,
        lastEntityChangeId: Long,
        maxBlobContentSize: Long? = null,
        logMarkerId: String = EntityIds.random(10),
    ): ChangedResponse {
        val url = url("api/sync/changed").newBuilder()
            .addQueryParameter("instanceId", instanceId)
            .addQueryParameter("lastEntityChangeId", lastEntityChangeId.toString())
            .addQueryParameter("logMarkerId", logMarkerId)
            .apply { if (maxBlobContentSize != null) addQueryParameter("maxBlobContentSize", maxBlobContentSize.toString()) }
            .build()
        return execute(Request.Builder().url(url).get().build()) { SyncJson.decodeFromString(it) }
    }

    /**
     * `PUT /api/sync/update`: sends local changes. Bodies over the page size go as several
     * text/plain pages that the server joins back together.
     */
    public suspend fun update(records: List<EntityChangeRecord>, instanceId: String, logMarkerId: String = EntityIds.random(10)) {
        val body = SyncJson.encodeToString(UpdateRequest.serializer(), UpdateRequest(records, instanceId))
        val pages = splitIntoPages(body, pageSize)
        val requestId = EntityIds.random(10)
        val url = url("api/sync/update").newBuilder().addQueryParameter("logMarkerId", logMarkerId).build()
        pages.forEachIndexed { index, page ->
            val mediaType = if (pages.size == 1) JSON else TEXT
            val request = Request.Builder()
                .url(url)
                .header("pageCount", pages.size.toString())
                .header("pageIndex", index.toString())
                .header("requestId", requestId)
                .put(page.toRequestBody(mediaType))
                .build()
            execute(request) { }
        }
    }

    /** `POST /api/sync/finished`: marks the end of a round. */
    public suspend fun finished() {
        execute(Request.Builder().url(url("api/sync/finished")).post(EMPTY_BODY).build()) { }
    }

    /** `GET /api/sync/check`: the server's sector hashes for the integrity check. */
    public suspend fun check(): CheckResponse = getJson("api/sync/check")

    /** `POST /api/sync/check-entity-changes`: asks the server to repair its entity changes first. */
    public suspend fun checkEntityChanges() {
        execute(Request.Builder().url(url("api/sync/check-entity-changes")).post(EMPTY_BODY).build()) { }
    }

    /** `POST /api/sync/queue-sector/{entityName}/{sector}`: asks the server to send a sector again. */
    public suspend fun queueSector(entityName: String, sector: String) {
        val url = url("api/sync/queue-sector").newBuilder().addPathSegment(entityName).addPathSegment(sector).build()
        execute(Request.Builder().url(url).post(EMPTY_BODY).build()) { }
    }

    /** `GET /api/sync/stats`, no login needed. */
    public suspend fun stats(): SyncStats = getJson("api/sync/stats")

    /** Forgets the session cookie. */
    public fun clearSession() {
        cookies.clear()
    }

    private fun url(path: String): HttpUrl = root.resolve(path) ?: throw IllegalArgumentException("Bad path $path")

    private suspend inline fun <reified T> getJson(path: String): T =
        execute(Request.Builder().url(url(path)).get().build()) { SyncJson.decodeFromString<T>(it) }

    private suspend inline fun <reified T> postJson(path: String, json: String): T =
        execute(Request.Builder().url(url(path)).post(json.toRequestBody(JSON)).build()) { SyncJson.decodeFromString<T>(it) }

    private suspend fun <T> execute(request: Request, parse: (String) -> T): T {
        val response = client.newCall(request).await()
        response.use {
            val text = it.body.string()
            if (!it.isSuccessful) throw SyncException.fromResponse(it.code, text, request.url.encodedPath)
            return parse(text)
        }
    }

    internal companion object {
        val JSON = "application/json; charset=utf-8".toMediaType()
        val TEXT = "text/plain; charset=utf-8".toMediaType()
        val EMPTY_BODY = ByteArray(0).toRequestBody(null)

        /**
         * Splits [body] into pages of at most [pageSize] UTF-16 chars, never between the two halves of
         * a surrogate pair (a lone half can't be encoded as UTF-8, so that page would be corrupted).
         */
        fun splitIntoPages(body: String, pageSize: Int): List<String> {
            require(pageSize >= 2) { "pageSize must be at least 2" }
            if (body.length <= pageSize) return listOf(body)
            val pages = ArrayList<String>(body.length / pageSize + 1)
            var start = 0
            while (start < body.length) {
                var end = minOf(start + pageSize, body.length)
                if (end < body.length && Character.isHighSurrogate(body[end - 1])) end -= 1
                pages += body.substring(start, end)
                start = end
            }
            return pages
        }
    }
}

/** A failed sync request, with the server's message and a classified [reason]. */
public class SyncException(
    public val statusCode: Int,
    public val reason: Reason,
    message: String,
) : IOException(message) {
    public enum class Reason {
        WRONG_PASSWORD,
        TOTP_REQUIRED,
        WRONG_TOTP,
        CLOCK_SKEW,
        SYNC_VERSION_MISMATCH,

        /** The secret belongs to another Trilium document (server was reset or replaced). */
        WRONG_DOCUMENT,
        SERVER_NOT_SET_UP,

        /** Session missing or expired: log in again. */
        NOT_LOGGED_IN,
        OTHER,
    }

    internal companion object {
        fun fromResponse(code: Int, body: String, path: String): SyncException {
            val message = runCatching { SyncJson.parseToJsonElement(body).jsonObject["message"]?.jsonPrimitive?.content }
                .getOrNull() ?: body.take(500)
            val reason = when {
                message.contains("Incorrect password", ignoreCase = true) -> Reason.WRONG_PASSWORD
                message.contains("TOTP token is required", ignoreCase = true) -> Reason.TOTP_REQUIRED
                message.contains("Incorrect TOTP", ignoreCase = true) -> Reason.WRONG_TOTP
                message.contains("time is out of sync", ignoreCase = true) -> Reason.CLOCK_SKEW
                message.contains("Non-matching sync versions", ignoreCase = true) -> Reason.SYNC_VERSION_MISMATCH
                message.contains("credentials are incorrect", ignoreCase = true) -> Reason.WRONG_DOCUMENT
                message.contains("not initialized", ignoreCase = true) ||
                    message.contains("Password has not been set", ignoreCase = true) -> Reason.SERVER_NOT_SET_UP
                code == 401 -> Reason.NOT_LOGGED_IN
                else -> Reason.OTHER
            }
            return SyncException(code, reason, "HTTP $code on $path: $message")
        }
    }
}

/** Keeps the session cookie for the lifetime of the client; never written to disk. */
private class SessionCookieJar : CookieJar {
    private val store = mutableMapOf<String, Cookie>()

    @Synchronized
    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        for (cookie in cookies) store["${cookie.domain}|${cookie.path}|${cookie.name}"] = cookie
    }

    @Synchronized
    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val now = System.currentTimeMillis()
        store.values.removeAll { it.expiresAt < now }
        return store.values.filter { it.matches(url) }
    }

    @Synchronized
    fun clear() = store.clear()
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            continuation.resume(response) { _, value, _ -> value.close() }
        }
    })
}
