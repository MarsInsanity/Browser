package app.strata.sync

import app.strata.sync.crypto.B64
import app.strata.sync.crypto.Crypto
import app.strata.sync.crypto.Hawk
import app.strata.sync.crypto.KeyBundle
import java.math.BigDecimal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

/**
 * In-memory FxA token endpoint + tokenserver + Sync 1.5 storage server. Verifies Hawk MACs (and payload hashes)
 * on every storage request, honours X-If-Unmodified-Since, supports batches, paging and info/configuration.
 */
class FakeSyncServer : Dispatcher() {
    val server = MockWebServer()

    val kSync: ByteArray = Crypto.randomBytes(64)
    val kid = "1700000000000-" + B64.urlEncode(Crypto.randomBytes(16))
    val defaultKey = KeyBundle(Crypto.randomBytes(32), Crypto.randomBytes(32))
    val tabsKey = KeyBundle(Crypto.randomBytes(32), Crypto.randomBytes(32))
    val deviceId = "0123456789abcdef0123456789abcdef"
    val tokenKey = "tok-" + B64.encode(Crypto.randomBytes(24))
    var tokenId = "token-id-1"
    var apiPath = "/storage/1.5/42"

    class Bso(val id: String, var payload: String, var modifiedMs: Long, var sortindex: Int?, var ttl: Int?)
    class Req(val method: String, val path: String, val headers: okhttp3.Headers, val body: String)

    val collections = LinkedHashMap<String, LinkedHashMap<String, Bso>>()
    private val collectionModified = HashMap<String, Long>()
    private val batches = HashMap<String, MutableList<JsonObject>>()
    private var batchCounter = 0
    var clockMs = 1764288000000L
    val requests = mutableListOf<Req>()
    var configuration: JsonObject? = null
    var beforeWrite: ((collection: String) -> Unit)? = null
    var reject401Once = false
    /** Next request under this path prefix gets a 401 and moves the fake to a new storage node. */
    var reassignNodeOn: String? = null
    var tokenServerHits = 0
    var deviceRegistrations = mutableListOf<JsonObject>()
    var hawkFailures = 0
    /** Paths (without the query) whose requests lose their connection, as on a network drop. */
    var dropConnection: ((path: String) -> Boolean)? = null

    fun start(): FakeSyncServer {
        server.dispatcher = this
        server.start()
        return this
    }

    fun stop() = server.shutdown()

    fun url(path: String) = server.url(path).toString().trimEnd('/')

    fun fxaConfig() = FxaConfig(
        contentUrl = url("/content"), authUrl = url("/auth"), oauthUrl = url("/oauth"),
        tokenServerUrl = url("/token"), profileUrl = url("/profile"),
    )

    fun account() = FxaAccount(uid = "uid123", email = "user@example.com", refreshToken = "rt-1", syncKey = ScopedKey(B64.urlEncode(kSync), kid))

    fun tick(): Long {
        clockMs += 10
        return clockMs
    }

    fun keyFor(collection: String) = if (collection == "tabs") tabsKey else defaultKey

    fun putRaw(collection: String, id: String, payload: String, modifiedMs: Long = tick()) {
        collections.getOrPut(collection) { LinkedHashMap() }[id] = Bso(id, payload, modifiedMs, null, null)
        collectionModified[collection] = maxOf(collectionModified[collection] ?: 0, modifiedMs)
    }

    fun putRecord(collection: String, cleartext: String, modifiedMs: Long = tick()) {
        val o = SyncJson.parseToJsonElement(cleartext).jsonObject
        putRaw(collection, o["id"]!!.jsonPrimitive.content, keyFor(collection).encryptToJson(cleartext), modifiedMs)
    }

    fun record(collection: String, id: String): Bso? = collections[collection]?.get(id)

    fun decrypt(collection: String, id: String, key: KeyBundle = keyFor(collection)): JsonObject =
        SyncJson.parseToJsonElement(key.decryptJson(record(collection, id)!!.payload)).jsonObject

    fun metaGlobal(declined: List<String> = emptyList(), engines: Map<String, Pair<Int, String>> = defaultEngines()) = buildJsonObject {
        put("syncID", "globalSync01")
        put("storageVersion", 5)
        put("engines", buildJsonObject {
            engines.forEach { (name, v) -> put(name, buildJsonObject { put("version", v.first); put("syncID", v.second) }) }
        })
        put("declined", buildJsonArray { declined.forEach { add(JsonPrimitive(it)) } })
    }.toString()

    fun defaultEngines() = linkedMapOf(
        "clients" to (1 to "clientsSync1"), "tabs" to (1 to "tabsSyncId01"), "bookmarks" to (2 to "bookmarksSyn"),
        "history" to (1 to "historySync1"), "passwords" to (1 to "passwordsSyn"), "spaces" to (3 to "spacesSyncId"),
        "prefs" to (2 to "prefsSyncId1"),
    )

