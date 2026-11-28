package app.strata.sync

import app.strata.sync.crypto.B64
import app.strata.sync.crypto.Crypto
import app.strata.sync.crypto.EncryptedPayload
import app.strata.sync.crypto.Ece
import app.strata.sync.crypto.FxaKeys
import app.strata.sync.crypto.Jwe
import app.strata.sync.crypto.P256
import app.strata.sync.crypto.Pkce
import java.net.URLEncoder
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Incoming device commands (§6.3). */
data class DeviceCommands(val sendTabs: List<ReceivedTab>, val closeTabs: List<CloseTabsCommand>)

/**
 * Mozilla-account OAuth (WebChannel flavour), tokens, FxA device registration and device commands.
 * Every method that changes account state returns an updated [FxaAccount]; persist it.
 */
class FxaAuth(
    private val http: OkHttpClient,
    val config: FxaConfig = FxaConfig.PRODUCTION,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    // ---------------------------------------------------------------------------------------------- OAuth

    /**
     * Starts a sign-in (§1.3). Load [OAuthFlow.authorizeUrl] in the WebView with [WebChannelBridge].
     * Pass [email] to re-authenticate a known account (uses `/oauth/force_auth`).
     */
    fun beginOAuthFlow(entrypoint: String = "strata", email: String? = null): OAuthFlow {
        val base = if (email != null) config.content + "/oauth/force_auth" else config.authorizationEndpoint
        val leading = buildList {
            add("action" to "email")
            add("response_type" to "code")
            add("entrypoint" to entrypoint)
            add("service" to "sync")
            if (email != null) add("email" to email)
        }
        return buildFlow(base, leading, listOf(PROFILE_SCOPE, OLDSYNC_SCOPE), fragment = null, pairing = false)
    }

    /**
     * QR "Connect another device" (§1.7): [pairingUrl] is the scanned `https://accounts.firefox.com/pair#channel_id=..`.
     * Throws [IllegalArgumentException] if it is not from the configured content server.
     */
    fun beginPairingFlow(pairingUrl: String): OAuthFlow {
        val parsed = pairingUrl.trim().toHttpUrlOrNull() ?: throw IllegalArgumentException("Not a pairing URL")
        val content = config.content.toHttpUrl()
        require(parsed.scheme == content.scheme && parsed.host == content.host && parsed.port == content.port) {
            "Pairing URL is not from ${config.content}"
        }
        val fragment = pairingUrl.trim().substringAfter('#', "")
        require(fragment.contains("channel_id=") && fragment.contains("channel_key=")) { "Pairing URL has no channel" }
        val leading = listOf("entrypoint" to "webchannel-pairing", "service" to "sync")
        return buildFlow(
            config.content + "/pair/supp", leading, listOf(PROFILE_SCOPE, OLDSYNC_SCOPE, SESSION_SCOPE),
            fragment = fragment, pairing = true,
        )
    }

    private fun buildFlow(
        base: String, leading: List<Pair<String, String>>, scopes: List<String>, fragment: String?, pairing: Boolean,
    ): OAuthFlow {
        val state = Crypto.randomBase64Url(16)
        val verifier = Pkce.newVerifier()
        val kp = P256.generateKeyPair()
        val params = leading + listOf(
            "client_id" to config.clientId,
            "state" to state,
            "code_challenge_method" to "S256",
            "code_challenge" to Pkce.challenge(verifier),
            "access_type" to "offline",
            "keys_jwk" to P256.keysJwk(kp.public),
            "scope" to scopes.joinToString(" "),
            "context" to "oauth_webchannel_v1",
        )
        val sep = if (base.contains('?')) "&" else "?"
        val url = base + sep + params.joinToString("&") { (k, v) -> formEncode(k) + "=" + formEncode(v) } +
            (fragment?.let { "#$it" } ?: "")
        return OAuthFlow(state, verifier, B64.urlEncode(kp.private.encoded), url, scopes, pairing)
    }

    /**
     * Exchanges the `oauth_login` code (§2.1), decrypts `keys_jwe` (§2.4) and returns the new account.
     * [login] is what the page sent in `fxaccounts:login` (session token, uid, email), if anything.
     */
    suspend fun completeOAuthFlow(
        flow: OAuthFlow,
        code: String,
        state: String,
        login: FxaLogin? = null,
        declinedEngines: List<String> = emptyList(),
    ): FxaAccount {
        if (state != flow.state) throw SyncException.SignInFailed("OAuth state mismatch")
        val body = buildJsonObject {
            put("grant_type", "authorization_code")
            put("client_id", config.clientId)
            put("code", code)
            put("code_verifier", flow.codeVerifier)
        }
        val resp = fxa("POST", config.auth("v1/oauth/token"), body, login?.sessionToken?.let { FxaKeys.sessionTokenBearer(it) })
            .jsonObject
        val refreshToken = resp.str("refresh_token") ?: throw SyncException.SignInFailed("No refresh token in response")
        // From here on the account has a new connected client: if the sign-in still fails, remove it again.
        try {
            val jwe = resp.str("keys_jwe")
                ?: throw SyncException.SignInFailed("Sync keys were not released (keys_jwe missing); the account needs a password")
            val syncKey = try {
                val priv = P256.privateKeyFromPkcs8(B64.urlDecode(flow.ephemeralPrivateKeyPkcs8))
                val keys = SyncJson.parseToJsonElement(Jwe.decrypt(jwe, priv)).jsonObject
                val o = keys[OLDSYNC_SCOPE]?.jsonObject ?: throw SyncException.SignInFailed("keys_jwe has no oldsync key")
                ScopedKey(
                    k = o.str("k") ?: throw SyncException.SignInFailed("oldsync key has no k"),
                    kid = o.str("kid") ?: throw SyncException.SignInFailed("oldsync key has no kid"),
                    scope = o.str("scope") ?: OLDSYNC_SCOPE,
                    kty = o.str("kty") ?: "oct",
                ).also { require(it.keyBytes.size == 64) { "kSync must be 64 bytes" } }
            } catch (e: SyncException) {
                throw e
            } catch (e: Exception) {
                throw SyncException.SignInFailed("Could not decrypt keys_jwe: ${e.message}", e)
            }
            val scopes = resp.str("scope")?.split(' ')?.filter { it.isNotEmpty() } ?: flow.scopes
            var uid = login?.uid
            var email = login?.email
            val access = resp.str("access_token")
            if (access != null) {
                if (PROFILE_SCOPE in scopes) {
                    // A pairing sign-in gets its uid only from the profile: one failed fetch mustn't end it.
                    val tries = if (uid == null) 3 else 1
                    for (attempt in 1..tries) {
                        bestEffort {
                            val p = getProfile(access)
                            uid = p.uid
                            email = p.email ?: email
                        }
                        if (uid != null || attempt == tries) break
                        delay(500L * attempt)
                    }
                }
                // AS destroys this over-scoped access token; it is optional.
                bestEffort { fxa("POST", config.oauth("v1/destroy"), buildJsonObject { put("token", access) }, null) }
            }
            val accountUid = uid ?: throw SyncException.SignInFailed("Could not determine the account uid")
            return FxaAccount(
                uid = accountUid,
                email = email,
                refreshToken = refreshToken,
                syncKey = syncKey,
                sessionToken = resp.str("session_token") ?: login?.sessionToken,
                refreshTokenScopes = scopes,
                declinedEngines = declinedEngines,
            )
        } catch (e: Exception) {
            if (e !is CancellationException) {
                bestEffort { fxa("POST", config.oauth("v1/destroy"), buildJsonObject { put("refresh_token", refreshToken) }, null) }
            }
            throw e
        }
    }

    /** Convenience for [WebChannelBridge.Outcome.OAuthCode]. */
    suspend fun completeOAuthFlow(flow: OAuthFlow, outcome: WebChannelBridge.Outcome.OAuthCode): FxaAccount =
        completeOAuthFlow(flow, outcome.code, outcome.state, outcome.login, outcome.declinedEngines)

    // ---------------------------------------------------------------------------------------------- tokens

    /** An access token for [scope] (one scope per token), cached until 60 s before expiry (§2.2). */
    suspend fun accessToken(account: FxaAccount, scope: String = OLDSYNC_SCOPE): Pair<String, FxaAccount> =
        accessToken(account, scope, forceRefresh = false)

    suspend fun accessToken(account: FxaAccount, scope: String, forceRefresh: Boolean): Pair<String, FxaAccount> {
        val cached = account.accessTokens[scope]
        if (!forceRefresh && cached != null && cached.expiresAtMs - 60_000 > clock()) return cached.token to account
        val body = buildJsonObject {
            put("grant_type", "refresh_token")
            put("client_id", config.clientId)
            put("refresh_token", account.refreshToken)
            put("scope", scope)
        }
        val resp = fxa("POST", config.auth("v1/oauth/token"), body, null, reauthOn = setOf(400, 401, 403)).jsonObject
        val token = resp.str("access_token") ?: throw SyncException.Http(200, null, "token response has no access_token")
        val expiresIn = resp["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600
        val entry = CachedAccessToken(token, scope, clock() + expiresIn * 1000)
        return token to account.copy(accessTokens = account.accessTokens + (scope to entry))
    }

    /** After `fxaccounts:change_password`: mint a new refresh token from the new session token and re-register (§2.6). */
    suspend fun handlePasswordChange(account: FxaAccount, newSessionToken: String): FxaAccount {
        val scopes = account.refreshTokenScopes.ifEmpty { listOf(PROFILE_SCOPE, OLDSYNC_SCOPE) }
        val body = buildJsonObject {
            put("client_id", config.clientId)
            put("scope", scopes.joinToString(" "))
            put("grant_type", "fxa-credentials")
            put("access_type", "offline")
        }
        val resp = fxa("POST", config.auth("v1/oauth/token"), body, FxaKeys.sessionTokenBearer(newSessionToken)).jsonObject
        val rt = resp.str("refresh_token") ?: throw SyncException.SignInFailed("No refresh token in response")
        val updated = account.copy(
            refreshToken = rt, sessionToken = newSessionToken, accessTokens = emptyMap(), tokenServerToken = null,
            refreshTokenScopes = resp.str("scope")?.split(' ') ?: scopes, deviceId = null,
        )
        return registerOrUpdateDevice(
            updated, account.deviceName ?: "Strata", account.deviceType ?: "tablet",
            advertiseCloseTabs = CLOSE_TABS_COMMAND in account.registeredCommandsOrEmpty(),
        )
    }

    // ---------------------------------------------------------------------------------------------- devices

    /**
     * Registers (or updates) this device (§6.1) with send-tab command keys (§6.4). Keys are generated once and
     * regenerated only when the account's kid changes. The returned [FxaAccount.deviceId] is our clients-record id.
     */
    suspend fun registerOrUpdateDevice(
        account: FxaAccount,
        name: String,
        type: String = "tablet",
        advertiseCloseTabs: Boolean = false,
    ): FxaAccount {
        val kidHex = account.syncKey.kidHex
        val keys = account.commandKeys?.takeIf { it.kidHex == kidHex && it.sendTab.bundle != null && it.closeTabs.bundle != null }
            ?: generateCommandKeys(account.syncKey)
        val commands = buildJsonObject {
            put(SEND_TAB_COMMAND, keys.sendTab.bundle!!)
            if (advertiseCloseTabs) put(CLOSE_TABS_COMMAND, keys.closeTabs.bundle!!)
        }
        val body = buildJsonObject {
            put("name", name.take(255))
            put("type", type)
            put("availableCommands", commands)
        }
        val resp = fxa("POST", config.auth("v1/account/device"), body, "Bearer ${account.refreshToken}").jsonObject
        val id = resp.str("id") ?: account.deviceId ?: throw SyncException.Http(200, null, "device response has no id")
        return account.copy(deviceId = id, deviceName = name, deviceType = type, commandKeys = keys)
            .withRegisteredCommands(commands.keys.toList())
    }

    /** FxA devices of this account, excluding ones idle for more than 21 days (§6.2). */
    suspend fun getDevices(account: FxaAccount): List<FxaDevice> {
        val since = clock() - 21L * 24 * 3600 * 1000
        val url = config.auth("v1/account/devices").toHttpUrl().newBuilder()
            .addQueryParameter("filterIdleDevicesTimestamp", since.toString()).build().toString()
        val arr = fxa("GET", url, null, "Bearer ${account.refreshToken}").jsonArray
        return arr.mapNotNull { el ->
            val o = el as? JsonObject ?: return@mapNotNull null
            FxaDevice(
                id = o.str("id") ?: return@mapNotNull null,
                name = o.str("name") ?: "",
                type = o.str("type") ?: "desktop",
                isCurrentDevice = o["isCurrentDevice"]?.jsonPrimitive?.booleanOrNull ?: false,
                lastAccessTime = o["lastAccessTime"]?.jsonPrimitive?.longOrNull,
                availableCommands = (o["availableCommands"] as? JsonObject)
                    ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }?.toMap() ?: emptyMap(),
            )
        }
    }

    /** Polls send-tab commands (we cannot receive push); call on start/resume and every few minutes in foreground. */
    suspend fun pollDeviceCommands(account: FxaAccount): Pair<List<ReceivedTab>, FxaAccount> {
        val (cmds, updated) = pollCommands(account)
        return cmds.sendTabs to updated
    }

    /** Like [pollDeviceCommands] but also returns close-tabs commands. */
    suspend fun pollCommands(account: FxaAccount): Pair<DeviceCommands, FxaAccount> {
        var acct = account
        val tabs = mutableListOf<ReceivedTab>()
        val closes = mutableListOf<CloseTabsCommand>()
        var index = acct.lastHandledCommandIndex + 1
        for (page in 0 until 10) {
            val url = config.auth("v1/account/device/commands").toHttpUrl().newBuilder()
                .addQueryParameter("index", index.toString()).addQueryParameter("limit", "100").build().toString()
            val resp = fxa("GET", url, null, "Bearer ${acct.refreshToken}").jsonObject
            val messages = (resp["messages"] as? JsonArray).orEmpty()
            if (messages.isEmpty()) break
            for (m in messages) {
                val msg = m as? JsonObject ?: continue
                val msgIndex = msg["index"]?.jsonPrimitive?.longOrNull ?: 0
                val data = msg["data"] as? JsonObject ?: continue
                val sender = data.str("sender")
                val payload = data["payload"] as? JsonObject ?: continue
                when (data.str("command")) {
                    SEND_TAB_COMMAND -> decryptCommand(acct.commandKeys?.sendTab, payload)?.let { o ->
                        val entries = (o["entries"] as? JsonArray).orEmpty().mapNotNull { e ->
                            val eo = e as? JsonObject ?: return@mapNotNull null
                            TabHistoryEntry(eo.str("title") ?: "", eo.str("url") ?: return@mapNotNull null,
                                eo["private"]?.jsonPrimitive?.booleanOrNull ?: false)
                        }
                        val current = entries.lastOrNull() ?: return@let
                        tabs += ReceivedTab(current.url, current.title, sender, null, entries, o.str("flowID"), o.str("streamID"), msgIndex)
                    }
                    CLOSE_TABS_COMMAND -> decryptCommand(acct.commandKeys?.closeTabs, payload)?.let { o ->
                        val urls = (o["urls"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                        if (urls.isNotEmpty()) closes += CloseTabsCommand(urls, sender, msgIndex)
                    }
                    else -> Unit // unknown command: skip, like AS
                }
            }
            val respIndex = resp["index"]?.jsonPrimitive?.longOrNull
                ?: messages.maxOf { (it as? JsonObject)?.get("index")?.jsonPrimitive?.longOrNull ?: 0 }
            acct = acct.copy(lastHandledCommandIndex = maxOf(acct.lastHandledCommandIndex, respIndex))
            if (resp["last"]?.jsonPrimitive?.booleanOrNull != false) break
            index = respIndex + 1
        }
        val named = if (tabs.any { it.senderDeviceId != null }) {
            val devices = try { getDevices(acct) } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
            tabs.map { t -> t.copy(senderName = devices.firstOrNull { it.id == t.senderDeviceId }?.name) }
        } else {
            tabs
        }
        return DeviceCommands(named, closes) to acct
    }

    private fun decryptCommand(keys: CommandKeyPair?, payload: JsonObject): JsonObject? {
        if (keys == null) return null
        val encrypted = payload.str("encrypted") ?: return null
        return try {
            val pt = Ece.decrypt(
                B64.urlDecode(encrypted),
                P256.privateKeyFromPkcs8(B64.urlDecode(keys.privateKeyPkcs8)),
                B64.urlDecode(keys.publicKey),
                B64.urlDecode(keys.authSecret),
            )
            SyncJson.parseToJsonElement(String(pt, Charsets.UTF_8)).jsonObject
        } catch (e: Exception) {
            null // encrypted to old keys or malformed: skip, like AS
        }
    }

    /** Sends a tab to another device (§6.6). */
    suspend fun sendTab(account: FxaAccount, targetDeviceId: String, url: String, title: String) {
        val target = getDevices(account).firstOrNull { it.id == targetDeviceId }
            ?: throw IllegalArgumentException("Unknown device $targetDeviceId")
        val bundleJson = target.availableCommands[SEND_TAB_COMMAND]
            ?: throw IllegalArgumentException("Device ${target.name} cannot receive tabs")
        val bundle = SyncJson.parseToJsonElement(bundleJson).jsonObject
        if (bundle.str("kid") != account.syncKey.kidHex) {
            throw IllegalStateException("Target Send Tab key ID is different from ours")
        }
        val inner = SyncJson.parseToJsonElement(account.syncKey.bundle.decrypt(EncryptedPayload.fromJsonObject(bundle))).jsonObject
        val payload = buildJsonObject {
            put("entries", buildJsonArray {
                add(buildJsonObject { put("title", title); put("url", url); put("private", false) })
            })
            put("flowID", Crypto.randomBase64Url(9))
            put("streamID", Crypto.randomBase64Url(9))
        }
        val body = Ece.encrypt(
            payload.toString().toByteArray(Charsets.UTF_8),
            B64.urlDecode(inner.str("publicKey")!!),
            B64.urlDecode(inner.str("authSecret")!!),
        )
        fxa(
            "POST", config.auth("v1/account/devices/invoke_command"),
            buildJsonObject {
                put("command", SEND_TAB_COMMAND)
                put("target", targetDeviceId)
                put("payload", buildJsonObject { put("encrypted", B64.urlEncode(body)) })
            },
            "Bearer ${account.refreshToken}",
        )
    }

    /** Profile (uid, email, ...) using a `profile`-scoped access token. */
    suspend fun fetchProfile(account: FxaAccount): Pair<FxaProfile, FxaAccount> {
        val (token, acct) = accessToken(account, PROFILE_SCOPE)
        val p = getProfile(token)
        return p to acct.copy(email = p.email ?: acct.email)
    }

    private suspend fun getProfile(accessToken: String): FxaProfile {
        val o = fxa("GET", config.userinfoEndpoint, null, "Bearer $accessToken").jsonObject
        return FxaProfile(
            uid = o.str("uid") ?: o.str("sub") ?: throw SyncException.Http(200, null, "profile has no uid"),
            email = o.str("email"),
            displayName = o.str("displayName"),
            avatar = o.str("avatar"),
        )
    }

    /** Best-effort sign-out (§6.7): destroys the FxA device and the refresh token. Never throws (except cancellation). */
    suspend fun signOut(account: FxaAccount) {
        account.deviceId?.let { id ->
            bestEffort {
                fxa("POST", config.auth("v1/account/device/destroy"), buildJsonObject { put("id", id) }, "Bearer ${account.refreshToken}")
            }
        }
        bestEffort {
            fxa("POST", config.oauth("v1/destroy"), buildJsonObject { put("refresh_token", account.refreshToken) }, null)
        }
    }

    // ---------------------------------------------------------------------------------------------- helpers

    private fun generateCommandKeys(key: ScopedKey): CommandKeys {
        val kidHex = key.kidHex
        fun pair(): CommandKeyPair {
            val kp = P256.generateKeyPair()
            val pub = B64.urlEncode(P256.uncompressed(kp.public))
            val auth = B64.urlEncode(Crypto.randomBytes(16))
            val enc = key.bundle.encrypt(buildJsonObject { put("publicKey", pub); put("authSecret", auth) }.toString())
            val bundle = buildJsonObject {
                put("kid", kidHex); put("IV", enc.iv); put("hmac", enc.hmac); put("ciphertext", enc.ciphertext)
            }.toString()
            return CommandKeyPair(B64.urlEncode(kp.private.encoded), pub, auth, bundle)
        }
        return CommandKeys(kidHex, pair(), pair())
    }

    internal suspend fun fxa(
        method: String,
        url: String,
        body: JsonObject?,
        authorization: String?,
        reauthOn: Set<Int> = setOf(401),
    ): JsonElement {
        val rb = Request.Builder().url(url).header("Accept", "application/json")
        if (authorization != null) rb.header("Authorization", authorization)
        rb.method(method, body?.toString()?.toByteArray(Charsets.UTF_8)?.toRequestBody(JSON_MEDIA))
        val r = http.newCall(rb.build()).await()
        if (r.code in 200..299) {
            return if (r.body.isBlank()) JsonObject(emptyMap()) else SyncJson.parseToJsonElement(r.body)
        }
        val err = try { SyncJson.parseToJsonElement(r.body) as? JsonObject } catch (e: Exception) { null }
        val errno = err?.get("errno")?.jsonPrimitive?.longOrNull?.toInt()
        val message = err?.str("message") ?: "HTTP ${r.code}"
        val path = url.toHttpUrlOrNull()?.encodedPath ?: url
        when {
            r.code == 429 || r.code == 503 -> {
                val retry = r.header("Retry-After")?.trim()?.toLongOrNull() ?: 10
                throw SyncException.Backoff(clock() + retry * 1000, "$path: $message (retry after ${retry}s)")
            }
            r.code in reauthOn -> throw SyncException.AuthRequired("$path: $message (errno $errno)")
            else -> throw SyncException.Http(r.code, errno, "$path: $message")
        }
    }

    private suspend fun bestEffort(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // ignored
        }
    }

    private fun formEncode(s: String): String = URLEncoder.encode(s, "UTF-8")

    internal companion object {
        val JSON_MEDIA = "application/json".toMediaType()
    }
}

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun FxaAccount.registeredCommandsOrEmpty(): List<String> = registeredCommands
internal fun FxaAccount.withRegisteredCommands(cmds: List<String>): FxaAccount = copy(registeredCommands = cmds)
