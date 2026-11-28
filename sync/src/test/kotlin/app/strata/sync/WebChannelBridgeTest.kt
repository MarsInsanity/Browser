package app.strata.sync

import app.strata.sync.crypto.B64
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebChannelBridgeTest {
    private val auth = FxaAuth(OkHttpClient())
    private val flow = auth.beginOAuthFlow()
    private val engines = listOf("bookmarks", "history", "passwords", "tabs")

    /** What the page dispatches: a JSON *string* detail. */
    private fun page(command: String, data: JsonObject, messageId: String = "17642880001231", channel: String = "account_updates") =
        buildJsonObject {
            put("id", channel)
            put("message", buildJsonObject { put("command", command); put("data", data); put("messageId", messageId) })
        }.toString()

    private fun parse(s: String) = SyncJson.parseToJsonElement(s).jsonObject

    @Test fun scriptedLoginConversation() {
        val bridge = WebChannelBridge(flow, engines)

        // 0. loaded: ignored.
        assertEquals(WebChannelBridge.Reply(null, null), bridge.onMessage(page("fxaccounts:loaded", buildJsonObject { })))

        // 1. fxa_status -> status reply echoing command + messageId.
        val status = bridge.onMessage(page("fxaccounts:fxa_status", buildJsonObject {
            put("service", "sync"); put("isPairing", false); put("context", "oauth_webchannel_v1")
        }, messageId = "111"))
        assertNull(status.outcome)
        val s = parse(status.responseJson!!)
        assertEquals("account_updates", s["id"]!!.jsonPrimitive.content)
        val sm = s["message"]!!.jsonObject
        assertEquals("fxaccounts:fxa_status", sm["command"]!!.jsonPrimitive.content)
        assertEquals("111", sm["messageId"]!!.jsonPrimitive.content)
        val data = sm["data"]!!.jsonObject
        val caps = data["capabilities"]!!.jsonObject
        assertEquals(engines, caps["engines"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(true, caps["choose_what_to_sync"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(true, caps["can_link_account_uid"]!!.jsonPrimitive.content.toBoolean())
        assertFalse(caps.containsKey("pairing"))
        assertFalse(caps.containsKey("pairingVersion"))
        assertEquals(JsonNull, data["signedInUser"])

        // 2. can_link_account -> ok:true (nobody signed in).
        val link = bridge.onMessage(page("fxaccounts:can_link_account", buildJsonObject { put("email", "a@b.c") }, "222"))
        assertNull(link.outcome)
        val lm = parse(link.responseJson!!)["message"]!!.jsonObject
        assertEquals("fxaccounts:can_link_account", lm["command"]!!.jsonPrimitive.content)
        assertEquals("222", lm["messageId"]!!.jsonPrimitive.content)
        assertEquals("true", lm["data"]!!.jsonObject["ok"]!!.jsonPrimitive.content)

        // 3. login -> no reply, session captured.
        val session = "ab".repeat(32)
        val login = bridge.onMessage(page("fxaccounts:login", buildJsonObject {
            put("email", "a@b.c"); put("sessionToken", session); put("uid", "cd".repeat(16)); put("verified", true)
            put("services", buildJsonObject { put("sync", buildJsonObject { }) })
        }))
        assertNull(login.responseJson)
        assertEquals(session, (login.outcome as WebChannelBridge.Outcome.LoggedIn).login.sessionToken)
        assertEquals(session, bridge.login?.sessionToken)

        // 4. oauth_login -> OAuthCode, no reply.
        val code = "ef".repeat(32)
        val done = bridge.onMessage(page("fxaccounts:oauth_login", buildJsonObject {
            put("action", "signin"); put("code", code); put("state", flow.state)
            put("redirect", "urn:ietf:wg:oauth:2.0:oob:oauth-redirect-webchannel")
            put("scope", "profile $OLDSYNC_SCOPE")
            put("declinedSyncEngines", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("passwords")) })
            put("offeredSyncEngines", kotlinx.serialization.json.buildJsonArray { add(JsonPrimitive("tabs")); add(JsonPrimitive("passwords")) })
        }))
        assertNull(done.responseJson)
        val outcome = done.outcome as WebChannelBridge.Outcome.OAuthCode
        assertEquals(code, outcome.code)
        assertEquals(flow.state, outcome.state)
        assertEquals(listOf("passwords"), outcome.declinedEngines)
        assertEquals(listOf("tabs", "passwords"), outcome.offeredEngines)
        assertEquals("signin", outcome.action)
        assertEquals(session, outcome.login?.sessionToken)
        assertFalse(outcome.toString().contains(code))
    }

    @Test fun acceptsObjectAndDoubleEncodedDetails() {
        val bridge = WebChannelBridge(flow, engines)
        val raw = page("fxaccounts:can_link_account", buildJsonObject { put("email", "a@b.c") })
        val doubleEncoded = JsonPrimitive(raw).toString()
        assertTrue(bridge.onMessage(doubleEncoded).responseJson!!.contains("\"ok\":true"))
    }

    @Test fun ignoresOtherChannelsAndMalformedInput() {
        val bridge = WebChannelBridge(flow, engines)
        assertEquals(WebChannelBridge.Reply(null, null), bridge.onMessage(page("fxaccounts:fxa_status", buildJsonObject { }, channel = "other")))
        assertEquals(WebChannelBridge.Reply(null, null), bridge.onMessage("not json"))
        assertEquals(WebChannelBridge.Reply(null, null), bridge.onMessage("""{"id":"account_updates"}"""))
    }

    @Test fun oauthLoginWithForeignStateIsAnError() {
        val bridge = WebChannelBridge(flow, engines)
        val r = bridge.onMessage(page("fxaccounts:oauth_login", buildJsonObject { put("code", "x"); put("state", "other") }))
        assertTrue(r.outcome is WebChannelBridge.Outcome.Error)
    }

    @Test fun signedInAccountIsReportedAndMismatchCancels() {
        val acct = FxaAccount("uid-1", "me@example.com", "rt", ScopedKey(B64.urlEncode(ByteArray(64)), "1-AAAA"), sessionToken = "aa".repeat(32))
        val bridge = WebChannelBridge(flow, engines, acct)
        val status = parse(bridge.onMessage(page("fxaccounts:fxa_status", buildJsonObject { })).responseJson!!)
        val user = status["message"]!!.jsonObject["data"]!!.jsonObject["signedInUser"]!!.jsonObject
        assertEquals("uid-1", user["uid"]!!.jsonPrimitive.content)
        assertEquals("aa".repeat(32), user["sessionToken"]!!.jsonPrimitive.content)

        val same = bridge.onMessage(page("fxaccounts:can_link_account", buildJsonObject { put("email", "other@example.com"); put("uid", "uid-1") }))
        assertTrue(same.responseJson!!.contains("\"ok\":true"))
        val other = bridge.onMessage(page("fxaccounts:can_link_account", buildJsonObject { put("email", "me@example.com"); put("uid", "uid-2") }))
        assertTrue(other.responseJson!!.contains("\"ok\":false"))
        assertEquals(WebChannelBridge.Outcome.Cancelled, other.outcome)
    }

    @Test fun otherCommands() {
        val bridge = WebChannelBridge(flow, engines)
        val unknown = parse(bridge.onMessage(page("fxaccounts:something_new", buildJsonObject { })).responseJson!!)
        assertEquals("Unrecognized FxAccountsWebChannel command: fxaccounts:something_new",
            unknown["message"]!!.jsonObject["data"]!!.jsonObject["error"]!!.jsonPrimitive.content)

        val prefs = bridge.onMessage(page("fxaccounts:sync_preferences", buildJsonObject { put("ok", true) }))
        assertEquals(WebChannelBridge.Outcome.OpenSyncSettings, prefs.outcome)
        assertEquals("""{"id":"account_updates","message":{"data":{"ok":false}}}""", prefs.responseJson)

        val active = parse(bridge.onMessage(page("fxaccounts:oauth_flow_is_active", buildJsonObject { })).responseJson!!)
        assertEquals("true", active["message"]!!.jsonObject["data"]!!.jsonObject["isActive"]!!.jsonPrimitive.content)

        val pair = parse(bridge.onMessage(page("fxaccounts:pair_oauth_start", buildJsonObject { }, "9")).responseJson!!)["message"]!!.jsonObject
        val pd = pair["data"]!!.jsonObject
        assertEquals(flow.state, pd["state"]!!.jsonPrimitive.content)
        assertEquals("S256", pd["code_challenge_method"]!!.jsonPrimitive.content)
        assertEquals("profile $OLDSYNC_SCOPE", pd["scope"]!!.jsonPrimitive.content)
        assertEquals(168, pd["keys_jwk"]!!.jsonPrimitive.content.length)

        val begin = parse(bridge.onMessage(page("fxaccounts:oauth_flow_begin", buildJsonObject { })).responseJson!!)["message"]!!.jsonObject["data"]!!.jsonObject
        assertEquals("a2270f727f45f648", begin["client_id"]!!.jsonPrimitive.content)
        assertEquals("offline", begin["access_type"]!!.jsonPrimitive.content)

        assertEquals(WebChannelBridge.Outcome.LoggedOut("u1"), bridge.onMessage(page("fxaccounts:logout", buildJsonObject { put("uid", "u1") })).outcome)
        val pw = bridge.onMessage(page("fxaccounts:change_password", buildJsonObject { put("sessionToken", "ff".repeat(32)); put("uid", "u1") }))
        assertEquals("ff".repeat(32), (pw.outcome as WebChannelBridge.Outcome.PasswordChanged).login.sessionToken)
    }

    @Test fun injectedScriptAndReplyScript() {
        val js = WebChannelBridge.INJECTED_SCRIPT
        assertEquals("StrataFxa", WebChannelBridge.JS_OBJECT_NAME)
        assertTrue(js.contains("window.StrataFxa"))
        assertTrue(js.contains("WebChannelMessageToChrome"))
        assertTrue(js.contains("WebChannelMessageToContent"))
        assertTrue(js.contains("window.__strataFxaReply"))
        assertTrue(js.contains("JSON.stringify(e.detail)"))
        val reply = """{"id":"account_updates","message":{"data":{"x":"a\"b "}}}"""
        val script = WebChannelBridge.replyScript(reply)
        assertTrue(script.startsWith("window.__strataFxaReply && window.__strataFxaReply(\""))
        assertFalse(script.contains(" "))
        // The argument is a JSON string literal that decodes back to the reply.
        val literal = script.substringAfter("window.__strataFxaReply(").removeSuffix(");")
        assertEquals(reply, SyncJson.parseToJsonElement(literal.replace("\\u2028", " ")).jsonPrimitive.content)
    }
}
