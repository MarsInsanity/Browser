package app.strata.sync

import app.strata.sync.crypto.Hawk
import java.math.BigDecimal
import java.math.RoundingMode
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Sync 1.5 server timestamps: decimal seconds with 2 decimals, kept as the exact server string. */
internal object ServerTs {
    fun toMs(s: String?): Long? = s?.trim()?.toBigDecimalOrNull()?.movePointRight(3)?.setScale(0, RoundingMode.FLOOR)?.toLong()
    fun fromMs(ms: Long): String = BigDecimal(ms).movePointLeft(3).setScale(2, RoundingMode.DOWN).toPlainString()

    /** a > b (null b = always newer). */
    fun isNewer(a: String?, b: String?): Boolean {
        val am = toMs(a) ?: return false
        val bm = toMs(b) ?: return true
        return am > bm
    }

    fun max(a: String?, b: String?): String? = when {
        a == null -> b
        b == null -> a
        isNewer(b, a) -> b
        else -> a
    }
}

internal class StorageResponse(val code: Int, val headers: Headers, val body: String) {
    val lastModified: String? get() = headers["X-Last-Modified"]
}

internal class IncomingBso(val id: String, val modified: String?, val payload: String, val sortindex: Int?)

internal class OutgoingBso(val id: String, val payload: String, val sortindex: Int? = null, val ttl: Int? = null) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("payload", payload)
        if (sortindex != null) put("sortindex", sortindex)
        if (ttl != null) put("ttl", ttl)
    }
}

internal class CollectionFetch(val records: List<IncomingBso>, val lastModified: String?)

internal class UploadOutcome(val modified: String?, val success: Set<String>, val failed: Map<String, String>)

/** From `info/configuration`; conservative defaults when absent. */
internal data class ServerLimits(
    val maxRequestBytes: Long = 260 * 1024L,
    val maxPostRecords: Int = 100,
    val maxPostBytes: Long = 260 * 1024L,
    val maxTotalRecords: Int = Int.MAX_VALUE,
    val maxTotalBytes: Long = Long.MAX_VALUE,
    val maxRecordPayloadBytes: Long = 256 * 1024L,
)

/** 412 on a write: re-download, re-merge, retry. */
internal class PreconditionFailed(message: String) : Exception(message)

/** The tokenserver handed us a different storage node mid-sync; restart with reset state. */
internal class NodeReassigned(val account: FxaAccount) : Exception("storage node reassigned")

/**
 * Tokenserver token management (§3.1) and Hawk-signed storage requests (§3.2, §4). Mutates [account] as tokens,
 * clock offset, backoff and node state change.
 */
