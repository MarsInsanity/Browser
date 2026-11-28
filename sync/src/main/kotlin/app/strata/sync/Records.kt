package app.strata.sync

import app.strata.sync.crypto.B64
import app.strata.sync.crypto.Crypto
import app.strata.sync.crypto.KeyBundle
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val STORAGE_VERSION = 5

/** Engines this client implements, with the meta/global version it speaks (§4.6). */
internal val ENGINE_VERSIONS = linkedMapOf(
    "clients" to 1, "tabs" to 1, "bookmarks" to 2, "history" to 1, "passwords" to 1, "spaces" to 3,
)

internal data class EngineMeta(val version: Int, val syncId: String)

internal data class MetaGlobal(
    val syncId: String?,
    val storageVersion: Int?,
    val engines: Map<String, EngineMeta>,
    val declined: Set<String>,
) {
    companion object {
        fun parse(payload: String): MetaGlobal? {
            val o = try { SyncJson.parseToJsonElement(payload) as? JsonObject } catch (e: Exception) { null } ?: return null
            val engines = (o["engines"] as? JsonObject).orEmpty().mapNotNull { (name, v) ->
                val e = v as? JsonObject ?: return@mapNotNull null
                val version = e.int("version") ?: return@mapNotNull null
                val syncId = e.str("syncID") ?: return@mapNotNull null
                name to EngineMeta(version, syncId)
            }.toMap()
            return MetaGlobal(o.str("syncID"), o.int("storageVersion"), engines, o.strings("declined").toSet())
        }
    }
}

/** meta/syncids (per-device engine choices); read-only (§4.6). */
internal data class SyncIds(val version: Int?, val globalSyncId: String?, val engines: Map<String, EngineMeta>) {
    fun adoptable(name: String, metaGlobalSyncId: String?): EngineMeta? {
        if (version != 1 || globalSyncId == null || globalSyncId != metaGlobalSyncId) return null
        return engines[name]?.takeIf { it.syncId.isNotEmpty() }
    }

    companion object {
        fun parse(payload: String): SyncIds? {
            val o = try { SyncJson.parseToJsonElement(payload) as? JsonObject } catch (e: Exception) { null } ?: return null
            val engines = (o["engines"] as? JsonObject).orEmpty().mapNotNull { (name, v) ->
                val e = v as? JsonObject ?: return@mapNotNull null
                name to EngineMeta(e.int("version") ?: return@mapNotNull null, e.str("syncID") ?: "")
            }.toMap()
            return SyncIds(o.int("version"), o.str("globalSyncID"), engines)
        }
    }
}

/** Decrypted crypto/keys (§4.5). */
internal class CollectionKeys(private val default: KeyBundle, private val collections: Map<String, KeyBundle>) {
    fun forCollection(name: String): KeyBundle = collections[name] ?: default

    companion object {
        fun fromCached(c: CachedCollectionKeys): CollectionKeys = CollectionKeys(
            bundle(c.default), c.collections.mapValues { bundle(it.value) },
        )

        fun parseCleartext(json: String): CachedCollectionKeys {
            val o = SyncJson.parseToJsonElement(json).jsonObject
            val def = o.strings("default")
            require(def.size == 2) { "crypto/keys has no default key pair" }
            val cols = (o["collections"] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
                val pair = (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: return@mapNotNull null
                if (pair.size == 2) k to pair else null
            }.toMap()
            val cached = CachedCollectionKeys(def, cols)
            fromCached(cached) // validates sizes
            return cached
        }

        private fun bundle(pair: List<String>): KeyBundle {
            require(pair.size == 2) { "key pair must have 2 entries" }
            return KeyBundle(B64.decode(pair[0]), B64.decode(pair[1]))
        }
    }
}

internal class DecryptedRecord(val id: String, val modified: String?, val cleartext: JsonObject) {
    val deleted: Boolean get() = (cleartext["deleted"] as? JsonPrimitive)?.booleanOrNull == true
}

internal object Records {
    const val CLIENTS_TTL = 15552000
    const val TABS_TTL = 15552000
    const val HISTORY_TTL = 5184000
    private const val MAX_TABS_PAYLOAD = 2 * 1024 * 1024L
    private const val MAX_URL_LENGTH = 65536
    private const val MAX_TITLE_BYTES = 512
    private val UNSYNCABLE = listOf("about:", "resource:", "chrome:", "wyciwyg:", "blob:", "file:", "moz-extension:", "data:")

