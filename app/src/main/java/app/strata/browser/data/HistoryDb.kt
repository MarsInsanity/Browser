package app.strata.browser.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import app.strata.browser.model.Tab
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import java.util.concurrent.Executors

data class HistoryItem(
    val id: Long, val url: String, val title: String, val visits: Int, val lastVisit: Long,
    /** The Firefox Sync record GUID other devices use for this page, once one has been seen. */
    val syncGuid: String? = null,
)

data class ArchivedTab(
    val id: String,
    val storageId: String,
    val spaceId: String,
    val url: String,
    val title: String,
    val closedAt: Long,
    val tab: Tab?,
)

data class SitePermission(val host: String, val key: String, val value: String)

/**
 * History, Archive and per-site settings, partitioned by a Space's storage id so Sub-Spaces
 * share them and separate Spaces never see each other's data.
 */
class HistoryDb(context: Context) : SQLiteOpenHelper(context, "strata.db", null, 4) {
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "strata-db").apply { priority = Thread.MIN_PRIORITY } }

    /** How many writes failed so far (the storage is full, a damaged database). */
    @Volatile var failedWrites = 0
        private set

    /**
     * Queues a change. One that fails is logged and dropped: thrown on this thread it would close the app, over
     * one history row, at every page while the storage is full.
     */
    private fun write(block: () -> Unit) = writer.execute {
        try {
            block()
        } catch (e: RuntimeException) { // SQLiteException, or IllegalStateException once a damaged database was closed
            failedWrites++
            Log.w("HistoryDb", "Write failed", e)
        }
    }

    /** Waits for the writes queued so far; not on the main thread (except in tests). */
    fun awaitWrites() { writer.submit {}.get() }
    private val json = Json { ignoreUnknownKeys = true }

    /** Bumped on every archive write so screens can refresh. */
    private val _archiveVersion = MutableStateFlow(0)
    val archiveVersion: StateFlow<Int> = _archiveVersion

    private val _historyVersion = MutableStateFlow(0)
    val historyVersion: StateFlow<Int> = _historyVersion

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE history(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                storage_id TEXT NOT NULL, url TEXT NOT NULL, title TEXT NOT NULL DEFAULT '',
                visits INTEGER NOT NULL DEFAULT 1, last_visit INTEGER NOT NULL, typed INTEGER NOT NULL DEFAULT 0,
                synced INTEGER NOT NULL DEFAULT 0, sync_guid TEXT, UNIQUE(storage_id, url))""",
        )
        db.execSQL("CREATE INDEX history_recent ON history(storage_id, last_visit DESC)")
        db.execSQL(
            """CREATE TABLE visits(history_id INTEGER NOT NULL, time INTEGER NOT NULL, transition INTEGER NOT NULL DEFAULT 1)""",
        )
        db.execSQL("CREATE INDEX visits_by_history ON visits(history_id, time DESC)")
        db.execSQL(
            """CREATE TABLE archive(
                id TEXT PRIMARY KEY, storage_id TEXT NOT NULL, space_id TEXT NOT NULL, url TEXT NOT NULL,
                title TEXT NOT NULL DEFAULT '', closed_at INTEGER NOT NULL, tab_json TEXT)""",
        )
        db.execSQL("CREATE INDEX archive_recent ON archive(space_id, closed_at DESC)")
        db.execSQL(
            """CREATE TABLE site_settings(
                storage_id TEXT NOT NULL, host TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL,
                PRIMARY KEY(storage_id, host, key))""",
        )
        db.execSQL(
            """CREATE TABLE downloads(
                id INTEGER PRIMARY KEY, url TEXT NOT NULL, file_name TEXT NOT NULL, mime TEXT,
                created_at INTEGER NOT NULL, storage_id TEXT)""",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 3) {
            listOf("history", "visits", "archive", "site_settings", "downloads").forEach { db.execSQL("DROP TABLE IF EXISTS $it") }
            onCreate(db)
        } else if (oldVersion < 4) {
            db.execSQL("ALTER TABLE history ADD COLUMN sync_guid TEXT")
        }
    }

    // ---- History --------------------------------------------------------------------------

    fun recordVisit(storageId: String, url: String, title: String, transition: Int = 1) {
        if (url.startsWith("about:") || url.startsWith("data:") || url.startsWith("javascript:")) return
        write {
            val db = writableDatabase
            val now = System.currentTimeMillis()
            db.beginTransaction()
            try {
                val id: Long = db.rawQuery("SELECT id FROM history WHERE storage_id=? AND url=?", arrayOf(storageId, url)).use { c ->
                    if (c.moveToFirst()) c.getLong(0) else -1L
                }
                val rowId = if (id >= 0) {
                    db.execSQL(
                        "UPDATE history SET visits=visits+1, last_visit=?, title=CASE WHEN ?='' THEN title ELSE ? END, synced=0 WHERE id=?",
                        arrayOf<Any>(now, title, title, id),
                    )
                    id
                } else {
                    db.insertOrThrow("history", null, ContentValues().apply {
                        put("storage_id", storageId); put("url", url); put("title", title); put("last_visit", now)
                    })
                }
                db.insertOrThrow("visits", null, ContentValues().apply { put("history_id", rowId); put("time", now); put("transition", transition) })
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            _historyVersion.value++
        }
    }

    fun updateTitle(storageId: String, url: String, title: String) {
        if (title.isBlank()) return
        write {
            writableDatabase.execSQL("UPDATE history SET title=? WHERE storage_id=? AND url=?", arrayOf(title, storageId, url))
        }
    }

    /** Frecency-ish search used by the command palette. Safe to call off the main thread. */
    fun search(storageId: String, query: String, limit: Int = 8): List<HistoryItem> {
        val q = "%" + query.replace("%", "\\%").replace("_", "\\_") + "%"
        return readableDatabase.rawQuery(
            """SELECT id, url, title, visits, last_visit FROM history
               WHERE storage_id=? AND (url LIKE ? ESCAPE '\' OR title LIKE ? ESCAPE '\')
               ORDER BY (visits * 3 + typed * 10) + (last_visit / 86400000.0) DESC LIMIT ?""",
            arrayOf(storageId, q, q, limit.toString()),
        ).use { c ->
            buildList { while (c.moveToNext()) add(HistoryItem(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4))) }
        }
    }

    fun recent(storageId: String, limit: Int = 200, offset: Int = 0, query: String? = null): List<HistoryItem> {
        if (!query.isNullOrBlank()) return search(storageId, query, limit)
        return readableDatabase.rawQuery(
            "SELECT id, url, title, visits, last_visit FROM history WHERE storage_id=? ORDER BY last_visit DESC LIMIT ? OFFSET ?",
            arrayOf(storageId, limit.toString(), offset.toString()),
        ).use { c ->
            buildList { while (c.moveToNext()) add(HistoryItem(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4))) }
        }
    }

    fun deleteHistory(storageId: String, id: Long) = write {
        writableDatabase.delete("visits", "history_id=?", arrayOf(id.toString()))
        writableDatabase.delete("history", "storage_id=? AND id=?", arrayOf(storageId, id.toString()))
        _historyVersion.value++
    }

    fun clearHistory(storageId: String, sinceMs: Long = 0) = write {
        val db = writableDatabase
        db.execSQL("DELETE FROM visits WHERE history_id IN (SELECT id FROM history WHERE storage_id=? AND last_visit>=?)", arrayOf<Any>(storageId, sinceMs))
        db.delete("history", "storage_id=? AND last_visit>=?", arrayOf(storageId, sinceMs.toString()))
        _historyVersion.value++
    }

    fun clearHistoryOlderThan(storageId: String, beforeMs: Long) = write {
        val db = writableDatabase
        db.execSQL("DELETE FROM visits WHERE history_id IN (SELECT id FROM history WHERE storage_id=? AND last_visit<?)", arrayOf<Any>(storageId, beforeMs))
        db.delete("history", "storage_id=? AND last_visit<?", arrayOf(storageId, beforeMs.toString()))
        _historyVersion.value++
    }

    /** Unsynced history rows with their recent visits, for the Firefox Sync history engine. */
    fun unsyncedHistory(storageId: String, limit: Int = 500): List<Pair<HistoryItem, List<Pair<Long, Int>>>> =
        readableDatabase.rawQuery(
            "SELECT id, url, title, visits, last_visit, sync_guid FROM history WHERE storage_id=? AND synced=0 ORDER BY last_visit DESC LIMIT ?",
            arrayOf(storageId, limit.toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val item = HistoryItem(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3), c.getLong(4), c.getString(5))
                    val visits = readableDatabase.rawQuery(
                        "SELECT time, transition FROM visits WHERE history_id=? ORDER BY time DESC LIMIT 20", arrayOf(item.id.toString()),
                    ).use { v -> buildList { while (v.moveToNext()) add(v.getLong(0) to v.getInt(1)) } }
                    add(item to visits)
                }
            }
        }

    /**
     * Marks uploaded rows (id → visit count when they were read) as synced. A row visited again since it was read
     * stays unsynced, so that visit goes up in the next pass instead of being lost.
     */
    fun markSynced(uploaded: Map<Long, Int>) = write {
        if (uploaded.isEmpty()) return@write
        val db = writableDatabase
        db.beginTransaction()
        try {
            for ((id, visits) in uploaded) db.execSQL("UPDATE history SET synced=1 WHERE id=? AND visits=?", arrayOf<Any>(id, visits))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Merges a remote visit (from Firefox Sync) without marking it for re-upload. [guid] is the record's GUID: kept,
     * so this page's visits from here go into that record rather than a second one for the same page.
     */
    fun mergeRemoteVisit(storageId: String, url: String, title: String, time: Long, guid: String? = null) = write {
        val db = writableDatabase
        val id: Long = db.rawQuery("SELECT id FROM history WHERE storage_id=? AND url=?", arrayOf(storageId, url)).use { c ->
            if (c.moveToFirst()) c.getLong(0) else -1L
        }
        if (id >= 0) {
            db.execSQL("UPDATE history SET last_visit=MAX(last_visit, ?), title=CASE WHEN title='' THEN ? ELSE title END WHERE id=?", arrayOf<Any>(time, title, id))
            if (guid != null) db.execSQL("UPDATE history SET sync_guid=? WHERE id=?", arrayOf<Any>(guid, id))
        } else {
            db.insertOrThrow("history", null, ContentValues().apply { // not insert(), which hides that it failed
                put("storage_id", storageId); put("url", url); put("title", title); put("last_visit", time); put("synced", 1)
                if (guid != null) put("sync_guid", guid)
            })
        }
        _historyVersion.value++
    }

    /**
     * Applies pages deleted on other devices: [deletedAtMs] maps a record GUID to when it was deleted. Visits until
     * then go, and the page with them unless it was visited here since. Rows with no GUID kept are matched by
     * [guidForUrl], the GUID they were uploaded under.
     */
    fun applySyncDeletions(storageId: String, deletedAtMs: Map<String, Long>, guidForUrl: (String) -> String) = write {
        if (deletedAtMs.isEmpty()) return@write
        val db = writableDatabase
        db.beginTransaction()
        try {
            val rows = HashMap<Long, Long>() // row id → deleted at
            db.rawQuery("SELECT id, url, sync_guid FROM history WHERE storage_id=?", arrayOf(storageId)).use { c ->
                while (c.moveToNext()) {
                    deletedAtMs[c.getString(2) ?: guidForUrl(c.getString(1))]?.let { rows[c.getLong(0)] = it }
                }
            }
            for ((id, at) in rows) {
                db.execSQL("DELETE FROM visits WHERE history_id=? AND time<=?", arrayOf<Any>(id, at))
                val (left, last) = db.rawQuery("SELECT COUNT(*), MAX(time) FROM visits WHERE history_id=?", arrayOf(id.toString()))
                    .use { c -> c.moveToFirst(); c.getInt(0) to c.getLong(1) }
                if (left == 0) db.delete("history", "id=?", arrayOf(id.toString()))
                else db.execSQL("UPDATE history SET visits=?, last_visit=? WHERE id=?", arrayOf<Any>(left, last, id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        _historyVersion.value++
    }

    // ---- Archive --------------------------------------------------------------------------

    fun archiveTab(tab: Tab, storageId: String) {
        if (tab.url.startsWith("about:") && tab.title.isBlank()) return
        write {
            val row = writableDatabase.insertWithOnConflict("archive", null, ContentValues().apply {
                put("id", tab.id); put("storage_id", storageId); put("space_id", tab.spaceId); put("url", tab.url)
                put("title", tab.displayTitle); put("closed_at", System.currentTimeMillis())
                put("tab_json", json.encodeToString(Tab.serializer(), tab))
            }, SQLiteDatabase.CONFLICT_REPLACE)
            check(row != -1L) { "archive insert failed" }
            _archiveVersion.value++
        }
    }

    fun archived(spaceId: String?, query: String? = null, limit: Int = 300): List<ArchivedTab> {
        val where = buildString {
            append("1=1")
            if (spaceId != null) append(" AND space_id=?")
            if (!query.isNullOrBlank()) append(" AND (url LIKE ? OR title LIKE ?)")
        }
        val args = buildList {
            if (spaceId != null) add(spaceId)
            if (!query.isNullOrBlank()) { add("%$query%"); add("%$query%") }
            add(limit.toString())
        }
        return readableDatabase.rawQuery(
            "SELECT id, storage_id, space_id, url, title, closed_at, tab_json FROM archive WHERE $where ORDER BY closed_at DESC LIMIT ?",
            args.toTypedArray(),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val tab = c.getString(6)?.let { runCatching { json.decodeFromString(Tab.serializer(), it) }.getOrNull() }
                    add(ArchivedTab(c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getLong(5), tab))
                }
            }
        }
    }

    /** Not on the main thread: waits for the archive writes queued so far (a tab archived a moment ago is found). */
    fun lastArchived(spaceId: String): ArchivedTab? { writer.submit {}.get(); return archived(spaceId, limit = 1).firstOrNull() }

    /** One Archive row, however old (not on the main thread; waits for queued writes like [lastArchived]). */
    fun archivedById(id: String): ArchivedTab? {
        writer.submit {}.get()
        return readableDatabase.rawQuery("SELECT id, storage_id, space_id, url, title, closed_at, tab_json FROM archive WHERE id=?", arrayOf(id)).use { c ->
            if (!c.moveToFirst()) null
            else ArchivedTab(
                c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getLong(5),
                c.getString(6)?.let { runCatching { json.decodeFromString(Tab.serializer(), it) }.getOrNull() },
            )
        }
    }

    fun removeArchived(id: String) = write {
        writableDatabase.delete("archive", "id=?", arrayOf(id))
        _archiveVersion.value++
    }

    fun pruneArchive(olderThanMs: Long) = write {
        writableDatabase.delete("archive", "closed_at<?", arrayOf((System.currentTimeMillis() - olderThanMs).toString()))
        _archiveVersion.value++
    }

    fun clearArchive(spaceId: String?) = write {
        if (spaceId == null) writableDatabase.delete("archive", null, null)
        else writableDatabase.delete("archive", "space_id=?", arrayOf(spaceId))
        _archiveVersion.value++
    }

    // ---- Site settings --------------------------------------------------------------------

    private val siteCache = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    /**
     * Private browsing's site settings (permission answers, blocking off, desktop site...) live
     * only here, never in the database, and go with the private session ([wipeStorage]).
     */
    private val privateSites = java.util.concurrent.ConcurrentHashMap<String, Map<String, String>>()

    private fun isPrivateStorage(storageId: String) = storageId.startsWith("private-")

    fun siteSettings(storageId: String, host: String): Map<String, String> {
        val k = "$storageId|$host"
        if (isPrivateStorage(storageId)) return privateSites[k].orEmpty()
        siteCache[k]?.let { return it }
        val map = readableDatabase.rawQuery(
            "SELECT key, value FROM site_settings WHERE storage_id=? AND host=?", arrayOf(storageId, host),
        ).use { c -> buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) } }
        // A change made meanwhile (setSiteSetting, possibly before its write landed) wins over this read.
        // Lookups come from pages too (any host a frame names): past a bound, reads aren't cached.
        // Writes always are, so a setting never reads back stale.
        if (siteCache.size >= 4096) return siteCache[k] ?: map
        return siteCache.putIfAbsent(k, map) ?: map
    }

    fun setSiteSetting(storageId: String, host: String, key: String, value: String?) {
        if (isPrivateStorage(storageId)) {
            val k = "$storageId|$host"
            val next = privateSites[k].orEmpty().let { if (value == null) it - key else it + (key to value) }
            if (next.isEmpty()) privateSites.remove(k) else privateSites[k] = next
            return
        }
        // Write-through: the database write is queued, and whatever reads next (the reload after
        // Site Controls' blocking switch, the switch itself) must already see the new value.
        val current = siteSettings(storageId, host)
        siteCache["$storageId|$host"] = if (value == null) current - key else current + (key to value)
        write {
            if (value == null) {
                writableDatabase.delete("site_settings", "storage_id=? AND host=? AND key=?", arrayOf(storageId, host, key))
            } else {
                val row = writableDatabase.insertWithOnConflict("site_settings", null, ContentValues().apply {
                    put("storage_id", storageId); put("host", host); put("key", key); put("value", value)
                }, SQLiteDatabase.CONFLICT_REPLACE)
                check(row != -1L) { "site_settings insert failed" }
            }
        }
    }

    fun allSiteSettings(storageId: String): List<SitePermission> =
        if (isPrivateStorage(storageId)) privateSites.entries.filter { it.key.startsWith("$storageId|") }
            .flatMap { (k, v) -> v.map { (key, value) -> SitePermission(k.substringAfter('|'), key, value) } }.sortedBy { it.host }
        else readableDatabase.rawQuery(
            "SELECT host, key, value FROM site_settings WHERE storage_id=? ORDER BY host", arrayOf(storageId),
        ).use { c -> buildList { while (c.moveToNext()) add(SitePermission(c.getString(0), c.getString(1), c.getString(2))) } }

    fun clearSiteSettings(storageId: String, host: String) {
        if (isPrivateStorage(storageId)) { privateSites.remove("$storageId|$host"); return }
        siteCache["$storageId|$host"] = emptyMap()
        write { writableDatabase.delete("site_settings", "storage_id=? AND host=?", arrayOf(storageId, host)) }
    }

    // ---- Downloads ------------------------------------------------------------------------

    /** Downloads from private tabs (id to storage id): never written, listed only in private windows. */
    private val privateDownloads = java.util.concurrent.ConcurrentHashMap<Long, String>()

    fun recordDownload(id: Long, url: String, fileName: String, mime: String?, storageId: String?) {
        if (storageId != null && isPrivateStorage(storageId)) { privateDownloads[id] = storageId; return }
        write {
            // execSQL throws on failure; insertWithOnConflict also returns -1 for a successful explicit id of -1.
            writableDatabase.execSQL(
                "INSERT OR REPLACE INTO downloads(id, url, file_name, mime, created_at, storage_id) VALUES(?,?,?,?,?,?)",
                arrayOf<Any?>(id, url, fileName, mime, System.currentTimeMillis(), storageId),
            )
        }
    }

    /**
     * Download ids, newest first. With [storageId], only that Space's (and its Sub-Spaces'), plus
     * records with no Space in a normal Space; without, every Space's.
     */
    fun downloadIds(includePrivate: Boolean = false, storageId: String? = null): List<Long> =
        (if (includePrivate) privateDownloads.filter { storageId == null || it.value == storageId }.keys.toList() else emptyList()) +
            when {
                storageId == null -> readableDatabase.rawQuery("SELECT id FROM downloads ORDER BY created_at DESC LIMIT 200", null)
                isPrivateStorage(storageId) -> null
                else -> readableDatabase.rawQuery(
                    "SELECT id FROM downloads WHERE storage_id=? OR storage_id IS NULL ORDER BY created_at DESC LIMIT 200", arrayOf(storageId),
                )
            }?.use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }.orEmpty()

    fun removeDownload(id: Long) {
        privateDownloads.remove(id)
        write { writableDatabase.delete("downloads", "id=?", arrayOf(id.toString())) }
    }

    fun wipeStorage(storageId: String) {
        privateSites.keys.removeIf { it.startsWith("$storageId|") }
        privateDownloads.values.removeIf { it == storageId }
        write { wipeStorageNow(storageId) }
    }

    private fun wipeStorageNow(storageId: String) {
        val db = writableDatabase
        db.execSQL("DELETE FROM visits WHERE history_id IN (SELECT id FROM history WHERE storage_id=?)", arrayOf(storageId))
        db.delete("history", "storage_id=?", arrayOf(storageId))
        db.delete("site_settings", "storage_id=?", arrayOf(storageId))
        db.delete("archive", "storage_id=?", arrayOf(storageId))
        // The records only (private ones from older builds too); the files stay in Downloads.
        db.delete("downloads", "storage_id=?", arrayOf(storageId))
        siteCache.clear()
    }
}