internal class StorageSession(
    private val http: OkHttpClient,
    private val auth: FxaAuth,
    initial: FxaAccount,
    private val clock: () -> Long,
) {
    var account: FxaAccount = initial
    var nodeReassigned = false
        private set

    fun updateState(f: (SyncState) -> SyncState) {
        account = account.copy(sync = f(account.sync))
    }

    fun serverNowMs(): Long = clock() + account.sync.clockOffsetMs

    suspend fun ensureToken(force: Boolean = false): TokenServerToken {
        val t = account.tokenServerToken
        if (!force && t != null && t.expiresAtMs - 30_000 > clock() &&
            (account.sync.apiEndpoint == null || account.sync.apiEndpoint == t.apiEndpoint)
        ) {
            if (account.sync.apiEndpoint == null) updateState { it.copy(apiEndpoint = t.apiEndpoint) }
            return t
        }
        val fresh = fetchToken()
        val previous = account.sync.apiEndpoint
        if (previous != null && previous != fresh.apiEndpoint) {
            // Node reassignment: forget everything about the old node and start a first sync (§3.1).
            updateState {
                SyncState(apiEndpoint = fresh.apiEndpoint, clockOffsetMs = it.clockOffsetMs, backoffUntilMs = it.backoffUntilMs)
            }
            nodeReassigned = true
        } else {
            updateState { it.copy(apiEndpoint = fresh.apiEndpoint) }
        }
        account = account.copy(tokenServerToken = fresh)
        return fresh
    }

    private suspend fun fetchToken(): TokenServerToken {
        var retried = false
        while (true) {
            val (access, acct) = auth.accessToken(account, OLDSYNC_SCOPE, forceRefresh = retried)
            account = acct
            val req = Request.Builder().url(auth.config.tokenServerEndpoint)
                .header("Authorization", "Bearer $access")
                .header("X-KeyID", account.syncKey.kid)
                .header("Accept", "application/json")
                .get().build()
            val r = http.newCall(req).await()
            r.header("X-Timestamp")?.trim()?.toLongOrNull()?.let { ts ->
                updateState { it.copy(clockOffsetMs = ts * 1000 - clock()) }
            }
            noteBackoff(r.headers, r.code)
            when (r.code) {
                200 -> {
                    val o = SyncJson.parseToJsonElement(r.body).jsonObject
                    val duration = o["duration"]?.jsonPrimitive?.longOrNull ?: 300
                    return TokenServerToken(
                        id = o.str("id") ?: throw SyncException.Http(200, null, "tokenserver: no id"),
                        key = o.str("key") ?: throw SyncException.Http(200, null, "tokenserver: no key"),
                        apiEndpoint = (o.str("api_endpoint") ?: throw SyncException.Http(200, null, "tokenserver: no api_endpoint"))
                            .trimEnd('/'),
                        uid = o["uid"]?.jsonPrimitive?.longOrNull ?: 0,
                        hashedFxaUid = o.str("hashed_fxa_uid"),
                        durationSec = duration,
                        expiresAtMs = clock() + duration * 1000,
                    )
                }
                401 -> {
                    val status = try {
                        (SyncJson.parseToJsonElement(r.body) as? JsonObject)?.str("status")
                    } catch (e: Exception) {
                        null
                    }
                    if ((status == null || status == "invalid-credentials") && !retried) {
                        retried = true
                        continue
                    }
                    val why = when (status) {
                        "invalid-client-state", "invalid-keysChangedAt", "invalid-generation" ->
                            "The account's keys changed (password reset?)"
                        else -> "The tokenserver rejected our credentials"
                    }
                    throw SyncException.AuthRequired("$why: $status. Sign in again.", account = account)
                }
                429, 503 -> throw backoff(r.headers, "tokenserver unavailable (HTTP ${r.code})")
                else -> throw SyncException.Http(r.code, null, "tokenserver: HTTP ${r.code} ${r.body.take(200)}", account)
            }
        }
    }

    /** One Hawk-signed request; refreshes the token once on 401 (§4.2). */
    suspend fun request(
        method: String,
        path: String,
        query: List<Pair<String, String>> = emptyList(),
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): StorageResponse {
        var retried = false
        while (true) {
            val t = ensureToken()
            val url = buildUrl(t.apiEndpoint, path, query)
            val bytes = body?.toByteArray(Charsets.UTF_8)
            val hash = bytes?.let { Hawk.payloadHash(JSON_CONTENT_TYPE, it) }
            val ts = serverNowMs() / 1000
            val resource = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
            val authz = Hawk.header(t.id, t.key.toByteArray(Charsets.UTF_8), method, resource, url.host, url.port, ts, hash = hash)
            val rb = Request.Builder().url(url).header("Authorization", authz).header("Accept", "application/json")
            headers.forEach { (k, v) -> rb.header(k, v) }
            rb.method(method, bytes?.toRequestBody(FxaAuth.JSON_MEDIA))
            val r = http.newCall(rb.build()).await()
            r.header("X-Weave-Timestamp")?.let { ServerTs.toMs(it) }?.let { serverMs ->
                updateState { it.copy(clockOffsetMs = serverMs - clock()) }
            }
            noteBackoff(r.headers, r.code)
            when {
                r.code == 401 && !retried -> {
                    retried = true
                    val before = nodeReassigned
                    ensureToken(force = true)
                    if (nodeReassigned && !before) throw NodeReassigned(account)
                    continue
                }
                r.code == 401 -> throw SyncException.AuthRequired("Storage rejected a fresh token. Sign in again.", account = account)
                r.code == 503 -> throw backoff(r.headers, "storage unavailable (HTTP 503)")
                r.code == 513 -> throw SyncException.UpgradeRequired(
                    "Sync service decommissioned: ${r.header("X-Weave-Alert") ?: ""}", account,
                )
                else -> return StorageResponse(r.code, r.headers, r.body)
            }
        }
    }

    private fun buildUrl(api: String, path: String, query: List<Pair<String, String>>): HttpUrl {
        val b = api.toHttpUrl().newBuilder()
        path.split('/').filter { it.isNotEmpty() }.forEach { b.addPathSegment(it) }
        query.forEach { (k, v) -> b.addQueryParameter(k, v) }
        return b.build()
    }

    private fun noteBackoff(h: Headers, code: Int) {
        val secs = listOfNotNull(
            h["X-Weave-Backoff"]?.trim()?.toLongOrNull(),
            h["X-Backoff"]?.trim()?.toLongOrNull(),
            if (code == 503 || code == 409 || code == 429 || code in 200..299) h["Retry-After"]?.trim()?.toLongOrNull() else null,
        ).maxOrNull() ?: return
        val until = clock() + secs * 1000
        updateState { it.copy(backoffUntilMs = maxOf(it.backoffUntilMs, until)) }
    }

    private fun backoff(h: Headers, message: String): SyncException.Backoff {
        val secs = h["Retry-After"]?.trim()?.toLongOrNull() ?: 10
        val until = maxOf(account.sync.backoffUntilMs, clock() + secs * 1000)
        updateState { it.copy(backoffUntilMs = until) }
        return SyncException.Backoff(until, "$message; retry after ${secs}s", account)
    }

    // ------------------------------------------------------------------------------------------- helpers

    suspend fun infoCollections(): Map<String, String> {
        val r = request("GET", "info/collections")
        if (r.code != 200) throw SyncException.Http(r.code, null, "info/collections: HTTP ${r.code}", account)
        val o = SyncJson.parseToJsonElement(r.body) as? JsonObject ?: return emptyMap()
        return o.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }.toMap()
    }

    suspend fun configuration(): ServerLimits {
        val r = request("GET", "info/configuration")
        if (r.code != 200) return ServerLimits()
        val o = try { SyncJson.parseToJsonElement(r.body) as? JsonObject } catch (e: Exception) { null } ?: return ServerLimits()
        fun long(k: String) = (o[k] as? JsonPrimitive)?.longOrNull
        val d = ServerLimits()
        return ServerLimits(
            maxRequestBytes = long("max_request_bytes") ?: d.maxRequestBytes,
            maxPostRecords = long("max_post_records")?.toInt() ?: d.maxPostRecords,
            maxPostBytes = long("max_post_bytes") ?: d.maxPostBytes,
            maxTotalRecords = long("max_total_records")?.toInt() ?: d.maxTotalRecords,
            maxTotalBytes = long("max_total_bytes") ?: d.maxTotalBytes,
            maxRecordPayloadBytes = long("max_record_payload_bytes") ?: d.maxRecordPayloadBytes,
        )
    }

    /** GET storage/<coll>/<id>; null on 404. */
    suspend fun getRecord(collection: String, id: String): IncomingBso? {
        val r = request("GET", "storage/$collection/$id")
        if (r.code == 404) return null
        if (r.code != 200) throw SyncException.Http(r.code, null, "$collection/$id: HTTP ${r.code}", account)
        return parseBso(SyncJson.parseToJsonElement(r.body).jsonObject)
            ?: throw SyncException.Http(200, null, "$collection/$id: malformed BSO", account)
    }

    /**
     * GET storage/<coll>?full=1. With [pageSize], pages with limit/offset and guards later pages with the first
     * page's X-Last-Modified; a 412 restarts the download once.
     */
    suspend fun getCollection(
        collection: String,
        newer: String? = null,
        sort: String? = null,
        limit: Int? = null,
        ids: List<String>? = null,
        pageSize: Int? = null,
    ): CollectionFetch {
        for (attempt in 0 until 2) {
            val all = mutableListOf<IncomingBso>()
            var offset: String? = null
            var firstModified: String? = null
            var restarted = false
            do {
                val q = mutableListOf("full" to "1")
                if (newer != null) q += "newer" to newer
                if (ids != null) q += "ids" to ids.joinToString(",")
                val effectiveSort = sort ?: if (pageSize != null) "oldest" else null
                if (effectiveSort != null) q += "sort" to effectiveSort
                (pageSize ?: limit)?.let { q += "limit" to it.toString() }
                if (offset != null) q += "offset" to offset
                val headers = if (offset != null && firstModified != null) mapOf("X-If-Unmodified-Since" to firstModified) else emptyMap()
                val r = request("GET", "storage/$collection", q, headers = headers)
                if (r.code == 412) {
                    restarted = true
                    break
                }
                if (r.code == 404) return CollectionFetch(emptyList(), r.lastModified)
                if (r.code != 200) throw SyncException.Http(r.code, null, "$collection: HTTP ${r.code}", account)
                if (firstModified == null) firstModified = r.lastModified
                val arr = SyncJson.parseToJsonElement(r.body) as? JsonArray
                    ?: throw SyncException.Http(200, null, "$collection: expected a JSON array", account)
                arr.forEach { el -> (el as? JsonObject)?.let { parseBso(it) }?.let { all += it } }
                offset = if (pageSize != null) r.headers["X-Weave-Next-Offset"] else null
            } while (offset != null)
            if (!restarted) return CollectionFetch(all, firstModified)
        }
        throw SyncException.Http(412, null, "$collection changed repeatedly while downloading", account)
    }

    private fun parseBso(o: JsonObject): IncomingBso? {
        val id = o.str("id") ?: return null
        val payload = o.str("payload") ?: return null
        return IncomingBso(id, (o["modified"] as? JsonPrimitive)?.contentOrNull, payload, (o["sortindex"] as? JsonPrimitive)?.intOrNull)
    }

    /**
     * Uploads with X-If-Unmodified-Since (same value on every POST of a batch), splitting by server limits and
     * using the batch API when more than one POST is needed (§4.1). Throws [PreconditionFailed] on 412.
     */
    suspend fun upload(collection: String, records: List<OutgoingBso>, xius: String?, limits: ServerLimits): UploadOutcome {
        val success = mutableSetOf<String>()
        val failed = mutableMapOf<String, String>()
        val ok = records.filter { r ->
            (r.payload.toByteArray(Charsets.UTF_8).size <= limits.maxRecordPayloadBytes).also { fits ->
                if (!fits) failed[r.id] = "record too large"
            }
        }
        if (ok.isEmpty()) return UploadOutcome(null, success, failed)

        // Split into POST bodies.
        val posts = mutableListOf<List<OutgoingBso>>()
        var cur = mutableListOf<OutgoingBso>()
        var curPayload = 0L
        var curRequest = 2L
        for (r in ok) {
            val size = r.toJson().toString().toByteArray(Charsets.UTF_8).size.toLong()
            val payload = r.payload.toByteArray(Charsets.UTF_8).size.toLong()
            if (cur.isNotEmpty() && (cur.size + 1 > limits.maxPostRecords || curPayload + payload > limits.maxPostBytes ||
                    curRequest + size + 1 > limits.maxRequestBytes)
            ) {
                posts += cur
                cur = mutableListOf()
                curPayload = 0
                curRequest = 2
            }
            cur += r
            curPayload += payload
            curRequest += size + 1
        }
        if (cur.isNotEmpty()) posts += cur

        // Group POSTs into batches by total limits.
        val batches = mutableListOf<List<List<OutgoingBso>>>()
        var batch = mutableListOf<List<OutgoingBso>>()
        var batchRecords = 0
        var batchBytes = 0L
        for (p in posts) {
            val pr = p.size
            val pb = p.sumOf { it.payload.toByteArray(Charsets.UTF_8).size.toLong() }
            if (batch.isNotEmpty() && (batchRecords + pr > limits.maxTotalRecords || batchBytes + pb > limits.maxTotalBytes)) {
                batches += batch
                batch = mutableListOf()
                batchRecords = 0
                batchBytes = 0
            }
            batch += p
            batchRecords += pr
            batchBytes += pb
        }
        if (batch.isNotEmpty()) batches += batch

        var currentXius = xius
        var modified: String? = null
        for (b in batches) {
            if (b.size == 1) {
                val res = post(collection, b[0], listOf("batch" to "true", "commit" to "true"), currentXius, success, failed)
                modified = res.modified ?: modified
            } else {
                val first = post(collection, b[0], listOf("batch" to "true"), currentXius, success, failed)
                val batchId = first.batchId
                if (first.code == 202 && batchId != null) {
                    for (i in 1 until b.size - 1) post(collection, b[i], listOf("batch" to batchId), currentXius, success, failed)
                    val last = post(collection, b.last(), listOf("batch" to batchId, "commit" to "true"), currentXius, success, failed)
                    modified = last.modified ?: modified
                } else {
                    // Server without batch support: every POST committed on its own.
                    modified = first.modified ?: modified
                    for (i in 1 until b.size) {
                        currentXius = modified ?: currentXius
                        modified = post(collection, b[i], emptyList(), currentXius, success, failed).modified ?: modified
                    }
                }
            }
            currentXius = modified ?: currentXius
        }
        return UploadOutcome(modified, success, failed)
    }

    private class PostResult(val code: Int, val modified: String?, val batchId: String?)

    private suspend fun post(
        collection: String,
        records: List<OutgoingBso>,
        query: List<Pair<String, String>>,
        xius: String?,
        success: MutableSet<String>,
        failed: MutableMap<String, String>,
    ): PostResult {
        val body = buildJsonArray { records.forEach { add(it.toJson()) } }.toString()
        val headers = if (xius != null) mapOf("X-If-Unmodified-Since" to xius) else emptyMap()
        val r = request("POST", "storage/$collection", query, body, headers)
        when (r.code) {
            200, 202 -> Unit
            412 -> throw PreconditionFailed("$collection was modified by another client")
            413 -> throw SyncException.Http(413, null, "$collection: request too large", account)
            else -> throw SyncException.Http(r.code, null, "$collection upload: HTTP ${r.code} ${r.body.take(200)}", account)
        }
        val o = try { SyncJson.parseToJsonElement(r.body) as? JsonObject } catch (e: Exception) { null }
        (o?.get("success") as? JsonArray)?.forEach { (it as? JsonPrimitive)?.contentOrNull?.let(success::add) }
        (o?.get("failed") as? JsonObject)?.forEach { (k, v) ->
            failed[k] = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
            success.remove(k)
        }
        val modified = (o?.get("modified") as? JsonPrimitive)?.contentOrNull ?: r.lastModified
        return PostResult(r.code, if (r.code == 200) modified else null, o?.str("batch"))
    }

    suspend fun deleteRecord(collection: String, id: String) {
        val r = request("DELETE", "storage/$collection/$id")
        if (r.code !in 200..299 && r.code != 404) throw SyncException.Http(r.code, null, "delete $collection/$id: HTTP ${r.code}", account)
    }

    companion object {
        const val JSON_CONTENT_TYPE = "application/json"
    }
}