    // ---- clients (§5.2)

    fun clientRecord(id: String, name: String, deviceType: String, info: ClientInfo, commands: List<JsonElement>): JsonObject =
        buildJsonObject {
            put("id", id)
            put("name", name)
            when (deviceType) {
                "desktop" -> put("type", "desktop")
                "tablet" -> { put("type", "mobile"); put("formfactor", "tablet") }
                else -> { put("type", "mobile"); put("formfactor", "phone") }
            }
            put("fxaDeviceId", id)
            put("protocols", buildJsonArray { add(JsonPrimitive("1.5")) })
            if (info.version != null) put("version", info.version)
            put("os", info.os)
            put("application", info.application)
            if (info.appPackage != null) put("appPackage", info.appPackage)
            if (info.device != null) put("device", info.device)
            put("commands", JsonArray(commands))
        }

    // ---- tabs (§5.3)

    fun isSyncableTabUrl(url: String): Boolean =
        url.isNotEmpty() && url.length <= MAX_URL_LENGTH && UNSYNCABLE.none { url.startsWith(it, ignoreCase = true) }

    fun truncateTitle(title: String): String {
        if (title.toByteArray(Charsets.UTF_8).size <= MAX_TITLE_BYTES) return title
        val budget = MAX_TITLE_BYTES - "…".toByteArray(Charsets.UTF_8).size
        val sb = StringBuilder()
        var used = 0
        var i = 0
        while (i < title.length) {
            val cp = title.codePointAt(i)
            val s = String(Character.toChars(cp))
            val n = s.toByteArray(Charsets.UTF_8).size
            if (used + n > budget) break
            sb.append(s)
            used += n
            i += Character.charCount(cp)
        }
        return sb.append('…').toString()
    }

    fun tabsRecord(id: String, clientName: String, tabs: List<LocalTab>, maxPayloadBytes: Long): JsonObject {
        val entries = tabs.mapNotNull { t ->
            val history = t.urlHistory.filter { it.length <= MAX_URL_LENGTH }.take(5)
            val current = history.firstOrNull() ?: return@mapNotNull null
            if (!isSyncableTabUrl(current)) return@mapNotNull null
            t to buildJsonObject {
                put("title", truncateTitle(t.title))
                put("urlHistory", JsonArray(history.map { JsonPrimitive(it) }))
                put("icon", t.icon?.let { JsonPrimitive(it) } ?: JsonNull)
                put("lastUsed", t.lastUsedMs / 1000)
                if (t.inactive) put("inactive", true)
                if (t.pinned) put("pinned", true)
            }
        }.sortedByDescending { it.first.lastUsedMs }.map { it.second }

        fun build(n: Int) = buildJsonObject {
            put("id", id)
            put("clientName", clientName)
            put("tabs", JsonArray(entries.take(n)))
        }
        val limit = minOf(MAX_TABS_PAYLOAD, maxPayloadBytes)
        if (estimateEncryptedSize(build(entries.size)) <= limit) return build(entries.size)
        var lo = 0
        var hi = entries.size
        while (lo < hi) { // largest n that fits
            val mid = (lo + hi + 1) / 2
            if (estimateEncryptedSize(build(mid)) <= limit) lo = mid else hi = mid - 1
        }
        return build(lo)
    }

    /** Size of the encrypted payload string for a cleartext (AES-CBC padding, base64, envelope). */
    fun estimateEncryptedSize(cleartext: JsonObject): Long {
        val n = cleartext.toString().toByteArray(Charsets.UTF_8).size.toLong()
        val ct = (n / 16 + 1) * 16
        return 4 * ((ct + 2) / 3) + 160
    }

