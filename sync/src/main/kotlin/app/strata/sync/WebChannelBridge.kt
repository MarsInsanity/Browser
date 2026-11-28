package app.strata.sync

import java.net.URLDecoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Drives the accounts.firefox.com sign-in page inside an Android WebView (FxA WebChannel, §1.4–§1.6).
 *
 * The app injects [INJECTED_SCRIPT] at document start on the FxA content origin only (e.g.
 * `WebViewCompat.addDocumentStartJavaScript(webView, INJECTED_SCRIPT, setOf(origin))`) and exposes a JS object named
 * [JS_OBJECT_NAME] (`StrataFxa`) with `postMessage(String)` (e.g. `WebViewCompat.addWebMessageListener(webView,
 * "StrataFxa", setOf(origin), ...)`). Every string the page posts goes to [onMessage]; a non-null
 * [Reply.responseJson] is sent back either with `replyProxy.postMessage(responseJson)` (the script forwards
 * `message` events of `StrataFxa`) or with `webView.evaluateJavascript(replyScript(responseJson), null)`.
 * Accept messages only from the main frame of the configured https content origin.
 */
class WebChannelBridge(
    val flow: OAuthFlow,
    val supportedEngines: List<String>,
    /** The account already signed in (re-authentication), used for can_link_account and fxa_status. */
    private val signedInAccount: FxaAccount? = null,
) {
    /** Data from the last `fxaccounts:login` message (session token for the code exchange). */
    @Volatile
    var login: FxaLogin? = null
        private set

    data class Reply(val responseJson: String?, val outcome: Outcome?)

    sealed interface Outcome {
        /** Sign-in finished: pass to [FxaAuth.completeOAuthFlow], then close the WebView. */
        data class OAuthCode(
            val code: String,
            val state: String,
            val declinedEngines: List<String>,
            /** "signin", "signup" or "pairing". */
            val action: String = "signin",
            val login: FxaLogin? = null,
            val offeredEngines: List<String> = emptyList(),
        ) : Outcome {
            override fun toString(): String = "OAuthCode(action=$action, declinedEngines=$declinedEngines)"
        }

        /** The page asked to link an account that differs from the signed-in one; we refused. Close the WebView. */
        data object Cancelled : Outcome

        /** `fxaccounts:login`: the page holds a session (not yet the OAuth code). No action needed. */
        data class LoggedIn(val login: FxaLogin) : Outcome

        /** `fxaccounts:change_password`: call [FxaAuth.handlePasswordChange] with the new session token. */
        data class PasswordChanged(val login: FxaLogin) : Outcome

        /** `fxaccounts:logout` / `fxaccounts:delete`: sign out locally if [uid] is our account. */
        data class LoggedOut(val uid: String?) : Outcome

        data object ProfileChanged : Outcome

        /** `fxaccounts:sync_preferences`: open the app's sync settings. */
        data object OpenSyncSettings : Outcome

        data class Error(val message: String) : Outcome
    }

    fun onMessage(json: String): Reply {
        val detail = parseDetail(json) ?: return NONE
        if (detail.str("id") != CHANNEL_ID) return NONE
        val message = detail["message"] as? JsonObject ?: return NONE
        val command = message.str("command") ?: return NONE
        val messageId = message.str("messageId") ?: ""
        val data = message["data"] as? JsonObject ?: JsonObject(emptyMap())
        return when (command) {
            "fxaccounts:loaded" -> NONE
            "fxaccounts:fxa_status" -> Reply(response(command, messageId, statusData()), null)
            "fxaccounts:can_link_account" -> {
                val ok = canLink(data)
                Reply(response(command, messageId, buildJsonObject { put("ok", ok) }), if (ok) null else Outcome.Cancelled)
            }
            "fxaccounts:login" -> {
                val l = loginFrom(data)
                login = l
                Reply(null, Outcome.LoggedIn(l))
            }
            "fxaccounts:oauth_login" -> {
                val code = data.str("code")
                val state = data.str("state")
                when {
                    code.isNullOrEmpty() || state.isNullOrEmpty() -> Reply(null, Outcome.Error("oauth_login without code/state"))
                    state != flow.state -> Reply(null, Outcome.Error("oauth_login state does not match this sign-in"))
                    else -> Reply(
                        null,
                        Outcome.OAuthCode(
                            code = code,
                            state = state,
                            declinedEngines = data.strings("declinedSyncEngines"),
                            action = data.str("action") ?: "signin",
                            login = login,
                            offeredEngines = data.strings("offeredSyncEngines"),
                        ),
                    )
                }
            }
            "fxaccounts:change_password" -> {
                val l = loginFrom(data)
                login = l
                Reply(null, Outcome.PasswordChanged(l))
            }
            "fxaccounts:logout", "fxaccounts:delete" -> Reply(null, Outcome.LoggedOut(data.str("uid")))
            "profile:change" -> Reply(null, Outcome.ProfileChanged)
            "fxaccounts:sync_preferences" -> {
                // Fenix replies without a command.
                val signedIn = signedInAccount != null || login != null
                val resp = buildJsonObject {
                    put("id", CHANNEL_ID)
                    put("message", buildJsonObject { put("data", buildJsonObject { put("ok", signedIn) }) })
                }
                Reply(resp.toString(), Outcome.OpenSyncSettings)
            }
            "fxaccounts:oauth_flow_is_active" -> Reply(response(command, messageId, buildJsonObject { put("isActive", true) }), null)
            "fxaccounts:oauth_flow_begin" -> {
                val p = flowParams()
                val keys = listOf("action", "response_type", "access_type", "scope", "client_id", "state", "code_challenge", "code_challenge_method", "keys_jwk")
                val d = buildJsonObject {
                    put("action", p["action"] ?: "email")
                    put("response_type", "code")
                    put("access_type", "offline")
                    keys.drop(3).forEach { k -> p[k]?.let { put(k, it) } }
                }
                Reply(response(command, messageId, d), null)
            }
            "fxaccounts:pair_oauth_start" -> {
                val p = flowParams()
                val names = listOf("state", "scope", "code_challenge", "code_challenge_method", "keys_jwk")
                if (names.any { p[it] == null }) {
                    Reply(response(command, messageId, errorData("Failed to begin a pairing OAuth flow")), null)
                } else {
                    Reply(response(command, messageId, buildJsonObject { names.forEach { put(it, p[it]!!) } }), null)
                }
            }
            else -> {
                // Same as Fenix: data.error as a string, no command.
                val resp = buildJsonObject {
                    put("id", CHANNEL_ID)
                    put("message", buildJsonObject {
                        put("data", buildJsonObject { put("error", "Unrecognized FxAccountsWebChannel command: $command") })
                    })
                }
                Reply(resp.toString(), null)
            }
        }
    }

    private fun statusData(): JsonObject = buildJsonObject {
        put("capabilities", buildJsonObject {
            put("engines", buildJsonArray { supportedEngines.forEach { add(JsonPrimitive(it)) } })
            put("choose_what_to_sync", true)
            put("can_link_account_uid", true)
        })
        val acct = signedInAccount
        val session = acct?.sessionToken
        if (acct != null && session != null) {
            put("signedInUser", buildJsonObject {
                put("sessionToken", session)
                put("email", acct.email)
                put("uid", acct.uid)
                put("verified", true)
            })
        } else {
            put("signedInUser", JsonNull)
        }
    }

    private fun canLink(data: JsonObject): Boolean {
        val acct = signedInAccount ?: return true
        val uid = data.str("uid")
        return if (!uid.isNullOrEmpty()) uid == acct.uid else data.str("email") == acct.email
    }

    private fun loginFrom(data: JsonObject) = FxaLogin(
        email = data.str("email"),
        uid = data.str("uid"),
        sessionToken = data.str("sessionToken"),
        verified = (data["verified"] as? JsonPrimitive)?.booleanOrNull ?: false,
    )

    private fun flowParams(): Map<String, String> {
        val query = flow.authorizeUrl.substringAfter('?', "").substringBefore('#')
        return query.split('&').filter { it.isNotEmpty() }.associate { kv ->
            val k = URLDecoder.decode(kv.substringBefore('='), "UTF-8")
            val v = URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8")
            k to v
        }
    }

    private fun parseDetail(json: String): JsonObject? {
        var el: JsonElement = try { SyncJson.parseToJsonElement(json) } catch (e: Exception) { return null }
        // Tolerate a double-encoded detail (string containing JSON).
        if (el is JsonPrimitive && el.isString) {
            el = try { SyncJson.parseToJsonElement(el.content) } catch (e: Exception) { return null }
        }
        return el as? JsonObject
    }

    private fun JsonObject.strings(key: String): List<String> =
        (this[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }

    companion object {
        const val CHANNEL_ID = "account_updates"

        /** Name of the JS object the app exposes (web message listener or @JavascriptInterface). */
        const val JS_OBJECT_NAME = "StrataFxa"

        private val NONE = Reply(null, null)

        /**
         * Inject at document start on the FxA origin only. Page → app: forwards each `WebChannelMessageToChrome`
         * `event.detail` (string or object, normalized to a JSON string) to `window.StrataFxa.postMessage(json)`.
         * App → page: `window.__strataFxaReply(json)` (also wired to `StrataFxa` "message" events) dispatches
         * `WebChannelMessageToContent` with the JSON string as `detail`, as Firefox for Android does.
         */
        val INJECTED_SCRIPT: String = """
            (function () {
              if (window.__strataFxaInstalled) return;
              var bridge = window.$JS_OBJECT_NAME;
              if (!bridge || typeof bridge.postMessage !== 'function') return;
              window.__strataFxaInstalled = true;
              window.__strataFxaReply = function (msg) {
                var detail;
                try { detail = typeof msg === 'string' ? msg : JSON.stringify(msg); } catch (e) { return; }
                window.dispatchEvent(new CustomEvent('WebChannelMessageToContent', { detail: detail }));
              };
              if (typeof bridge.addEventListener === 'function') {
                bridge.addEventListener('message', function (ev) { window.__strataFxaReply(ev.data); });
              }
              window.addEventListener('WebChannelMessageToChrome', function (e) {
                var json;
                try { json = typeof e.detail === 'string' ? e.detail : JSON.stringify(e.detail); } catch (err) { return; }
                if (typeof json === 'string') bridge.postMessage(json);
              });
            })();
        """.trimIndent()

        /** JavaScript for `evaluateJavascript` that delivers [responseJson] to the page. */
        fun replyScript(responseJson: String): String {
            val literal = JsonPrimitive(responseJson).toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
            return "window.__strataFxaReply && window.__strataFxaReply($literal);"
        }

        private fun response(command: String, messageId: String, data: JsonObject): String = buildJsonObject {
            put("id", CHANNEL_ID)
            put("message", buildJsonObject {
                put("command", command)
                put("messageId", messageId)
                put("data", data)
            })
        }.toString()

        private fun errorData(message: String) = buildJsonObject { put("error", buildJsonObject { put("message", message) }) }
    }
}
