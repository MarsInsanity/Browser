package app.strata.sync

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

// Zen's custom "spaces" engine (collection `spaces`, meta/global version 3), §5.8. Field names match the
// `data` object of each record exactly. Read-only by default.

@Serializable
data class ZenContainer(
    val guid: String = "",
    val name: String = "",
    /** Firefox container icon name, e.g. "fingerprint". */
    val icon: String = "",
    /** e.g. "blue". */
    val color: String = "",
)

@Serializable
data class ZenSpace(
    /** Space uuid, with braces. */
    val uuid: String = "",
    val name: String = "",
    /** Emoji or chrome:// icon URL. */
    val icon: String? = null,
    /** Opaque gradient theme object; round-trip as is. */
    val theme: JsonElement? = null,
    /** Default container of the space. */
    val containerGuid: String? = null,
    /** Ordered ids of the pinned section's direct children (tabs, folders, splits). */
    val children: List<String> = emptyList(),
)

@Serializable
data class ZenTab(
    val tabId: String = "",
    /** Pin-time URL for pinned/essential tabs, live URL for normal tabs. */
    val url: String = "",
    val title: String = "",
    /** Only data:, chrome:, about:, resource: URLs, else "". */
    val icon: String? = null,
    val containerGuid: String? = null,
    val essential: Boolean = false,
    /** True for pinned tabs and essentials (Zen pins anything with pinned !== false). */
    val pinned: Boolean = true,
    /** Null for essentials. */
    val workspaceUuid: String? = null,
    val folderId: String? = null,
    /** User-renamed label. */
    val staticLabel: String? = null,
    val hasStaticIcon: Boolean = false,
    val defaultContainer: Boolean = false,
) {
    /** What Zen shows: `staticLabel ?? title`. */
    val label: String get() = staticLabel ?: title
}

@Serializable
data class ZenFolder(
    val folderId: String = "",
    val name: String = "",
    val icon: String? = null,
    val workspaceUuid: String? = null,
    val parentFolderId: String? = null,
    /** `null` or `{"type": "<provider>", "state": {...}}` for live folders. */
    val live: JsonElement? = null,
    /** Ordered direct children ids. */
    val children: List<String> = emptyList(),
)

@Serializable
data class ZenSplit(
    val splitId: String = "",
    /** "grid", "vsep" or "hsep". */
    val gridType: String = "grid",
    val pinned: Boolean = false,
    /** Ordered tab ids (at least 2). */
    val tabs: List<String> = emptyList(),
    val workspaceUuid: String? = null,
    val folderId: String? = null,
)

@Serializable
data class ZenLayout(
    /** Space order. */
    val spaces: List<String> = emptyList(),
    /** containerGuid (or "default") -> ordered essential tab ids. */
    val essentials: Map<String, List<String>> = emptyMap(),
)

/** An entry of a space's pinned section or of a folder. */
sealed interface ZenItem {
    val id: String

    data class Tab(val tab: ZenTab) : ZenItem { override val id get() = tab.tabId }
    data class Folder(val folder: ZenFolder) : ZenItem { override val id get() = folder.folderId }
    data class Split(val split: ZenSplit) : ZenItem { override val id get() = split.splitId }
}

