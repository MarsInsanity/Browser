package app.strata.sync

import app.strata.sync.crypto.B64
import app.strata.sync.crypto.FxaKeys
import app.strata.sync.crypto.KeyBundle
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val OLDSYNC_SCOPE = "https://identity.mozilla.com/apps/oldsync"
const val PROFILE_SCOPE = "profile"
const val SESSION_SCOPE = "https://identity.mozilla.com/tokens/session"
const val SEND_TAB_COMMAND = "https://identity.mozilla.com/cmd/open-uri"
const val CLOSE_TABS_COMMAND = "https://identity.mozilla.com/cmd/close-uri/v1"

/** A pending OAuth sign-in. Contains the ephemeral private key: keep it in memory or encrypted storage only. */
@Serializable
data class OAuthFlow(
    val state: String,
    val codeVerifier: String,
    /** base64url(PKCS#8 DER) of the ephemeral P-256 key that `keys_jwe` is encrypted to. */
    val ephemeralPrivateKeyPkcs8: String,
    val authorizeUrl: String,
    val scopes: List<String> = listOf(PROFILE_SCOPE, OLDSYNC_SCOPE),
    val isPairing: Boolean = false,
) {
    override fun toString(): String = "OAuthFlow(state=$state, isPairing=$isPairing)"
}

/** An FxA scoped key as released in `keys_jwe` (`k` is base64url). */
@Serializable
data class ScopedKey(
    val k: String,
    val kid: String,
    val scope: String = OLDSYNC_SCOPE,
    val kty: String = "oct",
) {
    /** kSync, 64 bytes. */
    val keyBytes: ByteArray get() = B64.urlDecode(k)
    internal val bundle: KeyBundle get() = KeyBundle.fromKSync(keyBytes)
    /** Lowercase hex of the kid fingerprint; X-Client-State and the send-tab `kid`. */
    val kidHex: String get() = FxaKeys.kidHex(kid)

    override fun toString(): String = "ScopedKey(kid=$kid, scope=$scope)"
}

@Serializable
data class CachedAccessToken(val token: String, val scope: String, val expiresAtMs: Long) {
    override fun toString(): String = "CachedAccessToken(scope=$scope, expiresAtMs=$expiresAtMs)"
}

@Serializable
data class TokenServerToken(
    val id: String,
    val key: String,
    val apiEndpoint: String,
    val uid: Long = 0,
    val hashedFxaUid: String? = null,
    val durationSec: Long = 0,
    val expiresAtMs: Long = 0,
) {
    override fun toString(): String = "TokenServerToken(apiEndpoint=$apiEndpoint, expiresAtMs=$expiresAtMs)"
}

/** One command's long-lived key pair (send-tab / close-tabs, §6.4). */
@Serializable
data class CommandKeyPair(
    /** base64url(PKCS#8 DER) private key. */
    val privateKeyPkcs8: String,
    /** base64url_nopad(65-byte uncompressed public key). */
    val publicKey: String,
    /** base64url_nopad(16-byte auth secret). */
    val authSecret: String,
    /** The encrypted bundle registered as `availableCommands[...]`, cached so re-registration is not a change. */
    val bundle: String? = null,
) {
    override fun toString(): String = "CommandKeyPair(publicKey=$publicKey)"
}

@Serializable
data class CommandKeys(val kidHex: String, val sendTab: CommandKeyPair, val closeTabs: CommandKeyPair)

@Serializable
data class EngineSyncState(
    /** meta/global engine syncID we last synced against. */
    val syncId: String? = null,
    /** Server timestamp string (seconds, e.g. "1764288000.12") up to which we have downloaded. */
    val lastSync: String? = null,
)

@Serializable
data class CachedCollectionKeys(val default: List<String>, val collections: Map<String, List<String>> = emptyMap())

/** Everything sync needs to remember between passes. Persist it as part of [FxaAccount]. */
@Serializable
data class SyncState(
    val apiEndpoint: String? = null,
    val globalSyncId: String? = null,
    val metaGlobalModified: String? = null,
    val metaGlobalPayload: String? = null,
    val cryptoKeysModified: String? = null,
    val cryptoKeys: CachedCollectionKeys? = null,
    val engines: Map<String, EngineSyncState> = emptyMap(),
    val lastClientsUploadMs: Long = 0,
    val lastTabsUploadMs: Long = 0,
    val lastTabsDigest: String? = null,
    val backoffUntilMs: Long = 0,
    /** serverTime - localTime, from X-Weave-Timestamp / X-Timestamp. */
    val clockOffsetMs: Long = 0,
    val lastSyncedAtMs: Long = 0,
)