    fun parseTabs(o: JsonObject): Pair<List<RemoteTab>, Map<String, RemoteTabGroup>> {
        val tabs = (o["tabs"] as? JsonArray).orEmpty().mapNotNull { el ->
            val t = el as? JsonObject ?: return@mapNotNull null
            val history = t.strings("urlHistory")
            val url = history.firstOrNull() ?: return@mapNotNull null
            RemoteTab(
                title = t.str("title") ?: "",
                url = url,
                icon = t.str("icon"),
                lastUsed = ((t["lastUsed"] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() ?: it.contentOrNull?.toLongOrNull() } ?: 0) * 1000,
                urlHistory = history,
                inactive = t.bool("inactive") ?: false,
                pinned = t.bool("pinned") ?: false,
                tabGroupId = t.str("tabGroupId")?.takeIf { it.isNotEmpty() },
            )
        }
        val groups = (o["tabGroups"] as? JsonObject).orEmpty().mapNotNull { (k, v) ->
            val g = v as? JsonObject ?: return@mapNotNull null
            k to RemoteTabGroup(g.str("id") ?: k, g.str("name") ?: "", g.str("color") ?: "", g.bool("collapsed") ?: false)
        }.toMap()
        return tabs to groups
    }

    // ---- history (§5.5)

    fun isSyncableHistoryUrl(url: String): Boolean =
        url.length <= MAX_URL_LENGTH && (url.startsWith("http://", true) || url.startsWith("https://", true))

    /** Deterministic 12-char base64url GUID for a URL, so repeated uploads update one record. */
    fun guidForUrl(url: String): String = B64.urlEncode(Crypto.sha256(url.toByteArray(Charsets.UTF_8))).take(12)

    fun parseHistory(id: String, o: JsonObject): RemoteVisit? {
        val url = o.str("histUri") ?: return null
        val visits = visitsOf(o).map { (us, type) -> us / 1000 to type }
        return RemoteVisit(url, o.str("title") ?: "", visits.maxOfOrNull { it.first } ?: 0, id, visits)
    }

    /** (date µs, type 1..9). */
    fun visitsOf(o: JsonObject): List<Pair<Long, Int>> = (o["visits"] as? JsonArray).orEmpty().mapNotNull { el ->
        val v = el as? JsonObject ?: return@mapNotNull null
        val date = (v["date"] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() } ?: return@mapNotNull null
        val type = v.int("type") ?: return@mapNotNull null
        if (type !in 1..9 || date <= 0) null else date to type
    }

    /** Merged history record: visit union by (date, type), newest 20 (§5.5, §7.4). */
    fun historyRecord(id: String, url: String, title: String, localVisitsUs: List<Pair<Long, Int>>, remote: JsonObject?): JsonObject {
        val all = (localVisitsUs + (remote?.let { visitsOf(it) } ?: emptyList())).distinct().sortedByDescending { it.first }.take(20)
        val mergedTitle = title.ifEmpty { remote?.str("title") ?: "" }
        return buildJsonObject {
            remote?.forEach { (k, v) -> if (k !in setOf("id", "histUri", "title", "visits")) put(k, v) } // keep unknown fields
            put("id", id)
            put("histUri", url)
            put("title", mergedTitle)
            put("visits", buildJsonArray {
                all.forEach { (date, type) -> add(buildJsonObject { put("date", date); put("type", type) }) }
            })
        }
    }

    // ---- passwords (§5.6)

    fun parseLogin(id: String, o: JsonObject): RemoteLogin? {
        val hostname = o.str("hostname") ?: return null
        return RemoteLogin(
            id = id,
            hostname = hostname,
            formSubmitURL = o.str("formSubmitURL"),
            httpRealm = o.str("httpRealm"),
            username = o.str("username") ?: "",
            password = o.str("password") ?: return null,
            usernameField = o.str("usernameField") ?: "",
            passwordField = o.str("passwordField") ?: "",
            timeCreated = o.long("timeCreated"),
            timePasswordChanged = o.long("timePasswordChanged"),
            timeLastUsed = o.long("timeLastUsed"),
            timesUsed = o.long("timesUsed"),
        )
    }
}

/** Builds the bookmark tree (§5.4): parent `children` order is authoritative; orphans go to unfiled. */
internal object BookmarkTree {
    private val ROOTS = listOf(BookmarkNode.MENU, BookmarkNode.TOOLBAR, BookmarkNode.UNFILED, BookmarkNode.MOBILE)

    private class Item(
        val id: String,
        val type: BookmarkType,
        val title: String?,
        val url: String?,
        val parentId: String?,
        val childIds: List<String>,
        val dateAdded: Long?,
        val tags: List<String>,
        val keyword: String?,
        val description: String?,
    )