/** Decoded `spaces` collection. [spaces] is in layout order. */
data class ZenSpaces(
    val containers: List<ZenContainer>,
    val spaces: List<ZenSpace>,
    val tabs: List<ZenTab>,
    val folders: List<ZenFolder>,
    val splits: List<ZenSplit>,
    val layout: ZenLayout?,
    /** Cleartexts of records with an unknown `kind` (forward compatibility). */
    val unknownRecords: List<JsonObject> = emptyList(),
) {
    private val tabById by lazy { tabs.associateBy { it.tabId } }
    private val folderById by lazy { folders.associateBy { it.folderId } }
    private val splitById by lazy { splits.associateBy { it.splitId } }

    fun container(guid: String?): ZenContainer? = guid?.let { g -> containers.firstOrNull { it.guid == g } }
    fun tab(id: String): ZenTab? = tabById[id]
    fun folder(id: String): ZenFolder? = folderById[id]
    fun split(id: String): ZenSplit? = splitById[id]

    private fun item(id: String): ZenItem? =
        tabById[id]?.let { ZenItem.Tab(it) } ?: folderById[id]?.let { ZenItem.Folder(it) } ?: splitById[id]?.let { ZenItem.Split(it) }

    private fun splitMembers(): Set<String> = splits.flatMap { it.tabs }.toSet()

    /** Essentials for a container (null = "default"), in layout order. */
    fun essentials(containerGuid: String? = null): List<ZenTab> {
        val key = containerGuid ?: "default"
        val listed = layout?.essentials?.get(key).orEmpty().mapNotNull { tabById[it] }.filter { it.essential }
        val rest = tabs.filter { it.essential && (it.containerGuid ?: "default") == key && it !in listed }
        return listed + rest
    }

    /** Top-level pinned items of a space, ordered by `space.children`; unlisted items are appended. */
    fun pinnedItems(spaceUuid: String): List<ZenItem> {
        val space = spaces.firstOrNull { it.uuid == spaceUuid } ?: return emptyList()
        val listed = space.children.mapNotNull { item(it) }
        val listedIds = listed.map { it.id }.toSet()
        val inSplit = splitMembers()
        val extra = buildList {
            folders.filter { it.workspaceUuid == spaceUuid && it.parentFolderId == null && it.folderId !in listedIds }
                .forEach { add(ZenItem.Folder(it)) }
            splits.filter { it.workspaceUuid == spaceUuid && it.folderId == null && it.pinned && it.splitId !in listedIds }
                .forEach { add(ZenItem.Split(it)) }
            tabs.filter {
                it.workspaceUuid == spaceUuid && it.pinned && !it.essential && it.folderId == null &&
                    it.tabId !in listedIds && it.tabId !in inSplit
            }.forEach { add(ZenItem.Tab(it)) }
        }
        return listed + extra
    }

    /** Direct children of a folder, ordered by `folder.children`; unlisted items are appended. */
    fun folderItems(folderId: String): List<ZenItem> {
        val folder = folderById[folderId] ?: return emptyList()
        val listed = folder.children.mapNotNull { item(it) }
        val listedIds = listed.map { it.id }.toSet()
        val inSplit = splitMembers()
        val extra = buildList {
            folders.filter { it.parentFolderId == folderId && it.folderId !in listedIds }.forEach { add(ZenItem.Folder(it)) }
            splits.filter { it.folderId == folderId && it.splitId !in listedIds }.forEach { add(ZenItem.Split(it)) }
            tabs.filter { it.folderId == folderId && it.tabId !in listedIds && it.tabId !in inSplit }.forEach { add(ZenItem.Tab(it)) }
        }
        return listed + extra
    }

    /** Unpinned tabs of a space (only present if Zen has `zen.spaces-sync.normal-tabs=true`). */
    fun normalTabs(spaceUuid: String): List<ZenTab> = tabs.filter { !it.pinned && it.workspaceUuid == spaceUuid }

    /**
     * Builds record cleartexts `{id, kind, data}` for upload (explicit nulls, exact field names). Unused by default;
     * only uploaded when [SyncOptions.enableZenSpacesWrites] is set. Only upload ids you created.
     */
    fun buildUploadRecords(): List<JsonObject> = buildList {
        containers.forEach { add(record(it.guid, "container", ZenContainer.serializer(), it)) }
        spaces.forEach { add(record(it.uuid, "space", ZenSpace.serializer(), it)) }
        folders.forEach { add(record(it.folderId, "folder", ZenFolder.serializer(), it)) }
        tabs.forEach { add(record(it.tabId, "tab", ZenTab.serializer(), it)) }
        splits.forEach { add(record(it.splitId, "split", ZenSplit.serializer(), it)) }
        layout?.let { add(record(LAYOUT_ID, "layout", ZenLayout.serializer(), it)) }
    }

    companion object {
        const val COLLECTION = "spaces"
        const val ENGINE_VERSION = 3
        const val LAYOUT_ID = "layout"

        fun <T> record(id: String, kind: String, serializer: KSerializer<T>, data: T): JsonObject = buildJsonObject {
            put("id", id)
            put("kind", kind)
            put("data", ExplicitNullJson.encodeToJsonElement(serializer, data))
        }

        /** Decodes record cleartexts (tombstones are ignored). */
        fun fromRecords(cleartexts: List<JsonObject>): ZenSpaces {
            val containers = mutableListOf<ZenContainer>()
            val spaces = mutableListOf<ZenSpace>()
            val tabs = mutableListOf<ZenTab>()
            val folders = mutableListOf<ZenFolder>()
            val splits = mutableListOf<ZenSplit>()
            var layout: ZenLayout? = null
            val unknown = mutableListOf<JsonObject>()
            for (r in cleartexts) {
                if (r.bool("deleted") == true) continue
                val id = r.str("id") ?: continue
                val data = r["data"] as? JsonObject
                if (data == null) {
                    unknown += r
                    continue
                }
                try {
                    when (r.str("kind")) {
                        "container" -> containers += SyncJson.decodeFromJsonElement(ZenContainer.serializer(), data)
                            .let { if (it.guid.isEmpty()) it.copy(guid = id) else it }
                        "space" -> spaces += SyncJson.decodeFromJsonElement(ZenSpace.serializer(), data)
                            .let { if (it.uuid.isEmpty()) it.copy(uuid = id) else it }
                        "tab" -> tabs += SyncJson.decodeFromJsonElement(ZenTab.serializer(), data)
                            .let { if (it.tabId.isEmpty()) it.copy(tabId = id) else it }
                        "folder" -> folders += SyncJson.decodeFromJsonElement(ZenFolder.serializer(), data)
                            .let { if (it.folderId.isEmpty()) it.copy(folderId = id) else it }
                        "split" -> splits += SyncJson.decodeFromJsonElement(ZenSplit.serializer(), data)
                            .let { if (it.splitId.isEmpty()) it.copy(splitId = id) else it }
                        "layout" -> layout = SyncJson.decodeFromJsonElement(ZenLayout.serializer(), data)
                        else -> unknown += r
                    }
                } catch (e: Exception) {
                    unknown += r
                }
            }
            val order = layout?.spaces.orEmpty()
            val sortedSpaces = spaces.sortedBy { s -> order.indexOf(s.uuid).let { if (it < 0) Int.MAX_VALUE else it } }
            return ZenSpaces(containers, sortedSpaces, tabs, folders, splits, layout, unknown)
        }

        internal fun fromJsonRecords(cleartexts: List<JsonElement>) = fromRecords(cleartexts.map { it.jsonObject })
    }
}