/**
 * A signed-in Mozilla account. Persist the whole object (e.g. [toJson]) in encrypted storage after every call
 * that returns an updated copy; it holds the refresh token, kSync, token caches and per-collection sync state.
 */
@Serializable
data class FxaAccount(
    val uid: String,
    val email: String?,
    val refreshToken: String,
    val syncKey: ScopedKey,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val sessionToken: String? = null,
    val deviceType: String? = null,
    val refreshTokenScopes: List<String> = emptyList(),
    val accessTokens: Map<String, CachedAccessToken> = emptyMap(),
    val tokenServerToken: TokenServerToken? = null,
    val commandKeys: CommandKeys? = null,
    /** availableCommands names last registered with FxA. */
    val registeredCommands: List<String> = emptyList(),
    val lastHandledCommandIndex: Long = 0,
    /** Id of our `clients`/`tabs` records (= FxA device id once registered). */
    val clientId: String? = null,
    /** Engines the user declined on the sign-in page (`declinedSyncEngines`). */
    val declinedEngines: List<String> = emptyList(),
    val sync: SyncState = SyncState(),
) {
    fun toJson(): String = AccountJson.encodeToString(serializer(), this)

    override fun toString(): String = "FxaAccount(uid=$uid, email=$email, deviceId=$deviceId, clientId=$clientId)"

    companion object {
        private val AccountJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        fun fromJson(json: String): FxaAccount = AccountJson.decodeFromString(serializer(), json)
    }
}

/** Data captured from `fxaccounts:login` (normal sign-in only; pairing never sends it). */
@Serializable
data class FxaLogin(val email: String?, val uid: String?, val sessionToken: String?, val verified: Boolean = false) {
    override fun toString(): String = "FxaLogin(email=$email, uid=$uid, verified=$verified)"
}

// ---------------------------------------------------------------------------------------------------------------
// Sync inputs

data class LocalData(
    val deviceName: String,
    /** Uploaded to the tabs collection under our client id. */
    val openTabs: List<LocalTab>,
    /** Visits to upload; on success their [LocalVisit.localId]s are returned in [SyncResult.uploadedHistoryIds]. */
    val historyToUpload: List<LocalVisit>,
    /** A first history download (or one from the start again) takes only records modified after this time (ms). */
    val historySince: Long?,
    /** Engines to run: "clients", "tabs", "history", "bookmarks", "spaces", "passwords". "tabs" implies "clients". */
    val engines: Set<String>,
    /** FxA device type: "tablet" or "mobile". */
    val deviceType: String = "tablet",
    val clientInfo: ClientInfo = ClientInfo(),
    /** Re-download bookmarks/passwords/spaces even if the server says they did not change. */
    val forceFullDownload: Boolean = false,
    /**
     * Collections ("bookmarks", "passwords", "spaces") to download in full this pass even if unchanged, e.g. when the app
     * lost its copy. "history" downloads it again from [historySince] (e.g. into a newly chosen history Space).
     */
    val forceDownload: Set<String> = emptySet(),
    /** Experimental, only used when [SyncOptions.enableZenSpacesWrites] is true. Cleartexts from [ZenSpaces.buildUploadRecords]. */
    val zenSpacesToUpload: List<kotlinx.serialization.json.JsonObject> = emptyList(),
    /** Delete one engine's local sync data before acknowledging wipeEngine. False keeps the command and aborts the pass.
     * Must be idempotent: a node reassignment can retry the pass and call the hook again. */
    val onWipeEngine: suspend (String) -> Boolean = { false },
)

/** Extra fields for our clients record (§5.2). */
data class ClientInfo(
    val application: String = "Strata",
    val appPackage: String? = null,
    val os: String = "Android",
    val device: String? = null,
    val version: String? = null,
)

data class LocalTab(
    val title: String,
    /** Back history, current URL first (at most 5 are sent). */
    val urlHistory: List<String>,
    val icon: String?,
    val lastUsedMs: Long,
    val inactive: Boolean = false,
    val pinned: Boolean = false,
)

data class LocalVisit(
    val localId: Long,
    val url: String,
    val title: String,
    /** (timeMs, transition 1..9). */
    val visits: List<Pair<Long, Int>>,
    /** Sync GUID if known (e.g. from [RemoteVisit.id]); otherwise one is derived from the URL. */
    val guid: String? = null,
)