    fun setupMetaAndKeys(declined: List<String> = emptyList(), withKeys: Boolean = true, keysWith: ByteArray = kSync) {
        putRaw("meta", "global", metaGlobal(declined))
        if (withKeys) {
            val clear = buildJsonObject {
                put("id", "keys")
                put("collection", "crypto")
                put("default", buildJsonArray { add(JsonPrimitive(B64.encode(defaultKey.encKey))); add(JsonPrimitive(B64.encode(defaultKey.hmacKey))) })
                put("collections", buildJsonObject {
                    put("tabs", buildJsonArray { add(JsonPrimitive(B64.encode(tabsKey.encKey))); add(JsonPrimitive(B64.encode(tabsKey.hmacKey))) })
                })
            }.toString()
            putRaw("crypto", "keys", KeyBundle.fromKSync(keysWith).encryptToJson(clear))
        }
    }

    fun storageWrites(): List<Req> = requests.filter { it.path.startsWith(apiPath) && it.method != "GET" }

    private fun ts(ms: Long) = BigDecimal(ServerTs.fromMs(ms))

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code)
        .setHeader("Content-Type", "application/json").setBody(body)

    override fun dispatch(request: RecordedRequest): MockResponse = synchronized(this) {
        val body = request.body.readUtf8()
        val path = request.path ?: "/"
        requests += Req(request.method ?: "", path, request.headers, body)
        val p = path.substringBefore('?')
        if (dropConnection?.invoke(p) == true) return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AFTER_REQUEST)
        when {
            p == "/auth/v1/oauth/token" -> json(200, """{"access_token":"at-${tick()}","token_type":"bearer","expires_in":3600,"scope":"$OLDSYNC_SCOPE"}""")
            p == "/auth/v1/account/device" -> {
                deviceRegistrations += SyncJson.parseToJsonElement(body).jsonObject
                json(200, """{"id":"$deviceId","name":"x","type":"tablet","pushEndpointExpired":false}""")
            }
            p == "/auth/v1/account/devices" -> json(200, "[]")
            p == "/token/1.0/sync/1.5" -> tokenServer(request)
            p.startsWith(apiPath) -> storage(request, p.removePrefix(apiPath), body)
            else -> json(404, "{}")
        }
    }

    private fun tokenServer(request: RecordedRequest): MockResponse {
        tokenServerHits++
        if (request.getHeader("X-KeyID") != kid) return json(401, """{"status":"invalid-client-state","errors":[]}""")
        if (request.getHeader("Authorization")?.startsWith("Bearer at-") != true) {
            return json(401, """{"status":"invalid-credentials","errors":[]}""")
        }
        return json(200, """{"id":"$tokenId","key":"$tokenKey","uid":42,"api_endpoint":"${url(apiPath)}","duration":3600,"hashed_fxa_uid":"abc","hashalg":"sha256","node_type":"spanner"}""")
            .setHeader("X-Timestamp", (clockMs / 1000).toString())
    }

    private fun verifyHawk(request: RecordedRequest, body: String): Boolean {
        val h = request.getHeader("Authorization") ?: return false
        if (!h.startsWith("Hawk ")) return false
        val fields = Regex("(\\w+)=\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(h).associate { it.groupValues[1] to it.groupValues[2] }
        if (fields["id"] != tokenId) return false
        val hostHeader = request.getHeader("Host")!!
        val host = hostHeader.substringBeforeLast(':')
        val port = hostHeader.substringAfterLast(':').toInt()
        val hash = fields["hash"]
        if (request.method == "POST" || request.method == "PUT") {
            if (hash == null) return false
            if (hash != Hawk.payloadHash(request.getHeader("Content-Type") ?: "", body.toByteArray(Charsets.UTF_8))) return false
        }
        val normalized = Hawk.normalizedString(fields["ts"]!!.toLong(), fields["nonce"]!!, request.method!!, request.path!!, host, port, hash)
        return Hawk.mac(tokenKey.toByteArray(Charsets.UTF_8), normalized) == fields["mac"]
    }

    private fun storage(request: RecordedRequest, rel: String, body: String): MockResponse {
        if (!verifyHawk(request, body)) {
            hawkFailures++
            return json(401, "{}")
        }
        val reassign = reassignNodeOn
        if (reassign != null && rel.startsWith(reassign)) {
            reassignNodeOn = null
            tokenId = "token-id-2"
            apiPath = "/storage/1.5/43"
            return json(401, "{}")
        }
        if (reject401Once) {
            reject401Once = false
            tokenId = "token-id-2" // force a token refetch
            return json(401, "{}")
        }
        val url = request.requestUrl!!
        val parts = rel.trim('/').split('/')
        val resp = when {
            rel == "/info/collections" && request.method == "GET" -> {
                val o = buildJsonObject {
                    collectionModified.filter { (k, _) -> collections[k]?.isNotEmpty() == true }.forEach { (k, v) -> put(k, ts(v)) }
                }
                json(200, o.toString()).setHeader("X-Last-Modified", ServerTs.fromMs(collectionModified.values.maxOrNull() ?: 0))
            }
            rel == "/info/configuration" -> configuration?.let { json(200, it.toString()) } ?: json(404, "{}")
            parts.size == 2 && parts[0] == "storage" -> collectionRequest(request, parts[1], url, body)
            parts.size == 3 && parts[0] == "storage" -> recordRequest(request, parts[1], parts[2], body)
            else -> json(404, "{}")
        }
        return resp.setHeader("X-Weave-Timestamp", ServerTs.fromMs(clockMs))
    }

    private fun xiusViolated(request: RecordedRequest, collection: String): Boolean {
        val x = request.getHeader("X-If-Unmodified-Since") ?: return false
        return (collectionModified[collection] ?: 0) > ServerTs.toMs(x)!!
    }

    private fun bsoJson(b: Bso) = buildJsonObject {
        put("id", b.id); put("modified", ts(b.modifiedMs)); put("payload", b.payload)
        b.sortindex?.let { put("sortindex", it) }
    }

    private fun collectionRequest(request: RecordedRequest, collection: String, url: okhttp3.HttpUrl, body: String): MockResponse {
        val lm = ServerTs.fromMs(collectionModified[collection] ?: 0)
        when (request.method) {
            "GET" -> {
                if (xiusViolated(request, collection)) return json(412, "{}")
                var items = collections[collection]?.values?.toList().orEmpty()
                url.queryParameter("newer")?.let { n -> val nm = ServerTs.toMs(n)!!; items = items.filter { it.modifiedMs > nm } }
                url.queryParameter("ids")?.let { ids -> val set = ids.split(',').toSet(); items = items.filter { it.id in set } }
                items = when (url.queryParameter("sort")) {
                    "newest" -> items.sortedByDescending { it.modifiedMs }
                    "oldest" -> items.sortedBy { it.modifiedMs }
                    "index" -> items.sortedByDescending { it.sortindex ?: 0 }
                    else -> items
                }
                val offset = url.queryParameter("offset")?.toInt() ?: 0
                val limit = url.queryParameter("limit")?.toInt()
                val page = items.drop(offset).let { if (limit != null) it.take(limit) else it }
                val r = json(200, JsonArray(page.map { bsoJson(it) }).toString()).setHeader("X-Last-Modified", lm)
                if (limit != null && offset + limit < items.size) r.setHeader("X-Weave-Next-Offset", (offset + limit).toString())
                return r
            }
            "POST" -> {
                beforeWrite?.invoke(collection)
                if (xiusViolated(request, collection)) return json(412, "{}")
                val incoming = SyncJson.parseToJsonElement(body).jsonArray.map { it.jsonObject }
                val batch = url.queryParameter("batch")
                val commit = url.queryParameter("commit") == "true"
                val ids = incoming.map { it["id"]!!.jsonPrimitive.content }
                if (batch != null && !commit) {
                    val id = if (batch == "true") "batch${++batchCounter}" else batch
                    batches.getOrPut(id) { mutableListOf() }.addAll(incoming)
                    return json(202, buildJsonObject {
                        put("batch", id)
                        put("success", JsonArray(ids.map { JsonPrimitive(it) }))
                        put("failed", buildJsonObject { })
                    }.toString())
                }
                val all = (if (batch != null && batch != "true") batches.remove(batch).orEmpty() else emptyList()) + incoming
                val t = tick()
                for (o in all) {
                    val id = o["id"]!!.jsonPrimitive.content
                    collections.getOrPut(collection) { LinkedHashMap() }[id] = Bso(
                        id, o["payload"]!!.jsonPrimitive.content, t, o["sortindex"]?.jsonPrimitive?.intOrNull,
                        o["ttl"]?.jsonPrimitive?.intOrNull,
                    )
                }
                collectionModified[collection] = t
                return json(200, buildJsonObject {
                    put("modified", ts(t))
                    put("success", JsonArray(all.map { JsonPrimitive(it["id"]!!.jsonPrimitive.content) }))
                    put("failed", buildJsonObject { })
                }.toString()).setHeader("X-Last-Modified", ServerTs.fromMs(t))
            }
            else -> return json(405, "{}")
        }
    }

    private fun recordRequest(request: RecordedRequest, collection: String, id: String, body: String): MockResponse {
        return when (request.method) {
            "GET" -> record(collection, id)?.let { json(200, bsoJson(it).toString()).setHeader("X-Last-Modified", ServerTs.fromMs(it.modifiedMs)) }
                ?: json(404, "{}")
            "PUT" -> {
                val o = SyncJson.parseToJsonElement(body).jsonObject
                putRaw(collection, id, o["payload"]!!.jsonPrimitive.contentOrNull ?: "")
                json(200, ServerTs.fromMs(clockMs))
            }
            "DELETE" -> {
                collections[collection]?.remove(id)
                collectionModified[collection] = tick()
                json(200, "{}")
            }
            else -> json(405, "{}")
        }
    }
}
