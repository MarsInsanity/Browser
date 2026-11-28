package app.strata.sync

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Mozilla-account server endpoints (§1.1). All URLs are base URLs without a trailing slash:
 * - [authUrl] = `auth_server_base_url` (endpoints are `authUrl + "/v1/..."`)
 * - [oauthUrl] = `oauth_server_base_url` (`/v1/destroy`)
 * - [tokenServerUrl] = `sync_tokenserver_base_url` (`/1.0/sync/1.5` is appended if missing)
 * - [profileUrl] = `profile_server_base_url`
 */
data class FxaConfig(
    val contentUrl: String,
    val authUrl: String,
    val oauthUrl: String,
    val tokenServerUrl: String,
    val profileUrl: String,
    /** OAuth client id. Only Mozilla's native ids are released Sync keys (§0.1, §9.1). */
    val clientId: String = FENIX_CLIENT_ID,
    /** openid `authorization_endpoint`. */
    val authorizationEndpoint: String = contentUrl.trimEnd('/') + "/authorization",
    /** openid `userinfo_endpoint`. */
    val userinfoEndpoint: String = profileUrl.trimEnd('/') + "/v1/profile",
) {
    internal val content get() = contentUrl.trimEnd('/')
    internal fun auth(path: String) = authUrl.trimEnd('/') + "/" + path.trimStart('/')
    internal fun oauth(path: String) = oauthUrl.trimEnd('/') + "/" + path.trimStart('/')

    /** Tokenserver endpoint, as AS `fixup_server_url` derives it. */
    val tokenServerEndpoint: String
        get() {
            val u = tokenServerUrl.trimEnd('/')
            return if (u.endsWith("1.0/sync/1.5")) u else "$u/1.0/sync/1.5"
        }

    companion object {
        const val FENIX_CLIENT_ID = "a2270f727f45f648"

        val PRODUCTION = FxaConfig(
            contentUrl = "https://accounts.firefox.com",
            authUrl = "https://api.accounts.firefox.com",
            oauthUrl = "https://oauth.accounts.firefox.com",
            tokenServerUrl = "https://token.services.mozilla.com",
            profileUrl = "https://profile.accounts.firefox.com",
        )

        /**
         * Reads `/.well-known/fxa-client-configuration` (required) and `/.well-known/openid-configuration`
         * (optional; supplies the authorization and userinfo endpoints) from [contentUrl].
         */
        suspend fun discover(http: OkHttpClient, contentUrl: String = "https://accounts.firefox.com"): FxaConfig {
            val base = contentUrl.trimEnd('/')
            val client = http.newCall(
                Request.Builder().url("$base/.well-known/fxa-client-configuration").header("Accept", "application/json").build(),
            ).await()
            if (client.code != 200) throw SyncException.Http(client.code, null, "fxa-client-configuration: HTTP ${client.code}")
            val c = SyncJson.parseToJsonElement(client.body).jsonObject
            fun field(name: String) = c[name]?.jsonPrimitive?.content?.trimEnd('/')
                ?: throw SyncException.Http(200, null, "fxa-client-configuration has no $name")
            val auth = field("auth_server_base_url")
            val oauth = field("oauth_server_base_url")
            val profile = field("profile_server_base_url")
            val token = field("sync_tokenserver_base_url")
            var authorization = "$base/authorization"
            var userinfo = "$profile/v1/profile"
            try {
                val oidc = http.newCall(
                    Request.Builder().url("$base/.well-known/openid-configuration").header("Accept", "application/json").build(),
                ).await()
                if (oidc.code == 200) {
                    val o = SyncJson.parseToJsonElement(oidc.body).jsonObject
                    o["authorization_endpoint"]?.jsonPrimitive?.content?.let { authorization = it }
                    o["userinfo_endpoint"]?.jsonPrimitive?.content?.let { userinfo = it }
                }
            } catch (e: java.io.IOException) {
                // Optional document; keep the derived defaults.
            }
            return FxaConfig(
                contentUrl = base, authUrl = auth, oauthUrl = oauth, tokenServerUrl = token, profileUrl = profile,
                authorizationEndpoint = authorization, userinfoEndpoint = userinfo,
            )
        }
    }
}