data class SyncOptions(
    /** Advertise close-tabs (§6.5) when registering the device; only if the app acts on [CloseTabsCommand]. */
    val advertiseCloseTabs: Boolean = false,
    /** Re-upload our clients record at least this often (Zen hides clients idle > 7 days). */
    val clientsRefreshMs: Long = 24 * 3600 * 1000L,
    /** Re-upload an unchanged tabs record at least this often. */
    val tabsRefreshMs: Long = 24 * 3600 * 1000L,
    /** Ignore a stored server backoff (e.g. user pressed "Sync now"). */
    val ignoreBackoff: Boolean = false,
    /** Experimental and off: upload [LocalData.zenSpacesToUpload] to the spaces collection. */
    val enableZenSpacesWrites: Boolean = false,
    /** Max history records downloaded per pass (AS uses 5000). */
    val maxHistoryDownload: Int = 5000,
)

// ---------------------------------------------------------------------------------------------------------------
// Sync outputs

enum class EngineStatus {
    /** Downloaded (and uploaded where applicable). */
    SYNCED,
    /** Collection unchanged since the last pass; result field is null, keep your local copy. */
    UNCHANGED,
    /** Not in meta/global (Zen/desktop never enabled it), so not synced. */
    NOT_ON_SERVER,
    DECLINED,
    /** meta/global engine version differs from ours. */
    VERSION_MISMATCH,
    FAILED,
}

data class SyncResult(
    val account: FxaAccount,
    /** Other devices (our own record excluded), most recently active first. */
    val remoteClients: List<RemoteClient>,
    /** Full tree rooted at "places", or null when not fetched (see [engineStatus]). */
    val bookmarks: BookmarkNode?,
    val remoteHistory: List<RemoteVisit>,
    val uploadedHistoryIds: List<Long>,
    /** Decoded Zen spaces, or null when absent, disabled or unchanged (see [engineStatus]). */
    val zenSpaces: ZenSpaces?,
    /** Non-fatal per-engine errors. */
    val errors: List<String>,
    val engineStatus: Map<String, EngineStatus> = emptyMap(),
    /** Read-only logins, or null when not requested/unchanged. */
    val passwords: List<RemoteLogin>? = null,
    /** History records deleted on other devices. */
    val deletedHistoryIds: List<String> = emptyList(),
    /**
     * When each of [deletedHistoryIds] was deleted (server time, ms). Visits up to then are gone; a page visited here
     * since stays, with only those visits (they were uploaded again).
     */
    val deletedHistoryAtMs: Map<String, Long> = emptyMap(),
    /** Clients-engine commands addressed to us that the app should act on ("wipeEngine", "logout"). */
    val clientCommands: List<ClientCommand> = emptyList(),
    /** Engines whose local data was wiped during this pass; their collections were not synced again. */
    val wipedEngines: Set<String> = emptySet(),
)

data class RemoteClient(
    /** clients record id (= tabs record id). */
    val id: String,
    val name: String,
    /** Record `type`: desktop, mobile, tablet, vr, tv. */
    val type: String,
    val fxaDeviceId: String?,
    /** clients record server modification time (ms). */
    val lastModified: Long,
    val tabs: List<RemoteTab>,
    val formFactor: String? = null,
    val os: String? = null,
    val application: String? = null,
    val tabGroups: Map<String, RemoteTabGroup> = emptyMap(),
    /** True if the clients record is older than 7 days (desktop hides such clients). */
    val isStale: Boolean = false,
) {
    /** Desktop's icon rule: "desktop", "tablet" or "phone". */
    val deviceKind: String
        get() = when {
            type == "desktop" -> "desktop"
            formFactor?.contains("tablet") == true || type == "tablet" -> "tablet"
            else -> "phone"
        }
}

data class RemoteTab(
    val title: String,
    /** Current URL (urlHistory[0]). */
    val url: String,
    val icon: String?,
    /** ms since epoch. */
    val lastUsed: Long,
    val urlHistory: List<String> = listOf(url),
    val inactive: Boolean = false,
    val pinned: Boolean = false,
    val tabGroupId: String? = null,
)

data class RemoteTabGroup(val id: String, val name: String, val color: String, val collapsed: Boolean)

data class RemoteVisit(
    val url: String,
    val title: String,
    val lastVisitMs: Long,
    /** Sync GUID (pass back as [LocalVisit.guid]). */
    val id: String = "",
    /** (timeMs, transition). */
    val visits: List<Pair<Long, Int>> = emptyList(),
)

