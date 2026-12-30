package app.strata.sync

import app.strata.sync.crypto.EncryptedPayload
import app.strata.sync.crypto.Crypto
import app.strata.sync.crypto.HmacMismatchException
import app.strata.sync.crypto.KeyBundle
import app.strata.sync.crypto.toHex
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient

/**
 * Firefox Sync 1.5 client for the engines Zen uses (§7). Read-mostly: it never writes meta/global, crypto/keys
 * or meta/syncids, and only writes our own clients/tabs records and the history the app hands it. Local engine
 * wipes are delegated to [LocalData.onWipeEngine] before their commands are acknowledged.
 */
class SyncClient(
    private val http: OkHttpClient,
    private val auth: FxaAuth,
    private val options: SyncOptions = SyncOptions(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /**
     * One full sync pass. Never wipes or fresh-starts the server; throws [SyncException.SetupRequired] (with no writes)
     * if meta/global or crypto/keys is missing or unreadable. Other fatal errors: [SyncException.AuthRequired],
     * [SyncException.Backoff], [SyncException.UpgradeRequired], [SyncException.Http], [SyncException.Network].
     * Persist [SyncResult.account] (or [SyncException.account]) after every call.
     */
    suspend fun sync(account: FxaAccount, local: LocalData): SyncResult {
        var acct = account
        val wipedEngines = mutableSetOf<String>()
        for (attempt in 0 until 2) {
            try {
                return SyncPass(http, auth, options, clock, acct, local, wipedEngines).run()
            } catch (e: NodeReassigned) {
                acct = e.account
            }
        }
        throw SyncException.Http(401, null, "Sync storage node changed repeatedly; try again later", acct)
    }

    /** Deletes our own clients and tabs records (the only DELETEs this client issues, §6.7). */
    suspend fun deleteOwnRecords(account: FxaAccount): FxaAccount {
        val id = account.clientId ?: account.deviceId ?: return account
        val s = StorageSession(http, auth, account, clock)
        s.deleteRecord("tabs", id)
        s.deleteRecord("clients", id)
        return s.account
    }

    /** Best effort: removes our records from storage, then destroys the FxA device and refresh token. */
    suspend fun signOut(account: FxaAccount) {
        try {
            deleteOwnRecords(account)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // ignored
        }
        auth.signOut(account)
    }

    companion object {
        /** The history record GUID used for [url] when no other device's record for it is known (§5.5). */
        fun historyGuidForUrl(url: String): String = Records.guidForUrl(url)
    }
}

private class SyncPass(
    http: OkHttpClient,
    private val auth: FxaAuth,
    private val options: SyncOptions,
    private val clock: () -> Long,
    account: FxaAccount,
    private val local: LocalData,
    private val wipedEngines: MutableSet<String>,
) {
    private val s = StorageSession(http, auth, account, clock)
    private val errors = mutableListOf<String>()
    private val status = linkedMapOf<String, EngineStatus>()
    private val clientCommands = mutableListOf<ClientCommand>()
    private val now = clock()
    private val previousClientId = account.clientId
    private lateinit var info: Map<String, String>
    private lateinit var keys: CollectionKeys
    private val enabled = linkedMapOf<String, String>() // engine -> syncId
    private var forceOwnUpload = false
    private var limits: ServerLimits? = null

    private var clientRecords: List<DecryptedRecord> = emptyList()
    private var tabRecords: Map<String, DecryptedRecord> = emptyMap()
    private var bookmarks: BookmarkNode? = null
    private val remoteHistory = mutableListOf<RemoteVisit>()
    /** History records deleted on other devices → when (server time, ms). */
    private val deletedHistory = linkedMapOf<String, Long>()
    private val uploadedHistory = mutableListOf<Long>()
    private var passwords: List<RemoteLogin>? = null
    private var zenSpaces: ZenSpaces? = null
    /** Server time our history download is complete up to (XIUS equal to it makes advancing lastSync safe). */
    private var historyDownloadedTo: String? = null

    private val myId: String? get() = s.account.deviceId

    /**
     * The download cursors this pass started with. What the pass downloads reaches the app only in its [SyncResult]:
     * one that ends early puts them back, or everything downloaded until then would never come again.
     */
    private val cursorsBefore = HashMap<String, String?>()

    private fun restoreCursors() = s.updateState { st ->
        st.copy(engines = st.engines.mapValues { (name, e) -> if (name in cursorsBefore) e.copy(lastSync = cursorsBefore[name]) else e })
    }

    suspend fun run(): SyncResult = try {
        runInner()
    } catch (e: SyncException) {
        restoreCursors()
        if (e is SyncException.Backoff) s.updateState { it.copy(backoffUntilMs = maxOf(it.backoffUntilMs, e.untilMs)) }
        throw e.withAccount(s.account)
    } catch (e: java.io.IOException) {
        restoreCursors()
        throw SyncException.Network("Network error: ${e.message ?: e.javaClass.simpleName}", e, s.account)
    }

    private suspend fun runInner(): SyncResult {
        val backoff = s.account.sync.backoffUntilMs
        if (!options.ignoreBackoff && backoff > now) {
            throw SyncException.Backoff(backoff, "Server asked us to wait ${(backoff - now) / 1000}s before syncing")
        }
        s.ensureToken()
        if (s.nodeReassigned) forceOwnUpload = true

        // §7.2 steps 2-5: everything below is read-only until the engine plan is settled.
        info = s.infoCollections()
        if (info["meta"] == null || info["crypto"] == null) {
            throw SyncException.SetupRequired(
                "Sync has not been set up on this account yet (no meta/global or crypto/keys). Open Zen, sync once, then try again.",
            )
        }
        val meta = loadMetaGlobal()
        loadKeys()
        planEngines(meta)
        // Clients and tabs are read in full by every pass, whatever their cursor.
        s.account.sync.engines.forEach { (name, e) -> if (name != "clients" && name != "tabs") cursorsBefore[name] = e.lastSync }

        // §7.2 step 6.
        ensureDevice()

        val requested = requestedEngines()
        if ("clients" in requested) engine("clients") { syncClients() }
        if ("tabs" in requested && "tabs" !in wipedEngines) engine("tabs") { syncTabs() }
        if ("bookmarks" in requested && "bookmarks" !in wipedEngines) engine("bookmarks") { syncBookmarks() }
        if ("history" in requested && "history" !in wipedEngines) engine("history") { syncHistory() }
        if ("passwords" in requested && "passwords" !in wipedEngines) engine("passwords") { syncPasswords() }
        if ("spaces" in requested && "spaces" !in wipedEngines) engine("spaces") { syncSpaces() }
        if ("tabs" !in requested) removeOwnTabs()

        cleanUpOldOwnRecords()
        s.updateState { it.copy(lastSyncedAtMs = now) }
        if (myId != null) s.account = s.account.copy(clientId = myId)

        return SyncResult(
            account = s.account,
            remoteClients = buildRemoteClients(),
            bookmarks = bookmarks,
            remoteHistory = remoteHistory.toList(),
            uploadedHistoryIds = uploadedHistory.toList(),
            zenSpaces = zenSpaces,
            errors = errors.toList(),
            engineStatus = status.toMap(),
            passwords = passwords,
            deletedHistoryIds = deletedHistory.keys.toList(),
            deletedHistoryAtMs = deletedHistory.toMap(),
            clientCommands = clientCommands.toList(),
            wipedEngines = wipedEngines.toSet(),
        )
    }

    private fun requestedEngines(): Set<String> = buildSet {
        local.engines.map { it.lowercase() }.filter { it in ENGINE_VERSIONS }.forEach { add(it) }
        if ("tabs" in this) add("clients")
    }

    // ------------------------------------------------------------------------------------- meta + keys

    private suspend fun loadMetaGlobal(): MetaGlobal {
        val st = s.account.sync
        var payload = st.metaGlobalPayload
        if (payload == null || st.metaGlobalModified != info["meta"]) {
            val bso = s.getRecord("meta", "global") ?: throw SyncException.SetupRequired(
                "meta/global is missing. Open Zen to finish setting up Sync.",
            )
            payload = bso.payload
        }
        val meta = MetaGlobal.parse(payload) ?: throw SyncException.SetupRequired("meta/global is unreadable. Open Zen to repair Sync.")
        when {
            meta.storageVersion == null || meta.syncId.isNullOrEmpty() ->
                throw SyncException.SetupRequired("meta/global is incomplete. Open Zen to repair Sync.")
            meta.storageVersion > STORAGE_VERSION ->
                throw SyncException.UpgradeRequired("The server uses Sync storage version ${meta.storageVersion}; update Strata.")
            meta.storageVersion < STORAGE_VERSION ->
                throw SyncException.SetupRequired("The server uses an old Sync storage version. Open Zen to upgrade Sync.")
        }
        val previous = st.globalSyncId
        if (previous != null && previous != meta.syncId) {
            // Global syncID changed (someone fresh-started): reset all local state, keep server data (§4.6).
            s.updateState { it.copy(engines = emptyMap(), cryptoKeys = null, cryptoKeysModified = null, lastTabsDigest = null) }
            forceOwnUpload = true
        }
        s.updateState { it.copy(globalSyncId = meta.syncId, metaGlobalPayload = payload, metaGlobalModified = info["meta"]) }
        return meta
    }

    private suspend fun loadKeys() {
        val st = s.account.sync
        val cached = st.cryptoKeys
        if (cached != null && st.cryptoKeysModified == info["crypto"]) {
            keys = CollectionKeys.fromCached(cached)
            return
        }
        val bso = s.getRecord("crypto", "keys")
            ?: throw SyncException.SetupRequired("crypto/keys is missing. Open Zen to finish setting up Sync.")
        val clear = try {
            s.account.syncKey.bundle.decrypt(EncryptedPayload.fromJson(bso.payload))
        } catch (e: HmacMismatchException) {
            throw SyncException.AuthRequired(
                "crypto/keys cannot be decrypted with this account's Sync key (the keys were reset). Sign in again.",
                e,
            )
        } catch (e: Exception) {
            throw SyncException.SetupRequired("crypto/keys is unreadable (${e.message}). Open Zen to repair Sync.")
        }
        val parsed = try {
            CollectionKeys.parseCleartext(clear)
        } catch (e: Exception) {
            throw SyncException.SetupRequired("crypto/keys is malformed (${e.message}). Open Zen to repair Sync.")
        }
        keys = CollectionKeys.fromCached(parsed)
        s.updateState { it.copy(cryptoKeys = parsed, cryptoKeysModified = info["crypto"]) }
    }

    /** §4.6 rules 2-4: enabled iff an entry exists (or is adoptable), versions match and it is not declined. */
    private suspend fun planEngines(meta: MetaGlobal) {
        var syncIds: SyncIds? = null
        var syncIdsLoaded = false
        for (name in ENGINE_VERSIONS.keys) {
            if (name !in requestedEngines()) continue
            var entry = meta.engines[name]
            if (entry == null) {
                if (!syncIdsLoaded) {
                    syncIdsLoaded = true
                    syncIds = s.getRecord("meta", "syncids")?.let { SyncIds.parse(it.payload) }
                    if (syncIds?.version != null && syncIds.version!! > 1) {
                        throw SyncException.UpgradeRequired("meta/syncids version ${syncIds.version} is newer than this client.")
                    }
                }
                entry = syncIds?.adoptable(name, meta.syncId)
            }
            when {
                entry == null -> {
                    status[name] = EngineStatus.NOT_ON_SERVER
                    if (name == "clients" || name == "tabs") errors += "$name: not enabled in meta/global; open Zen and sync once"
                }
                name in meta.declined -> status[name] = EngineStatus.DECLINED
                entry.version != ENGINE_VERSIONS[name] -> {
                    status[name] = EngineStatus.VERSION_MISMATCH
                    errors += "$name: server engine version ${entry.version}, we speak ${ENGINE_VERSIONS[name]}"
                }
                else -> {
                    enabled[name] = entry.syncId
                    val saved = s.account.sync.engines[name]
                    if (saved?.syncId != entry.syncId) {
                        // Engine syncID changed: drop lastSync, re-download, re-upload our own records.
                        s.updateState { it.copy(engines = it.engines + (name to EngineSyncState(entry.syncId, null))) }
                        if (saved != null) forceOwnUpload = true
                        if (name == "tabs") s.updateState { it.copy(lastTabsDigest = null) }
                    }
                }
            }
        }
    }

    private suspend fun ensureDevice() {
        val a = s.account
        val wantClose = options.advertiseCloseTabs
        val needs = a.deviceId == null || a.deviceName != local.deviceName || a.deviceType != local.deviceType ||
            a.commandKeys?.kidHex != a.syncKey.kidHex || (CLOSE_TABS_COMMAND in a.registeredCommands) != wantClose
        if (!needs) return
        try {
            s.account = auth.registerOrUpdateDevice(a, local.deviceName, local.deviceType, wantClose)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncException.AuthRequired) {
            throw e
        } catch (e: Exception) {
            errors += "device registration failed: ${e.message}"
        }
    }

    // ------------------------------------------------------------------------------------- engines

    private suspend fun engine(name: String, block: suspend () -> Unit) {
        if (name !in enabled) return
        try {
            block()
            status.putIfAbsent(name, EngineStatus.SYNCED)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NodeReassigned) {
            throw e
        } catch (e: SyncException.AuthRequired) {
            throw e
        } catch (e: SyncException.Backoff) {
            throw e
        } catch (e: SyncException.UpgradeRequired) {
            throw e
        } catch (e: SyncException.WipeFailed) {
            throw e
        } catch (e: java.io.IOException) {
            // The connection dropped: end the pass (as a Network error, keeping what it got) rather than have every
            // engine after this one wait out its own timeouts and the pass then report itself as synced.
            throw e
        } catch (e: Exception) {
            status[name] = EngineStatus.FAILED
            errors += "$name: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun setLastSync(name: String, ts: String?) {
        if (ts == null) return
        s.updateState { st ->
            val cur = st.engines[name] ?: EngineSyncState(enabled[name], null)
            st.copy(engines = st.engines + (name to cur.copy(lastSync = ServerTs.max(cur.lastSync, ts))))
        }
    }

    private fun resetEngine(name: String?) {
        s.updateState { st ->
            st.copy(engines = st.engines.mapValues { (k, v) -> if (name == null || k == name) v.copy(lastSync = null) else v })
        }
        // The command is about to be taken off our record on the server: it holds even if this pass ends early.
        cursorsBefore.keys.filter { name == null || it == name }.forEach { cursorsBefore[it] = null }
        if (name == null || name == "tabs") s.updateState { it.copy(lastTabsDigest = null) }
    }

    private fun decryptAll(collection: String, bsos: List<IncomingBso>, key: KeyBundle): List<DecryptedRecord> {
        var bad = 0
        var firstError: String? = null
        val out = bsos.mapNotNull { bso ->
            try {
                val obj = SyncJson.parseToJsonElement(key.decrypt(EncryptedPayload.fromJson(bso.payload))) as? JsonObject
                    ?: throw IllegalArgumentException("cleartext is not an object")
                val id = obj.str("id")
                if (id != null && id != bso.id) throw IllegalArgumentException("record id mismatch")
                DecryptedRecord(bso.id, bso.modified, obj)
            } catch (e: Exception) {
                bad++
                if (firstError == null) firstError = "${bso.id}: ${e.message ?: e.javaClass.simpleName}"
                null
            }
        }
        if (bad > 0) errors += "$collection: skipped $bad undecryptable record(s) (first: $firstError)"
        return out
    }

    private suspend fun limits(): ServerLimits = limits ?: s.configuration().also { limits = it }

    private suspend fun syncClients() {
        val key = keys.forCollection("clients")
        for (attempt in 0 until 3) {
            val fetch = s.getCollection("clients", pageSize = 1000)
            clientRecords = decryptAll("clients", fetch.records, key).filter { !it.deleted }
            setLastSync("clients", info["clients"])
            val id = myId ?: return
            val own = clientRecords.firstOrNull { it.id == id }

            // Commands addressed to us (§5.2).
            val handled = mutableListOf<ClientCommand>()
            val kept = mutableListOf<JsonElement>()
            (own?.cleartext?.get("commands") as? JsonArray).orEmpty().forEach { el ->
                val c = el as? JsonObject
                val name = c?.str("command")
                val args = (c?.get("args") as? JsonArray).orEmpty().map { (it as? JsonPrimitive)?.contentOrNull }
                val cmd = name?.let { ClientCommand(it, args, c.str("flowID")) }
                when {
                    cmd == null -> kept += el
                    name == "resetAll" && args.isEmpty() -> { resetEngine(null); handled += cmd }
                    name == "resetEngine" && args.size == 1 && args[0] != null -> { resetEngine(args[0]); handled += cmd }
                    name == "wipeEngine" && args.size == 1 && args[0] != null -> {
                        val engineName = args[0]!!
                        if (engineName !in ENGINE_VERSIONS) {
                            kept += el // A newer client may understand this engine; leave its command intact.
                        } else {
                            // Never upload pre-wipe data or acknowledge a known engine whose local wipe failed.
                            val wiped = try { local.onWipeEngine(engineName) } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                throw SyncException.WipeFailed("Could not wipe local $engineName data; the command was kept", e)
                            }
                            if (!wiped) throw SyncException.WipeFailed("Could not wipe local $engineName data; the command was kept")
                            resetEngine(engineName)
                            wipedEngines += engineName
                            handled += cmd
                        }
                    }
                    name == "logout" && args.isEmpty() -> handled += cmd
                    else -> kept += el
                }
            }
            val desired = Records.clientRecord(id, local.deviceName, local.deviceType, local.clientInfo, kept)
            val due = own == null || own.cleartext != desired || handled.isNotEmpty() || forceOwnUpload ||
                now - s.account.sync.lastClientsUploadMs >= options.clientsRefreshMs
            if (!due) {
                clientCommands += handled.filter { it.command == "wipeEngine" || it.command == "logout" }
                return
            }
            val bso = OutgoingBso(id, key.encryptToJson(desired.toString()), ttl = Records.CLIENTS_TTL)
            val out = try {
                s.upload("clients", listOf(bso), fetch.lastModified ?: info["clients"] ?: "0", limits())
            } catch (e: PreconditionFailed) {
                continue
            }
            if (id !in out.success) throw IllegalStateException("server rejected our clients record: ${out.failed[id]}")
            clientCommands += handled.filter { it.command == "wipeEngine" || it.command == "logout" }
            s.updateState { it.copy(lastClientsUploadMs = now) }
            setLastSync("clients", out.modified)
            return
        }
        throw IllegalStateException("clients collection kept changing (412)")
    }

    private suspend fun syncTabs() {
        val key = keys.forCollection("tabs")
        for (attempt in 0 until 3) {
            val fetch = s.getCollection("tabs", pageSize = 1000)
            val records = decryptAll("tabs", fetch.records, key).filter { !it.deleted }
            tabRecords = records.associateBy { it.id }
            setLastSync("tabs", info["tabs"])
            val id = myId ?: return
            if ("clients" !in enabled) return // without a clients record Zen cannot show our tabs
            val record = Records.tabsRecord(id, local.deviceName, local.openTabs, limits().maxRecordPayloadBytes)
            val digest = Crypto.sha256(record.toString().toByteArray(Charsets.UTF_8)).toHex()
            val st = s.account.sync
            val due = id !in tabRecords || digest != st.lastTabsDigest || forceOwnUpload ||
                now - st.lastTabsUploadMs >= options.tabsRefreshMs
            if (!due) return
            val bso = OutgoingBso(id, key.encryptToJson(record.toString()), ttl = Records.TABS_TTL)
            val out = try {
                s.upload("tabs", listOf(bso), fetch.lastModified ?: info["tabs"] ?: "0", limits())
            } catch (e: PreconditionFailed) {
                continue
            }
            if (id !in out.success) throw IllegalStateException("server rejected our tabs record: ${out.failed[id]}")
            s.updateState { it.copy(lastTabsDigest = digest, lastTabsUploadMs = now) }
            setLastSync("tabs", out.modified)
            return
        }
        throw IllegalStateException("tabs collection kept changing (412)")
    }

    /** True if [collection] must be downloaded in full this pass. */
    private fun changed(collection: String): Boolean {
        if (local.forceFullDownload || collection in local.forceDownload) return true
        val last = s.account.sync.engines[collection]?.lastSync ?: return true
        return ServerTs.isNewer(info[collection], last)
    }

    private suspend fun syncBookmarks() {
        if (info["bookmarks"] == null) {
            bookmarks = BookmarkTree.build(emptyList())
            return
        }
        if (!changed("bookmarks")) {
            status["bookmarks"] = EngineStatus.UNCHANGED
            return
        }
        val fetch = s.getCollection("bookmarks", pageSize = 1000)
        bookmarks = BookmarkTree.build(decryptAll("bookmarks", fetch.records, keys.forCollection("bookmarks")))
        setLastSync("bookmarks", info["bookmarks"])
    }

    private suspend fun syncHistory() {
        val key = keys.forCollection("history")
        val serverTs = info["history"]
        if (serverTs != null) {
            val since = local.historySince?.let { ServerTs.fromMs(it) }
            val again = local.forceFullDownload || "history" in local.forceDownload
            // Where the last download ended, however long ago: deletions and pages from then on are all wanted.
            val newer = s.account.sync.engines["history"]?.lastSync.takeIf { !again } ?: since
            historyDownloadedTo = serverTs
            if (newer == null || ServerTs.isNewer(serverTs, newer)) {
                val fetch = s.getCollection("history", newer = newer, sort = "newest", limit = options.maxHistoryDownload)
                for (r in decryptAll("history", fetch.records, key)) {
                    if (r.deleted) deletedHistory[r.id] = ServerTs.toMs(r.modified) ?: now else Records.parseHistory(r.id, r.cleartext)?.let { remoteHistory += it }
                }
                historyDownloadedTo = fetch.lastModified ?: serverTs
            }
            setLastSync("history", serverTs)
        }
        if (local.historyToUpload.isNotEmpty()) uploadHistory(key)
    }

    private suspend fun uploadHistory(key: KeyBundle) {
        // The GUID other devices use for a URL; one derived from the URL is only a record we wrote ourselves.
        val guidByUrl = HashMap<String, String>()
        for (r in remoteHistory) if (guidByUrl[r.url].let { it == null || it == Records.guidForUrl(r.url) }) guidByUrl[r.url] = r.id
        // Group local entries by GUID (several local rows for one URL become one record).
        val byGuid = LinkedHashMap<String, MutableList<LocalVisit>>()
        for (v in local.historyToUpload) {
            if (!Records.isSyncableHistoryUrl(v.url) || v.visits.isEmpty()) {
                uploadedHistory += v.localId // nothing to upload, ever: report as done
                continue
            }
            val guid = v.guid ?: guidByUrl[v.url] ?: Records.guidForUrl(v.url)
            byGuid.getOrPut(guid) { mutableListOf() } += v
        }
        if (byGuid.isEmpty()) return
        for (attempt in 0 until 3) {
            // Read-modify-write: merge with what the server holds so other devices' visits are not dropped.
            val existing = HashMap<String, JsonObject>()
            // Pages deleted on another device (tombstones) → when: only visits made here since bring them back.
            val deletedAt = HashMap<String, Long>()
            var xius: String? = null
            for (chunk in byGuid.keys.chunked(100)) {
                val fetch = s.getCollection("history", ids = chunk)
                if (xius == null) xius = fetch.lastModified
                for (r in decryptAll("history", fetch.records, key)) {
                    if (r.deleted) deletedAt[r.id] = ServerTs.toMs(r.modified) ?: now else existing[r.id] = r.cleartext
                }
            }
            // The app drops the visits from before the deletion too, so a later upload can't merge them back in.
            deletedAt.forEach { (guid, at) -> deletedHistory.putIfAbsent(guid, at) }
            val stayDeleted = mutableListOf<Long>()
            val bsos = byGuid.mapNotNull { (guid, rows) ->
                val first = rows.first()
                val after = deletedAt[guid] ?: Long.MIN_VALUE
                val visitsUs = rows.flatMap { r -> r.visits.filter { it.first > after }.map { (ms, type) -> ms * 1000 to type } }.filter { it.second in 1..9 }
                if (guid in deletedAt && visitsUs.isEmpty()) {
                    stayDeleted += rows.map { it.localId } // not visited here since it was deleted: nothing to upload
                    return@mapNotNull null
                }
                val remote = existing[guid]
                if (remote != null && remote.str("histUri") != first.url) {
                    errors += "history: $guid already belongs to another URL; not overwriting it"
                    return@mapNotNull null
                }
                val record = Records.historyRecord(guid, first.url, rows.firstNotNullOfOrNull { it.title.ifEmpty { null } } ?: "", visitsUs, remote)
                val visitCount = (record["visits"] as? JsonArray)?.size ?: 0
                OutgoingBso(guid, key.encryptToJson(record.toString()), sortindex = visitCount * 100, ttl = Records.HISTORY_TTL)
            }
            if (bsos.isEmpty()) {
                uploadedHistory += stayDeleted
                return
            }
            val out = try {
                s.upload("history", bsos, xius ?: info["history"] ?: "0", limits())
            } catch (e: PreconditionFailed) {
                continue
            }
            uploadedHistory += stayDeleted
            byGuid.forEach { (guid, rows) -> if (guid in out.success) uploadedHistory += rows.map { it.localId } }
            if (out.failed.isNotEmpty()) errors += "history: ${out.failed.size} record(s) rejected by the server"
            // Only skip past our own upload if nobody else could have written since our download (§7.2 step 13).
            val usedXius = xius ?: info["history"]
            if (usedXius != null && ServerTs.toMs(usedXius) == ServerTs.toMs(historyDownloadedTo)) setLastSync("history", out.modified)
            return
        }
        throw IllegalStateException("history collection kept changing (412)")
    }

    private suspend fun syncPasswords() {
        if (info["passwords"] == null) {
            passwords = emptyList()
            return
        }
        if (!changed("passwords")) {
            status["passwords"] = EngineStatus.UNCHANGED
            return
        }
        val fetch = s.getCollection("passwords", pageSize = 1000)
        passwords = decryptAll("passwords", fetch.records, keys.forCollection("passwords"))
            .filter { !it.deleted }.mapNotNull { Records.parseLogin(it.id, it.cleartext) }
        setLastSync("passwords", info["passwords"])
    }

    private suspend fun syncSpaces() {
        val key = keys.forCollection(ZenSpaces.COLLECTION)
        if (info[ZenSpaces.COLLECTION] == null) {
            status["spaces"] = EngineStatus.NOT_ON_SERVER
        } else if (!changed(ZenSpaces.COLLECTION)) {
            status["spaces"] = EngineStatus.UNCHANGED
        } else {
            val fetch = s.getCollection(ZenSpaces.COLLECTION, pageSize = 1000)
            zenSpaces = ZenSpaces.fromRecords(decryptAll("spaces", fetch.records, key).map { it.cleartext })
            setLastSync("spaces", info[ZenSpaces.COLLECTION])
        }
        if (options.enableZenSpacesWrites && local.zenSpacesToUpload.isNotEmpty()) {
            // Experimental and off by default (§5.8 "Writing to spaces").
            val bsos = local.zenSpacesToUpload.mapNotNull { r ->
                val id = r.str("id") ?: return@mapNotNull null
                OutgoingBso(id, key.encryptToJson(r.toString()))
            }
            val out = s.upload(ZenSpaces.COLLECTION, bsos, info[ZenSpaces.COLLECTION] ?: "0", limits())
            setLastSync("spaces", out.modified)
        }
    }

    // ------------------------------------------------------------------------------------- results

    private fun buildRemoteClients(): List<RemoteClient> {
        val me = myId
        val oldMe = previousClientId
        val serverNow = s.serverNowMs()
        val clients = clientRecords.filter { it.id != me && it.id != oldMe }.mapNotNull { r ->
            val o = r.cleartext
            val tabsRecord = tabRecords[r.id]
            val (tabs, groups) = tabsRecord?.let { Records.parseTabs(it.cleartext) } ?: (emptyList<RemoteTab>() to emptyMap())
            val modified = ServerTs.toMs(r.modified) ?: 0
            RemoteClient(
                id = r.id,
                name = o.str("name") ?: return@mapNotNull null,
                type = o.str("type") ?: "desktop",
                fxaDeviceId = o.str("fxaDeviceId"),
                lastModified = modified,
                tabs = tabs.sortedByDescending { it.lastUsed },
                formFactor = o.str("formfactor"),
                os = o.str("os"),
                application = o.str("application"),
                tabGroups = groups,
                isStale = serverNow - modified > 7L * 24 * 3600 * 1000,
            )
        }
        // Desktop shows one client per FxA device: keep the most recently modified record.
        val deduped = clients.groupBy { it.fxaDeviceId ?: "id:${it.id}" }.values.map { g -> g.maxBy { it.lastModified } }
        return deduped.sortedByDescending { it.lastModified }
    }

    /** Open tabs turned off: take our tabs record down, or Zen keeps listing the tabs open back then for months. */
    private suspend fun removeOwnTabs() {
        val id = myId ?: return
        if (s.account.sync.lastTabsUploadMs == 0L) return // none up (or already taken down)
        try {
            s.deleteRecord("tabs", id)
            s.updateState { it.copy(lastTabsDigest = null, lastTabsUploadMs = 0) }
        } catch (e: SyncException.Http) {
            errors += "tabs: could not remove our open tabs: ${e.message}"
        }
    }

    /** If our device id changed (e.g. re-registration), delete the records we wrote under the old id. */
    private suspend fun cleanUpOldOwnRecords() {
        val old = previousClientId ?: return
        val me = myId ?: return
        if (old == me) return
        try {
            if ("tabs" in enabled) s.deleteRecord("tabs", old)
            if ("clients" in enabled) s.deleteRecord("clients", old)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            errors += "could not delete our old records: ${e.message}"
        }
    }
}

private fun SyncException.withAccount(a: FxaAccount): SyncException = when (this) {
    is SyncException.AuthRequired -> SyncException.AuthRequired(message ?: "", cause, a)
    is SyncException.SetupRequired -> SyncException.SetupRequired(message ?: "", a)
    is SyncException.UpgradeRequired -> SyncException.UpgradeRequired(message ?: "", a)
    is SyncException.Backoff -> SyncException.Backoff(untilMs, message ?: "", a)
    is SyncException.Http -> SyncException.Http(status, errno, message ?: "", a)
    is SyncException.Network -> SyncException.Network(message ?: "", cause, a)
    is SyncException.WipeFailed -> SyncException.WipeFailed(message ?: "", cause, a)
    is SyncException.SignInFailed -> this
}
