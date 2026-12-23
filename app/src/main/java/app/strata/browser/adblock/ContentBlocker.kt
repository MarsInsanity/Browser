package app.strata.browser.adblock

import android.content.Context
import android.util.Log
import app.strata.browser.BuildConfig
import app.strata.browser.data.Settings
import app.strata.browser.model.BlockingLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.EnumMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Owns the adblock-rust engines (one per blocking level, built lazily) and answers network and
 * cosmetic queries from any thread. Engines are compiled from the downloaded list copies (or the
 * copies bundled in the APK) and cached as serialized `.dat` files keyed by their inputs, so a
 * warm start only costs a few milliseconds of deserialization.
 */
class ContentBlocker(private val context: Context, private val settings: Settings) {
    private val lock = ReentrantReadWriteLock()
    private val engines = EnumMap<BlockingLevel, Long>(BlockingLevel::class.java)
    private val building = ConcurrentHashMap.newKeySet<BlockingLevel>()
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "strata-adblock").apply { priority = Thread.NORM_PRIORITY - 1 } }
    private val cacheDir = File(context.filesDir, "adblock").apply { mkdirs() }
    val listDir = File(context.filesDir, "filters").apply { mkdirs() }

    private val _ready = MutableStateFlow<Set<BlockingLevel>>(emptySet())
    val ready: StateFlow<Set<BlockingLevel>> = _ready

    private val prefs = context.getSharedPreferences("strata_blocker", Context.MODE_PRIVATE)
    val totalBlocked = AtomicLong(prefs.getLong("blocked_total", 0))
    private val _blockedFlow = MutableStateFlow(totalBlocked.get())
    val blockedFlow: StateFlow<Long> = _blockedFlow

    private val scriptletCache = ConcurrentHashMap<String, String>()

    val available: Boolean get() = AdblockNative.loaded

    /** Bumped whenever an engine is (re)installed, so injected scriptlets can be refreshed. */
    @Volatile var generation: Int = 0
        private set

    fun isReady(level: BlockingLevel): Boolean =
        level == BlockingLevel.OFF || !AdblockNative.loaded || lock.read { engines.containsKey(level) }

    fun prepare(level: BlockingLevel) {
        if (level == BlockingLevel.OFF || !AdblockNative.loaded) return
        if (lock.read { engines.containsKey(level) }) return
        if (!building.add(level)) return
        executor.execute {
            try {
                val handle = loadOrBuild(level)
                if (handle != 0L) install(level, handle)
            } catch (t: Throwable) {
                Log.e(TAG, "Engine build failed for $level", t)
            } finally {
                building.remove(level)
            }
        }
    }

    /** Recompiles every engine that is in use, e.g. after a list update or new custom filter. */
    fun rebuild() {
        val levels = lock.read { engines.keys.toList() }
        executor.execute {
            for (level in levels) {
                runCatching {
                    val handle = build(level)
                    if (handle != 0L) install(level, handle)
                }.onFailure { Log.e(TAG, "Rebuild failed for $level", it) }
            }
        }
    }

    private fun install(level: BlockingLevel, handle: Long) {
        val old = lock.write {
            scriptletCache.clear()
            generation++
            engines.put(level, handle)
        }
        if (old != null && old != 0L) AdblockNative.nativeDestroy(old)
        _ready.update { it + level }
    }

    /**
     * Until 0.1.76 uBO's lists were downloaded as their source files, which are mostly an index
     * (`!#include …`) of rules that never loaded. Those copies would go on standing in for the
     * complete ones in the APK until the next update, so they are dropped once.
     */
    private fun dropIndexLists() {
        if (prefs.getBoolean(FULL_LISTS, false)) return
        for (list in FilterLists.all) {
            if (!list.bundled || !list.url.endsWith(".min.txt")) continue
            runCatching {
                val file = File(listDir, "${list.id}.txt")
                File(listDir, "${list.id}.etag").delete()
                if (file.isFile && file.useLines { lines -> lines.any { it.startsWith("!#include ") } }) file.delete()
            }
        }
        prefs.edit().putBoolean(FULL_LISTS, true).apply()
    }

    private fun loadOrBuild(level: BlockingLevel): Long {
        dropIndexLists()
        val key = cacheKey(level)
        val cache = File(cacheDir, "${level.name.lowercase()}.dat")
        val keyFile = File(cacheDir, "${level.name.lowercase()}.key")
        // A cache that can't be read (an I/O error, no memory) is rebuilt from the lists instead.
        if (cache.exists() && keyFile.exists() && runCatching { keyFile.readText() }.getOrNull() == key) {
            val start = System.nanoTime()
            val handle = runCatching { AdblockNative.nativeDeserialize(cache.readBytes()) }.getOrDefault(0L)
            if (handle != 0L) {
                loadResources(handle)
                Log.i(TAG, "Loaded $level engine from cache in ${(System.nanoTime() - start) / 1_000_000} ms")
                return handle
            }
        }
        return build(level)
    }

    private fun build(level: BlockingLevel): Long {
        val start = System.nanoTime()
        val texts = mutableListOf<String>()
        for (list in FilterLists.forLevel(level, settings.current.extraLists)) {
            val text = listText(list.id) ?: continue
            texts += if (list.trusted) "$TRUSTED_MARKER\n$text" else text
        }
        val custom = settings.current.customFilters
        // Never taken for a trusted list, whatever its first line says.
        if (custom.isNotBlank()) texts += "! custom filters\n$custom"
        if (texts.isEmpty()) return 0L
        val handle = AdblockNative.nativeCreate(texts.toTypedArray())
        if (handle == 0L) return 0L
        // Cache before loading resources: resources are not part of the serialized engine.
        // Best effort: the key goes first and comes back only with a stored engine, so a cache the
        // device couldn't write is never read back as this one.
        runCatching {
            AdblockNative.nativeSerialize(handle)?.let { bytes ->
                val name = level.name.lowercase()
                val keyFile = File(cacheDir, "$name.key").apply { delete() }
                val tmp = File(cacheDir, "$name.dat.tmp")
                try {
                    tmp.writeBytes(bytes)
                    if (tmp.renameTo(File(cacheDir, "$name.dat"))) keyFile.writeText(cacheKey(level))
                } finally {
                    if (tmp.isFile) tmp.delete()
                }
            }
        }
        loadResources(handle)
        Log.i(TAG, "Built $level engine from ${texts.size} lists in ${(System.nanoTime() - start) / 1_000_000} ms")
        return handle
    }

    private fun loadResources(handle: Long) {
        val json = runCatching { context.assets.open("filters/resources.json").bufferedReader().use { it.readText() } }.getOrNull()
        if (json != null) AdblockNative.nativeUseResources(handle, json)
    }

    fun listText(id: String): String? {
        val downloaded = File(listDir, "$id.txt")
        if (downloaded.exists() && downloaded.length() > 0) return runCatching { downloaded.readText() }.getOrNull()
        return runCatching { context.assets.open("filters/$id.txt").bufferedReader().use { it.readText() } }.getOrNull()
    }

    fun listInfo(id: String): Pair<Long, Long>? {
        val f = File(listDir, "$id.txt")
        if (f.exists()) return f.lastModified() to f.length()
        return runCatching { context.assets.openFd("filters/$id.txt").use { 0L to it.length } }.getOrNull()
            ?: if (runCatching { context.assets.open("filters/$id.txt").close() }.isSuccess) 0L to -1L else null
    }

    internal fun cacheKey(level: BlockingLevel): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(BuildConfig.VERSION_CODE.toString().toByteArray())
        md.update(BuildConfig.VERSION_NAME.toByteArray())
        // Changes on every install: local builds are all version 1, and a reinstalled one must not
        // keep an engine compiled by other native code or from other bundled lists.
        md.update(runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L).toString().toByteArray())
        for (list in FilterLists.forLevel(level, settings.current.extraLists)) {
            val f = File(listDir, "${list.id}.txt")
            md.update(list.id.toByteArray())
            md.update(if (f.exists()) "${f.lastModified()}:${f.length()}".toByteArray() else "bundled".toByteArray())
        }
        md.update(settings.current.customFilters.toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ---- Queries (any thread) --------------------------------------------------------------

    fun match(level: BlockingLevel, url: String, sourceUrl: String, type: Int): String? {
        if (level == BlockingLevel.OFF) return null
        return lock.read {
            val handle = engines[level] ?: return@read null
            AdblockNative.nativeMatch(handle, url, sourceUrl, type)
        }
    }

    fun cosmetic(level: BlockingLevel, url: String): String? {
        if (level == BlockingLevel.OFF) return null
        return lock.read {
            val handle = engines[level] ?: return@read null
            AdblockNative.nativeUrlCosmetic(handle, url)
        }
    }

    /** The scriptlet bundle for a page, cached per host. */
    fun scriptlets(level: BlockingLevel, url: String): String = scriptletBundle(level, url).first

    /**
     * The scriptlet bundle for a page and the [generation] of the engine it came from, read
     * together: a bundle computed by an engine that a list update is replacing is never cached or
     * labelled as the new engine's.
     */
    fun scriptletBundle(level: BlockingLevel, url: String): Pair<String, Int> {
        val current = generation
        if (level == BlockingLevel.OFF) return "" to current
        val host = runCatching { android.net.Uri.parse(url).host }.getOrNull() ?: return "" to current
        scriptletCache["$current|${level.ordinal}|$host"]?.let { return it to current }
        val (json, gen) = lock.read { engines[level]?.let { AdblockNative.nativeUrlCosmetic(it, url) } to generation }
        json ?: return "" to gen
        val script = runCatching { JSONObject(json).optString("script") }.getOrDefault("")
        scriptletCache["$gen|${level.ordinal}|$host"] = script
        return script to gen
    }

    fun hiddenSelectors(level: BlockingLevel, classes: String, ids: String, exceptions: String): String? {
        if (level == BlockingLevel.OFF) return null
        return lock.read {
            val handle = engines[level] ?: return@read null
            AdblockNative.nativeHiddenSelectors(handle, classes, ids, exceptions)
        }
    }

    fun countBlocked(n: Int = 1) {
        val total = totalBlocked.addAndGet(n.toLong())
        _blockedFlow.value = total
        if (total % 25 == 0L) prefs.edit().putLong("blocked_total", total).apply()
    }

    fun persistStats() = prefs.edit().putLong("blocked_total", totalBlocked.get()).apply()

    /** Adds a user filter (e.g. from Block Element) and rebuilds. */
    fun addCustomFilter(rule: String) {
        // One rule: a line break would add others.
        if (rule.any { it == '\n' || it == '\r' || it == '\u2028' || it == '\u2029' }) return
        settings.update { s ->
            val lines = s.customFilters.lines().filter { it.isNotBlank() }
            if (rule in lines) s else s.copy(customFilters = (lines + rule).joinToString("\n"))
        }
        rebuild()
    }

    companion object {
        private const val TAG = "ContentBlocker"
        private const val FULL_LISTS = "full_ubo_lists"
        const val TRUSTED_MARKER = "!#strata-trusted"
    }
}