data class RemoteLogin(
    val id: String,
    val hostname: String,
    val formSubmitURL: String?,
    val httpRealm: String?,
    val username: String,
    val password: String,
    val usernameField: String = "",
    val passwordField: String = "",
    val timeCreated: Long? = null,
    val timePasswordChanged: Long? = null,
    val timeLastUsed: Long? = null,
    val timesUsed: Long? = null,
) {
    override fun toString(): String = "RemoteLogin(id=$id, hostname=$hostname, username=$username)"
}

data class ClientCommand(val command: String, val args: List<String?>, val flowId: String? = null)

enum class BookmarkType { FOLDER, BOOKMARK, QUERY, SEPARATOR }

@Serializable
data class BookmarkNode(
    /** Server record id ("places", "menu", "toolbar", "unfiled", "mobile", or a 12-char guid). */
    val guid: String,
    val type: BookmarkType,
    val title: String?,
    val url: String?,
    val parentGuid: String?,
    val children: List<BookmarkNode> = emptyList(),
    val dateAdded: Long? = null,
    val tags: List<String> = emptyList(),
    val keyword: String? = null,
    val description: String? = null,
) {
    fun find(id: String): BookmarkNode? = if (guid == id) this else children.firstNotNullOfOrNull { it.find(id) }
    fun flatten(): Sequence<BookmarkNode> = sequence {
        yield(this@BookmarkNode)
        children.forEach { yieldAll(it.flatten()) }
    }

    companion object {
        const val ROOT = "places"
        const val MENU = "menu"
        const val TOOLBAR = "toolbar"
        const val UNFILED = "unfiled"
        const val MOBILE = "mobile"

        /** Local Places GUID for a server record id. */
        fun placesGuid(serverId: String): String = when (serverId) {
            ROOT -> "root________"
            MENU -> "menu________"
            TOOLBAR -> "toolbar_____"
            UNFILED -> "unfiled_____"
            MOBILE -> "mobile______"
            else -> serverId
        }
    }
}

/** An incoming send-tab command (§6.5). */
data class ReceivedTab(
    /** The tab's current URL (last entry). */
    val url: String,
    val title: String,
    val senderDeviceId: String?,
    val senderName: String?,
    val entries: List<TabHistoryEntry> = emptyList(),
    val flowId: String? = null,
    val streamId: String? = null,
    val index: Long = 0,
)

@Serializable
data class TabHistoryEntry(val title: String = "", val url: String, val private: Boolean = false)

/** An incoming close-tabs command (only if [SyncOptions.advertiseCloseTabs]). */
data class CloseTabsCommand(val urls: List<String>, val senderDeviceId: String?, val index: Long)

data class FxaDevice(
    val id: String,
    val name: String,
    val type: String,
    val isCurrentDevice: Boolean,
    val lastAccessTime: Long?,
    val availableCommands: Map<String, String>,
) {
    val canReceiveTabs: Boolean get() = !isCurrentDevice && availableCommands.containsKey(SEND_TAB_COMMAND)
}

data class FxaProfile(val uid: String, val email: String?, val displayName: String?, val avatar: String?)

/** Fatal errors. Each carries the latest [account] (tokens may have been refreshed) — persist it if non-null. */
sealed class SyncException(message: String, cause: Throwable? = null, val account: FxaAccount? = null) :
    Exception(message, cause) {
    /** The refresh token is invalid or the account keys changed: the user must sign in again. */
    class AuthRequired(message: String, cause: Throwable? = null, account: FxaAccount? = null) :
        SyncException(message, cause, account)

    /** meta/global or crypto/keys is missing/unreadable: "Open Zen to finish setting up Sync". Nothing was written. */
    class SetupRequired(message: String, account: FxaAccount? = null) : SyncException(message, null, account)

    /** The server uses a newer storage/syncids version than this client. */
    class UpgradeRequired(message: String, account: FxaAccount? = null) : SyncException(message, null, account)

    /** Server asked us to back off until [untilMs]. */
    class Backoff(val untilMs: Long, message: String, account: FxaAccount? = null) : SyncException(message, null, account)

    /** Unexpected HTTP response. */
    class Http(val status: Int, val errno: Int?, message: String, account: FxaAccount? = null) :
        SyncException(message, null, account)

    /** Network failure (wraps the [java.io.IOException]); retry later. */
    class Network(message: String, cause: Throwable?, account: FxaAccount? = null) : SyncException(message, cause, account)

    /** A remote wipe could not be applied locally; its command remains on the server. */
    class WipeFailed(message: String, cause: Throwable? = null, account: FxaAccount? = null) :
        SyncException(message, cause, account)

    /** Sign-in finished without the expected tokens or keys. */
    class SignInFailed(message: String, cause: Throwable? = null) : SyncException(message, cause, null)
}
