package app.strata.browser.data

import app.strata.browser.model.retaining
import app.strata.browser.model.arrangement
import app.strata.browser.model.arranged
import app.strata.browser.model.SplitNode
import app.strata.browser.model.SplitTree
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import android.util.Log
import android.widget.Toast
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.Folder
import app.strata.browser.model.SessionState
import app.strata.browser.model.Space
import app.strata.browser.model.SpaceSettings
import app.strata.browser.model.SpaceTheme
import app.strata.browser.model.SplitGroup
import app.strata.browser.model.SplitLayout
import app.strata.browser.model.Tab
import app.strata.browser.model.TabKind
import app.strata.browser.model.WindowState
import app.strata.browser.model.newId
import app.strata.browser.ui.theme.Palettes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * Single source of truth for Spaces, tabs, folders, Split View groups and windows.
 *
 * State is held in memory as an immutable [SessionState] and written to disk (debounced,
 * atomically) whenever it changes, so the UI never waits on storage. Private Space tabs are
 * never written.
 */
class BrowserStore(private val context: Context, private val archive: HistoryDb) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val file = AtomicFile(File(context.filesDir, "session.json"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val saveLock = Any()
    private var saveJob: Job? = null
    /** When the first change not written yet was made (ms, any clock that only goes forward); null when all are. */
    private var unsavedSince: Long? = null
    private var saveRetry: Job? = null
    private var saveFailed = false
    internal var saveRetryMs = 30_000L

    private val _state = MutableStateFlow(load())
    val state: StateFlow<SessionState> = _state.asStateFlow()
    val current: SessionState get() = _state.value

    private fun load(): SessionState {
        val loaded = runCatching {
            if (!file.baseFile.exists()) null
            else json.decodeFromString(SessionState.serializer(), file.readFully().decodeToString())
        }.onFailure {
            Log.w(TAG, "Session restore failed", it)
            // The next save replaces it with the seed Spaces: keep the user's Spaces and tabs somewhere.
            runCatching { file.baseFile.copyTo(File(context.filesDir, "session.json.broken-${System.currentTimeMillis()}"), overwrite = true) }
        }.getOrNull()
        val state = loaded ?: SessionState()
        return if (state.spaces.isEmpty()) seed(state) else sanitize(state)
    }

    private fun seed(state: SessionState): SessionState {
        // First run: both Spaces follow the device's Material You colors.
        val personal = Space(name = "Personal", icon = "🏠", theme = Palettes.themeFor(Palettes.material), order = 0.0)
        val work = Space(name = "Work", icon = "💼", theme = Palettes.themeFor(Palettes.material), order = 1.0)
        return state.copy(spaces = listOf(personal, work))
    }

    /** Drops references that no longer resolve, e.g. after a crash mid-edit. */
    private fun sanitize(s: SessionState): SessionState {
        val spaceIds = s.spaces.map { it.id }.toSet()
        val tabs = s.tabs.filter { it.spaceId in spaceIds }
        val tabIds = tabs.map { it.id }.toSet()
        val folders = s.folders.filter { it.spaceId in spaceIds }
        val folderIds = folders.map { it.id }.toSet()
        val splits = s.splits.mapNotNull { g -> g.retaining(tabIds) }
        val splitIds = splits.map { it.id }.toSet()
        val private = s.spaces.filter { it.isPrivate }.map { it.id }.toSet()
        val first = s.orderedSpaces().firstOrNull { !it.isPrivate }?.id
        return s.copy(
            tabs = tabs.map {
                var t = it
                if (t.folderId != null && t.folderId !in folderIds) t = t.copy(folderId = null)
                if (t.splitGroupId != null && t.splitGroupId !in splitIds) t = t.copy(splitGroupId = null)
                t
            },
            folders = folders.map { if (it.parentId != null && it.parentId !in folderIds) it.copy(parentId = null) else it },
            splits = splits,
            // Private tabs aren't written, so a window left in private browsing goes back to the Space it came from.
            windows = s.windows.map { w ->
                val kept = w.copy(selectedTabs = w.selectedTabs - private)
                if (w.spaceId !in private) kept
                else kept.copy(spaceId = w.beforePrivateSpaceId?.takeIf { it in spaceIds && it !in private } ?: first, beforePrivateSpaceId = null)
            },
        )
    }

    fun update(transform: (SessionState) -> SessionState) {
        val before = _state.getAndUpdate(transform)
        if (_state.value !== before) scheduleSave()
    }

    /** Saves once changes stop for 400 ms, but within 2 s of the first: a page can change its title without end. */
    private fun scheduleSave() {
        synchronized(saveLock) {
            val now = System.nanoTime() / 1_000_000
            val left = (unsavedSince ?: now.also { unsavedSince = it }) + 2_000 - now
            if (left <= 0) return // the save that is due writes this change too
            saveJob?.cancel()
            saveJob = scope.launch {
                delay(minOf(400, left))
                writeNow()
            }
        }
    }

    fun flush() {
        synchronized(saveLock) { saveJob?.cancel() }
        scope.launch { writeNow() }
    }

    /** What may leave memory: the session without private Spaces' tabs, folders and Split Views. */
    private fun persistable(s: SessionState): SessionState {
        val privateSpaces = s.spaces.filter { it.isPrivate }.map { it.id }.toSet()
        return if (privateSpaces.isEmpty()) s else s.copy(
            tabs = s.tabs.filter { it.spaceId !in privateSpaces },
            folders = s.folders.filter { it.spaceId !in privateSpaces },
            splits = s.splits.filter { it.spaceId !in privateSpaces },
        )
    }

    /** The session for Settings > Export: nothing private, no windows, no other app's Custom Tab pages. */
    fun exportable(): SessionState = persistable(_state.value).let { s -> s.copy(windows = emptyList(), tabs = s.tabs.filter { !it.hidden }) }

    /** What [importSession] added. */
    data class Imported(val spaces: Int, val tabs: Int)

    /**
     * Adds what [imported] (an export) has and this session doesn't, by id: Spaces, their tabs, folders and Split
     * Views. Nothing already here changes, and nothing private comes in.
     */
    fun importSession(imported: SessionState): Imported {
        var added = Imported(0, 0)
        update { cur ->
            val spaces = imported.spaces.filter { !it.isPrivate && cur.space(it.id) == null }
            val into = imported.spaces.filter { !it.isPrivate && cur.space(it.id)?.isPrivate != true }.map { it.id }.toSet()
            val newFolders = imported.folders.filter { it.spaceId in into && cur.folder(it.id) == null }
            val folders = cur.folders + newFolders
            val tabs = imported.tabs.filter { it.spaceId in into && !it.hidden && cur.tab(it.id) == null }
            val splits = imported.splits.filter { it.spaceId in into && cur.split(it.id) == null }
                .mapNotNull { g -> g.retaining(tabs.filter { it.splitGroupId == g.id }.map { it.id }.toSet()) }
            // Open tabs count as used now, in the order they were: last used when the file was made, they would go to
            // the Archive at the next cleanup.
            val now = System.currentTimeMillis()
            val used = tabs.filter { it.kind == TabKind.TEMP }.sortedByDescending { it.lastActiveAt }.withIndex().associate { (i, t) -> t.id to now - i }
            added = Imported(spaces.size, tabs.size)
            cur.copy(
                spaces = cur.spaces + spaces,
                tabs = cur.tabs + tabs.map { t ->
                    t.copy(
                        lastActiveAt = used[t.id] ?: t.lastActiveAt,
                        // In a folder that isn't here (or is in the other section), it would never be listed.
                        folderId = t.folderId?.takeIf { id -> folders.any { it.id == id && it.spaceId == t.spaceId && it.saved == (t.kind == TabKind.SAVED) } },
                        splitGroupId = t.splitGroupId?.takeIf { id -> splits.any { it.id == id } },
                    )
                },
                folders = cur.folders + newFolders.map { f ->
                    if (f.parentId == null || folders.any { it.id == f.parentId && it.spaceId == f.spaceId && it.saved == f.saved }) f else f.copy(parentId = null)
                },
                splits = cur.splits + splits,
            )
        }
        return added
    }

    @Synchronized
    private fun writeNow() {
        saveRetry?.cancel()
        synchronized(saveLock) { unsavedSince = null } // before the state is read: a change from here on is saved again
        val persistable = persistable(_state.value)
        var out: FileOutputStream? = null
        try {
            out = file.startWrite()
            out.write(json.encodeToString(SessionState.serializer(), persistable).encodeToByteArray())
            file.finishWrite(out)
            saveFailed = false
        } catch (t: Throwable) {
            // Most likely the storage is full (even creating the file fails then): the last good file stays.
            file.failWrite(out)
            Log.e(TAG, "Session save failed", t)
            if (!saveFailed) Handler(Looper.getMainLooper()).post {
                Toast.makeText(context, "Couldn't save your tabs. Check that this device has free storage.", Toast.LENGTH_LONG).show()
            }
            saveFailed = true
            saveRetry = scope.launch {
                delay(saveRetryMs)
                writeNow()
            }
        }
    }

    // ---- Spaces ---------------------------------------------------------------------------

    fun createSpace(name: String, icon: String, theme: SpaceTheme, isPrivate: Boolean = false, shareStorageWith: String? = null): Space {
        val max = current.spaces.maxOfOrNull { it.order } ?: 0.0
        val id = newId()
        val storage = shareStorageWith?.let { current.space(it)?.storageId } ?: if (isPrivate) "private-$id" else id
        val space = Space(id = id, name = name, icon = icon, theme = theme, storageId = storage, isPrivate = isPrivate, order = max + 1)
        update { it.copy(spaces = it.spaces + space) }
        return space
    }

    fun updateSpace(id: String, transform: (Space) -> Space) = update { s ->
        s.copy(spaces = s.spaces.map { if (it.id == id) transform(it) else it })
    }

    fun updateSpaceSettings(id: String, transform: (SpaceSettings) -> SpaceSettings) =
        updateSpace(id) { it.copy(settings = transform(it.settings)) }

    fun setSpaceBlocking(id: String, level: BlockingLevel?) = updateSpaceSettings(id) { it.copy(blocking = level) }

    /** For a group setting (one shared profile and history): every Space sharing [id]'s storage. */
    fun updateGroupSettings(id: String, transform: (SpaceSettings) -> SpaceSettings) = update { s ->
        val storage = s.space(id)?.storageId ?: return@update s
        s.copy(spaces = s.spaces.map { if (it.storageId == storage) it.copy(settings = transform(it.settings)) else it })
    }

    /** The Space whose group settings a Sub-Space follows: its primary, or itself. */
    fun groupPrimary(space: Space, s: SessionState = current): Space = s.spaces.firstOrNull { it.id == space.storageId } ?: space

    fun deleteSpace(id: String) {
        if (current.spaces.size <= 1) return
        update { s ->
            // Never the private Space: these windows would be in private browsing without having asked for it.
            val fallback = s.orderedSpaces().firstOrNull { it.id != id && !it.isPrivate }?.id
            s.copy(
                spaces = s.spaces.filter { it.id != id },
                tabs = s.tabs.filter { it.spaceId != id },
                folders = s.folders.filter { it.spaceId != id },
                splits = s.splits.filter { it.spaceId != id },
                windows = s.windows.map { w ->
                    w.copy(
                        spaceId = if (w.spaceId == id) fallback else w.spaceId,
                        selectedTabs = w.selectedTabs - id,
                        beforePrivateSpaceId = w.beforePrivateSpaceId?.takeIf { it != id },
                    )
                },
            )
        }
    }

    /** Puts the Spaces in [ids] in that order (dragged in the Space switcher); others follow them. */
    fun setSpaceOrder(ids: List<String>) = update { s ->
        val rank = ids.withIndex().associate { (i, id) -> id to i }
        val ordered = s.orderedSpaces().sortedBy { rank[it.id] ?: (ids.size + s.orderedSpaces().indexOf(it)) }
        val reordered = ordered.mapIndexed { i, sp -> sp.copy(order = i.toDouble()) }.associateBy { it.id }
        s.copy(spaces = s.spaces.map { reordered[it.id] ?: it })
    }

    /** [toIndex] counts the Spaces that are listed: not the private one, which stays behind them. */
    fun moveSpace(id: String, toIndex: Int) = update { s ->
        val (privateOnes, listed) = s.orderedSpaces().partition { it.isPrivate }
        val ordered = listed.toMutableList()
        val idx = ordered.indexOfFirst { it.id == id }
        if (idx < 0) return@update s
        val item = ordered.removeAt(idx)
        ordered.add(toIndex.coerceIn(0, ordered.size), item)
        val reordered = (ordered + privateOnes).mapIndexed { i, sp -> sp.copy(order = i.toDouble()) }.associateBy { it.id }
        s.copy(spaces = s.spaces.map { reordered[it.id] ?: it })
    }

    /**
     * Makes [id] share website storage with [withId] (a Sub-Space), or gives it its own again. A
     * Space that leads Sub-Spaces can't join another group: they would stay behind on its old profile.
     */
    fun setSharedStorage(id: String, withId: String?) {
        if (withId != null && leadsSubSpaces(id)) return
        updateSpace(id) { sp ->
            val target = withId?.let { current.space(it)?.storageId } ?: sp.id
            sp.copy(storageId = target)
        }
    }

    /** Other Spaces share [id]'s website storage (it is their primary). */
    fun leadsSubSpaces(id: String, s: SessionState = current) = s.spaces.any { it.id != id && it.storageId == id }

    // ---- Tabs -----------------------------------------------------------------------------

    fun openTab(
        spaceId: String,
        url: String,
        kind: TabKind = TabKind.TEMP,
        title: String = "",
        openerId: String? = null,
        folderId: String? = null,
        nextToOpener: Boolean = true,
        hidden: Boolean = false,
        /** A current tab goes to the top of Current (Settings > Tabs > Open new tabs at), else to the bottom. */
        atTop: Boolean = true,
    ): Tab {
        val s = current
        val siblings = s.tabs.filter { it.spaceId == spaceId && it.kind == kind && it.folderId == folderId }
        val opener = s.tab(openerId)
        val order = if (nextToOpener && opener != null && opener.kind == kind && opener.folderId == folderId) {
            val next = siblings.filter { it.order > opener.order }.minOfOrNull { it.order }
            if (next == null) opener.order + 1 else (opener.order + next) / 2
        } else if (kind == TabKind.TEMP && atTop) {
            (siblings.minOfOrNull { it.order } ?: 0.0) - 1
        } else {
            (siblings.maxOfOrNull { it.order } ?: 0.0) + 1
        }
        val tab = Tab(
            spaceId = spaceId, kind = kind, url = url, title = title, openerId = openerId, folderId = folderId, hidden = hidden,
            order = order, homeUrl = if (kind != TabKind.TEMP) url else null,
        )
        update { it.copy(tabs = it.tabs + tab) }
        return tab
    }

    /** Adds a tab whose id was chosen beforehand (a promoted Peek keeps its live page). */
    fun addTabWithId(id: String, spaceId: String, url: String, title: String): Tab {
        val siblings = current.tabs.filter { it.spaceId == spaceId && it.kind == TabKind.TEMP && it.folderId == null }
        val tab = Tab(id = id, spaceId = spaceId, url = url, title = title, order = (siblings.minOfOrNull { it.order } ?: 0.0) - 1)
        update { it.copy(tabs = it.tabs + tab) }
        return tab
    }

    fun updateTab(id: String, transform: (Tab) -> Tab) = update { s ->
        var changed = false
        val tabs = s.tabs.map { if (it.id == id) transform(it).also { n -> changed = n != it } else it }
        if (changed) s.copy(tabs = tabs) else s
    }

    /** Marks a tab as used; throttled so taps inside a page don't churn the session state. */
    fun touchTab(id: String) {
        val now = System.currentTimeMillis()
        val tab = current.tab(id) ?: return
        if (now - tab.lastActiveAt < 60_000) return
        updateTab(id) { it.copy(lastActiveAt = now) }
    }

    /**
     * Closes a tab. Current tabs go to the Archive; pins and saved tabs stay in the sidebar and
     * return to their home URL (the engine unloads them).
     * @return the id of the tab that should be selected next in its Space, if any.
     */
    fun closeTab(id: String, archiveIt: Boolean = true): Tab? {
        val s = current
        val tab = s.tab(id) ?: return null
        val space = s.space(tab.spaceId)
        if (tab.kind != TabKind.TEMP) {
            updateTab(id) { it.copy(url = it.homeUrl ?: it.url) }
            return tab
        }
        if (archiveIt && space?.isPrivate != true) archive.archiveTab(tab, space?.storageId ?: tab.spaceId)
        removeTabs(setOf(id))
        return tab
    }

    /** Removes a tab from the sidebar entirely (pins and saved tabs included). */
    fun deleteTab(id: String) {
        val tab = current.tab(id) ?: return
        val space = current.space(tab.spaceId)
        if (space?.isPrivate != true) archive.archiveTab(tab, space?.storageId ?: tab.spaceId)
        removeTabs(setOf(id))
    }

    fun removeTabs(ids: Set<String>) = update { s ->
        val splits = s.splits.mapNotNull { g -> g.retaining(g.tabIds.toSet() - ids) }
        val splitIds = splits.map { it.id }.toSet()
        val tabs = s.tabs.filter { it.id !in ids }.map { if (it.splitGroupId != null && it.splitGroupId !in splitIds) it.copy(splitGroupId = null) else it }
        s.copy(
            tabs = tabs,
            folders = withoutEmptiedCurrentFolders(s.folders, tabs, s.tabs.filter { it.id in ids }.map { it.folderId }),
            splits = splits,
            windows = s.windows.map { w -> w.copy(selectedTabs = w.selectedTabs.filterValues { it !in ids }) },
        )
    }

    /** Folders of open tabs go when the last thing in them does ([left]: the folders something left), and so does a parent that leaves empty. */
    private fun withoutEmptiedCurrentFolders(from: List<Folder>, tabs: List<Tab>, left: List<String?>): List<Folder> {
        var folders = from
        val check = ArrayDeque(left.filterNotNull().distinct())
        while (check.isNotEmpty()) {
            val id = check.removeFirst()
            val f = folders.firstOrNull { it.id == id } ?: continue
            if (f.saved || tabs.any { it.folderId == f.id } || folders.any { it.parentId == f.id }) continue
            folders = folders - f
            f.parentId?.let { check += it }
        }
        return folders
    }

    /** Moves a tab between kinds/folders/Spaces, placing it before [beforeId] (or at the end). */
    fun moveTab(id: String, kind: TabKind, folderId: String?, beforeId: String? = null, spaceId: String? = null) = update { s ->
        val tab = s.tab(id) ?: return@update s
        val targetSpace = spaceId ?: tab.spaceId
        val (numbered, order) = if (kind == TabKind.PIN) {
            val pins = s.tabs.filter { it.spaceId == targetSpace && it.kind == kind && it.folderId == folderId && it.id != id }.sortedBy { it.order }
            s to orderBefore(pins.map { it.id to it.order }, beforeId)
        } else {
            placeBeside(s, targetSpace, folderId, kind == TabKind.SAVED, id, beforeId, after = beforeId == null)
        }
        // Pins and tabs moved to another Space leave their split (the rest stays split if 2+ remain).
        val leavesSplit = tab.splitGroupId != null && (kind == TabKind.PIN || targetSpace != tab.spaceId)
        val base = if (leavesSplit) withoutSplitMember(numbered, id) else numbered
        val moved = tab.copy(
            kind = kind, folderId = if (kind == TabKind.PIN) null else folderId, order = order, spaceId = targetSpace,
            homeUrl = if (kind == TabKind.TEMP) null else (tab.homeUrl ?: tab.url),
            splitGroupId = if (leavesSplit) null else tab.splitGroupId,
        )
        val tabs = base.tabs.map { if (it.id == id) moved else it }
        base.copy(
            tabs = tabs,
            folders = withoutEmptiedCurrentFolders(base.folders, tabs, listOf(tab.folderId)),
            // Any window still showing it in the Space it left would open it there, with that Space's address and colors.
            windows = if (targetSpace == tab.spaceId) base.windows
            else base.windows.map { w -> w.copy(selectedTabs = w.selectedTabs.filter { (space, t) -> t != id || space == targetSpace }) },
        )
    }

    fun setHomeUrl(id: String, url: String) = updateTab(id) { it.copy(homeUrl = url) }
    fun renameTab(id: String, title: String?) = updateTab(id) { it.copy(customTitle = title?.takeIf { t -> t.isNotBlank() }) }
    fun setKeepLoaded(id: String, keep: Boolean) = updateTab(id) { it.copy(keepLoaded = keep) }

    fun duplicateTab(id: String): Tab? {
        val tab = current.tab(id) ?: return null
        return openTab(tab.spaceId, tab.url, TabKind.TEMP, tab.title, openerId = null)
    }

    /** Archives current tabs that have not been active for [maxAgeMs], skipping visible ones. */
    fun cleanupInactive(maxAgeMs: Long, protectedIds: Set<String>): Int {
        val cutoff = System.currentTimeMillis() - maxAgeMs
        val stale = current.tabs.filter {
            it.kind == TabKind.TEMP && it.lastActiveAt < cutoff && it.id !in protectedIds && !it.keepLoaded && it.splitGroupId == null
        }
        stale.forEach { t -> current.space(t.spaceId)?.takeIf { !it.isPrivate }?.let { archive.archiveTab(t, it.storageId) } }
        if (stale.isNotEmpty()) removeTabs(stale.map { it.id }.toSet())
        return stale.size
    }

    // ---- Drag and drop placement ----------------------------------------------------------

    /** A tab or folder among the rows of one parent in one section of the sidebar. */
    private class Row(val id: String, val order: Double, val createdAt: Long)

    /** One parent's rows in one section as the sidebar lists them (sidebarItems): folders and tabs together. */
    private fun rows(s: SessionState, spaceId: String, parentId: String?, saved: Boolean): List<Row> = (
        s.folders.filter { it.spaceId == spaceId && it.parentId == parentId && it.saved == saved }.map { Row(it.id, it.order, 0) } +
            s.tabs.filter { it.spaceId == spaceId && it.folderId == parentId && it.kind != TabKind.PIN && !it.hidden && (it.kind == TabKind.SAVED) == saved }
                .map { Row(it.id, it.order, it.createdAt) }
        ).sortedWith(compareBy({ it.order }, { it.createdAt }))

    /** Numbers the tabs and folders in [ids] 0, 1, 2… in that order. */
    private fun numbered(s: SessionState, ids: List<String>): SessionState {
        val order = ids.withIndex().associate { (i, id) -> id to i.toDouble() }
        return s.copy(
            folders = s.folders.map { f -> order[f.id]?.let { f.copy(order = it) } ?: f },
            tabs = s.tabs.map { t -> order[t.id]?.let { t.copy(order = it) } ?: t },
        )
    }

    /**
     * The order value that puts an item next to [anchorId] among the rows of one parent, ignoring [movingId]; with no
     * anchor, first ([after] false) or last. Where the two rows it goes between share a number (or have none left
     * between them), the parent's rows are numbered anew first: the returned state has that.
     */
    private fun placeBeside(
        s: SessionState, spaceId: String, parentId: String?, saved: Boolean, movingId: String, anchorId: String?, after: Boolean,
    ): Pair<SessionState, Double> {
        val rows = rows(s, spaceId, parentId, saved).filter { it.id != movingId }
        if (rows.isEmpty()) return s to 0.0
        val anchor = rows.indexOfFirst { it.id == anchorId }
        val index = if (anchor < 0) (if (after) rows.size else 0) else if (after) anchor + 1 else anchor
        if (index == 0) return s to rows.first().order - 1
        if (index == rows.size) return s to rows.last().order + 1
        val middle = (rows[index - 1].order + rows[index].order) / 2
        if (middle > rows[index - 1].order && middle < rows[index].order) return s to middle
        return numbered(s, rows.map { it.id }) to index - 0.5
    }

    /** Places a tab in a section/folder next to an anchor item (tab or folder id). */
    fun placeTab(id: String, saved: Boolean, folderId: String?, anchorId: String?, after: Boolean) = update { s ->
        val tab = s.tab(id) ?: return@update s
        val (base, order) = placeBeside(s, tab.spaceId, folderId, saved, id, anchorId, after)
        val kind = if (saved) TabKind.SAVED else TabKind.TEMP
        val tabs = base.tabs.map {
            if (it.id == id) it.copy(kind = kind, folderId = folderId, order = order, homeUrl = if (saved) (it.homeUrl ?: it.url) else null) else it
        }
        base.copy(tabs = tabs, folders = withoutEmptiedCurrentFolders(base.folders, tabs, listOf(tab.folderId)))
    }

    /** Places a folder (with its contents) next to an anchor, possibly changing section. */
    fun placeFolder(id: String, saved: Boolean, parentId: String?, anchorId: String?, after: Boolean) = update { s ->
        val folder = s.folder(id) ?: return@update s
        if (parentId == id || (parentId != null && parentId in descendantFolders(id, s))) return@update s
        val (base, order) = placeBeside(s, folder.spaceId, parentId, saved, id, anchorId, after)
        val subtree = descendantFolders(id, s) + id
        val folders = base.folders.map {
            when {
                it.id == id -> it.copy(parentId = parentId, saved = saved, order = order)
                it.id in subtree -> it.copy(saved = saved)
                else -> it
            }
        }
        base.copy(
            folders = withoutEmptiedCurrentFolders(folders, base.tabs, listOf(folder.parentId)),
            tabs = if (folder.saved == saved) base.tabs else base.tabs.map {
                if (it.folderId in subtree) it.copy(kind = if (saved) TabKind.SAVED else TabKind.TEMP, homeUrl = if (saved) (it.homeUrl ?: it.url) else null) else it
            },
        )
    }

    // ---- Folders --------------------------------------------------------------------------

    /** A new folder, after everything in its section and parent. */
    fun createFolder(spaceId: String, name: String, parentId: String? = null, saved: Boolean = true): Folder {
        val last = rows(current, spaceId, parentId, saved).lastOrNull()?.order ?: 0.0
        val folder = Folder(spaceId = spaceId, parentId = parentId, name = name, saved = saved, order = last + 1)
        update { it.copy(folders = it.folders + folder) }
        return folder
    }

    /** What Tidy changed, so Undo can put it back. */
    data class TidyChange(val createdFolders: Set<String>, val moved: Map<String, Pair<String?, Double>>)

    /**
     * Tidy: files open tabs into folders by topic. A group with a [Tidy.Group.folderId] goes into
     * that folder (one Tidy made), any other becomes a new folder marked [Folder.tidy] in the open
     * section, where its first tab was. Only loose open tabs of [spaceId] move.
     */
    fun tidyTabs(spaceId: String, groups: List<app.strata.browser.tidy.Tidy.Group>): TidyChange? {
        var change: TidyChange? = null
        update { s ->
            val created = mutableSetOf<String>()
            val moved = LinkedHashMap<String, Pair<String?, Double>>()
            var folders = s.folders
            val placement = HashMap<String, Pair<String, Double>>() // tab -> (folder, order)
            for (g in groups) {
                val tabs = g.tabIds.mapNotNull { s.tab(it) }
                    .filter { it.spaceId == spaceId && it.kind == TabKind.TEMP && it.folderId == null && it.splitGroupId == null && !it.hidden }
                    .sortedBy { it.order }
                if (tabs.isEmpty()) continue
                val target = g.folderId?.let { id -> folders.firstOrNull { it.id == id && it.tidy && it.spaceId == spaceId } }
                val folderId: String
                var next: Double
                if (target != null) {
                    folderId = target.id
                    next = (s.tabs.filter { it.folderId == target.id }.maxOfOrNull { it.order } ?: 0.0) + 1
                } else {
                    if (tabs.size < 2) continue
                    val folder = Folder(spaceId = spaceId, name = g.name, saved = false, order = tabs.first().order, tidy = true)
                    folders = folders + folder
                    created += folder.id
                    folderId = folder.id
                    next = 1.0
                }
                for (t in tabs) {
                    placement[t.id] = folderId to next
                    moved[t.id] = t.folderId to t.order
                    next += 1
                }
            }
            if (placement.isEmpty()) return@update s
            change = TidyChange(created, moved)
            s.copy(folders = folders, tabs = s.tabs.map { t -> placement[t.id]?.let { (f, o) -> t.copy(folderId = f, order = o) } ?: t })
        }
        return change
    }

    /** Undo of [tidyTabs]: tabs still in the folders Tidy put them in go back; the folders it made go if empty. */
    fun undoTidy(change: TidyChange) = update { s ->
        val tidyFolders = s.folders.filter { it.tidy }.map { it.id }.toSet()
        val tabs = s.tabs.map { t ->
            val was = change.moved[t.id]
            if (was != null && t.folderId in tidyFolders) t.copy(folderId = was.first, order = was.second) else t
        }
        val left = tabs.mapNotNull { it.folderId }.toSet()
        s.copy(tabs = tabs, folders = s.folders.filter { it.id !in change.createdFolders || it.id in left || s.folders.any { f -> f.parentId == it.id } })
    }

    fun updateFolder(id: String, transform: (Folder) -> Folder) = update { s ->
        s.copy(folders = s.folders.map { if (it.id == id) transform(it) else it })
    }

    fun toggleFolder(id: String) = updateFolder(id) { it.copy(expanded = !it.expanded) }

    /** Deletes a folder; its contents move up to the parent folder, to where it was. */
    fun deleteFolder(id: String, deleteContents: Boolean = false) {
        val folder = current.folder(id) ?: return
        if (deleteContents) {
            val all = descendantFolders(id) + id
            val tabIds = current.tabs.filter { it.folderId in all }.map { it.id }.toSet()
            tabIds.forEach { deleteTab(it) }
            update { s -> s.copy(folders = s.folders.filter { it.id !in all }) }
        } else {
            update { s ->
                val inside = rows(s, folder.spaceId, id, folder.saved).map { it.id }
                val level = rows(s, folder.spaceId, folder.parentId, folder.saved).map { it.id }
                val placed = numbered(s, level.flatMap { if (it == id) inside else listOf(it) })
                placed.copy(
                    folders = placed.folders.filter { it.id != id }.map { if (it.parentId == id) it.copy(parentId = folder.parentId) else it },
                    tabs = placed.tabs.map { if (it.folderId == id) it.copy(folderId = folder.parentId) else it },
                )
            }
        }
    }

    fun moveFolder(id: String, parentId: String?, beforeId: String? = null) = update { s ->
        if (parentId != null && (parentId == id || parentId in descendantFolders(id, s))) return@update s
        val siblings = s.folders.filter { it.spaceId == s.folder(id)?.spaceId && it.parentId == parentId && it.id != id }.sortedBy { it.order }
        val order = orderBefore(siblings.map { it.id to it.order }, beforeId)
        s.copy(folders = s.folders.map { if (it.id == id) it.copy(parentId = parentId, order = order) else it })
    }

    fun descendantFolders(id: String, s: SessionState = current): Set<String> {
        val out = mutableSetOf<String>()
        val queue = ArrayDeque(listOf(id))
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            for (f in s.folders) {
                if (f.parentId == parent && out.add(f.id)) queue.addLast(f.id)
            }
        }
        return out
    }

    // ---- Split View -----------------------------------------------------------------------

    /** [layout]: by default side by side for two tabs and a grid for three or four (as Zen does). */
    fun createSplit(tabIds: List<String>, layout: SplitLayout? = null): SplitGroup? {
        val ids = tabIds.distinct().take(4)
        if (ids.size < 2) return null
        val spaceId = current.tab(ids.first())?.spaceId ?: return null
        // A tab can only be in one group.
        val group = SplitGroup(spaceId = spaceId, tabIds = ids)
            .arranged(SplitTree.preset(layout ?: if (ids.size >= 3) SplitLayout.GRID else SplitLayout.COLUMNS, ids))
        update { s ->
            val cleaned = s.splits.mapNotNull { g -> g.retaining(g.tabIds.toSet() - ids.toSet()) }
            val keep = cleaned.map { it.id }.toSet()
            s.copy(
                splits = cleaned + group,
                tabs = s.tabs.map {
                    when {
                        it.id in ids -> it.copy(splitGroupId = group.id, spaceId = spaceId)
                        it.splitGroupId != null && it.splitGroupId !in keep -> it.copy(splitGroupId = null)
                        else -> it
                    }
                },
            )
        }
        return group
    }

    /**
     * A tab joins a group (at most four), keeping its arrangement: it goes after the others. Two
     * side by side become a grid with the third, as when a split of three is made.
     */
    fun addToSplit(groupId: String, tabId: String) {
        val g = current.split(groupId) ?: return
        if (g.tabIds.size >= 4 || tabId in g.tabIds) return
        update { s ->
            val group = s.split(groupId) ?: return@update s
            val tree = group.arrangement
            val grown = if (group.tabIds.size == 2 && SplitTree.kind(tree) == SplitLayout.COLUMNS) SplitTree.preset(SplitLayout.GRID, group.tabIds + tabId)
            else SplitTree.add(tree, tabId)
            val others = s.splits.mapNotNull { o -> if (o.id == groupId) null else o.retaining(o.tabIds.toSet() - tabId) }
            val keep = others.map { it.id }.toSet() + groupId
            s.copy(
                splits = others + group.arranged(grown),
                tabs = s.tabs.map {
                    when {
                        it.id == tabId -> it.copy(splitGroupId = groupId, spaceId = group.spaceId)
                        it.splitGroupId != null && it.splitGroupId !in keep -> it.copy(splitGroupId = null)
                        else -> it
                    }
                },
            )
        }
    }

    fun removeFromSplit(tabId: String) = update { s -> withoutSplitMember(s, tabId) }

    private fun withoutSplitMember(s: SessionState, tabId: String): SessionState {
        val tab = s.tab(tabId) ?: return s
        val g = s.split(tab.splitGroupId) ?: return s
        val left = g.tabIds.filter { it != tabId }
        return if (left.size < 2) {
            s.copy(splits = s.splits.filter { it.id != g.id }, tabs = s.tabs.map { if (it.splitGroupId == g.id) it.copy(splitGroupId = null) else it })
        } else {
            val rest = g.retaining(left.toSet())!!
            s.copy(
                splits = s.splits.map { if (it.id == g.id) rest.copy(focusedTabId = rest.focusedTabId?.takeIf { f -> f != tabId } ?: left.first()) else it },
                tabs = s.tabs.map { if (it.id == tabId) it.copy(splitGroupId = null) else it },
            )
        }
    }

    fun dissolveSplit(groupId: String) = update { s ->
        s.copy(splits = s.splits.filter { it.id != groupId }, tabs = s.tabs.map { if (it.splitGroupId == groupId) it.copy(splitGroupId = null) else it })
    }

    /**
     * Puts a Split View group's tabs in [ids] reading order, keeping the arrangement (in a single row
     * or column each pane keeps its size with its tab).
     */
    fun setSplitOrder(groupId: String, ids: List<String>) = update { s ->
        s.copy(splits = s.splits.map { g ->
            if (g.id != groupId || g.tabIds.toSet() != ids.toSet() || g.tabIds == ids) g else g.arranged(SplitTree.withOrder(g.arrangement, ids))
        })
    }

    /** One of the presets (side by side, stacked, grid), with equal sizes. */
    fun setSplitLayout(groupId: String, layout: SplitLayout) = update { s ->
        s.copy(splits = s.splits.map { if (it.id == groupId) it.arranged(SplitTree.preset(layout, it.tabIds)) else it })
    }

    /** Any arrangement of the group's tabs (a pane docked beside another, a divider moved). */
    fun setSplitTree(groupId: String, tree: SplitNode) = update { s ->
        s.copy(splits = s.splits.map { g ->
            val tidy = SplitTree.normalize(tree)
            if (g.id != groupId || tidy == null || SplitTree.panes(tidy).sorted() != g.tabIds.sorted()) g else g.arranged(tidy)
        })
    }

    fun focusInSplit(groupId: String, tabId: String) = update { s ->
        s.copy(splits = s.splits.map { if (it.id == groupId) it.copy(focusedTabId = tabId) else it })
    }

    // ---- Windows --------------------------------------------------------------------------

    fun ensureWindow(id: String, spaceId: String? = null, isBlank: Boolean = false): WindowState {
        current.window(id)?.let { return it }
        val w = WindowState(id = id, spaceId = spaceId ?: current.orderedSpaces().firstOrNull()?.id, isBlank = isBlank)
        update { it.copy(windows = it.windows + w) }
        return w
    }

    fun updateWindow(id: String, transform: (WindowState) -> WindowState) = update { s ->
        s.copy(windows = s.windows.map { if (it.id == id) transform(it) else it })
    }

    fun removeWindow(id: String) = update { s -> s.copy(windows = s.windows.filter { it.id != id }) }

    fun selectTab(windowId: String, tabId: String) {
        val tab = current.tab(tabId) ?: return
        updateWindow(windowId) { it.copy(spaceId = tab.spaceId, selectedTabs = it.selectedTabs + (tab.spaceId to tabId)) }
        updateTab(tabId) { it.copy(lastActiveAt = System.currentTimeMillis()) }
    }

    fun clearSelection(windowId: String, spaceId: String) =
        updateWindow(windowId) { it.copy(selectedTabs = it.selectedTabs - spaceId) }

    fun markOnboarded() = update { it.copy(onboarded = true) }

    companion object {
        private const val TAG = "BrowserStore"

        fun orderBefore(siblings: List<Pair<String, Double>>, beforeId: String?): Double {
            if (siblings.isEmpty()) return 0.0
            if (beforeId == null) return siblings.last().second + 1
            val idx = siblings.indexOfFirst { it.first == beforeId }
            if (idx < 0) return siblings.last().second + 1
            val before = siblings[idx].second
            val prev = if (idx > 0) siblings[idx - 1].second else before - 2
            return (prev + before) / 2
        }
    }
}