    fun build(records: List<DecryptedRecord>): BookmarkNode {
        val items = LinkedHashMap<String, Item>()
        for (r in records) {
            if (r.deleted || r.id == BookmarkNode.ROOT || r.id == "tags") continue
            val o = r.cleartext
            val type = when (o.str("type")) {
                "bookmark", "microsummary" -> BookmarkType.BOOKMARK
                "query" -> BookmarkType.QUERY
                "folder", "livemark" -> BookmarkType.FOLDER
                "separator" -> BookmarkType.SEPARATOR
                else -> continue
            }
            items[r.id] = Item(
                id = r.id,
                type = type,
                title = if (type == BookmarkType.SEPARATOR) null else o.str("title"),
                url = if (type == BookmarkType.BOOKMARK || type == BookmarkType.QUERY) o.str("bmkUri") else null,
                parentId = o.str("parentid"),
                childIds = if (type == BookmarkType.FOLDER) o.strings("children") else emptyList(),
                dateAdded = (o["dateAdded"] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() ?: it.contentOrNull?.toLongOrNull() },
                tags = o.strings("tags"),
                keyword = o.str("keyword"),
                description = o.str("description"),
            )
        }
        for (root in ROOTS) {
            val existing = items[root]
            if (existing == null || existing.type != BookmarkType.FOLDER) {
                items[root] = Item(root, BookmarkType.FOLDER, existing?.title, null, BookmarkNode.ROOT,
                    existing?.childIds ?: emptyList(), null, emptyList(), null, null)
            }
        }

        // Resolve each item's parent: a folder whose children lists it (preferring the one its parentid names).
        val claimants = HashMap<String, MutableList<String>>()
        for (f in items.values) {
            if (f.type != BookmarkType.FOLDER) continue
            for (c in f.childIds) if (c != f.id && c in items && c !in ROOTS) claimants.getOrPut(c) { mutableListOf() } += f.id
        }
        val parentOf = HashMap<String, String>()
        for (item in items.values) {
            if (item.id in ROOTS) continue
            val claims = claimants[item.id]
            parentOf[item.id] = when {
                claims != null && item.parentId in claims -> item.parentId!!
                claims != null -> claims.first()
                item.parentId != null && items[item.parentId]?.type == BookmarkType.FOLDER && item.parentId != item.id -> item.parentId
                else -> BookmarkNode.UNFILED
            }
        }
        // Ordered children per folder: listed order first, then unlisted items in record order.
        val ordered = HashMap<String, MutableList<String>>()
        for (f in items.values) {
            if (f.type != BookmarkType.FOLDER) continue
            ordered[f.id] = f.childIds.filter { parentOf[it] == f.id }.distinct().toMutableList()
        }
        for ((id, parent) in parentOf) {
            val list = ordered.getOrPut(parent) { mutableListOf() }
            if (id !in list) list += id
        }

        val visited = HashSet<String>()
        fun node(id: String): BookmarkNode? {
            if (!visited.add(id)) return null
            val it = items[id] ?: return null
            val kids = if (it.type == BookmarkType.FOLDER) ordered[id].orEmpty().mapNotNull { c -> node(c) } else emptyList()
            return BookmarkNode(
                guid = it.id, type = it.type, title = it.title, url = it.url,
                parentGuid = if (id in ROOTS) BookmarkNode.ROOT else parentOf[id],
                children = kids, dateAdded = it.dateAdded, tags = it.tags, keyword = it.keyword, description = it.description,
            )
        }
        val rootNodes = ROOTS.mapNotNull { node(it) }.toMutableList()
        // Anything unreachable (cycles) is appended to unfiled.
        val lost = items.keys.toList().mapNotNull { id ->
            if (id in visited) null else node(id)?.copy(parentGuid = BookmarkNode.UNFILED)
        }
        if (lost.isNotEmpty()) {
            val i = rootNodes.indexOfFirst { it.guid == BookmarkNode.UNFILED }
            rootNodes[i] = rootNodes[i].copy(children = rootNodes[i].children + lost)
        }
        return BookmarkNode(BookmarkNode.ROOT, BookmarkType.FOLDER, null, null, null, rootNodes)
    }
}

// ---- small JSON helpers

internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.let { it.intOrNull ?: it.doubleOrNull?.toInt() }
internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.let { it.longOrNull ?: it.doubleOrNull?.toLong() }
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.strings(key: String): List<String> =
    (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull }?.contentOrNull }
