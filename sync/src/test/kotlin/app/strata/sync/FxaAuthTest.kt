package app.strata.sync

import app.strata.sync.crypto.B64
import app.strata.sync.crypto.Crypto
import app.strata.sync.crypto.Ece
import app.strata.sync.crypto.EncryptedPayload
import app.strata.sync.crypto.FxaKeys
import app.strata.sync.crypto.Jwe
import app.strata.sync.crypto.P256
import app.strata.sync.crypto.Pkce
import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class FxaAuthTest {
    private val server = MockWebServer()
    private val http = OkHttpClient()
    private var now = 1764288000000L
    private val requests = mutableListOf<Pair<RecordedRequest, String>>()
    private var handler: (RecordedRequest, String) -> MockResponse = { _, _ -> MockResponse().setResponseCode(404) }
    private lateinit var auth: FxaAuth
    private lateinit var config: FxaConfig

    private val kSync = Crypto.randomBytes(64)
    private val kid = "1526414944666-zgTjf5oXmPmBjxwXWFsDWg"

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = request.body.readUtf8()
                synchronized(requests) { requests += request to body }
                return handler(request, body)
            }
        }
        server.start()
        fun u(p: String) = server.url(p).toString().trimEnd('/')
        config = FxaConfig(u("/content"), u("/auth"), u("/oauth"), u("/token"), u("/profile"))
        auth = FxaAuth(http, config) { now }
    }

    @After fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun query(url: String): List<Pair<String, String>> = url.substringAfter('?').substringBefore('#').split('&').map {
        URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
    }

    private fun account() = FxaAccount("uid1", "a@b.c", "rt-xyz", ScopedKey(B64.urlEncode(kSync), kid))

    @Test fun authorizationUrlHasEveryParameterInOrder() {
        val flow = auth.beginOAuthFlow("settings-menu")
        assertTrue(flow.authorizeUrl.startsWith(config.contentUrl + "/authorization?action=email&response_type=code&entrypoint=settings-menu&service=sync&client_id=a2270f727f45f648&state="))
        val q = query(flow.authorizeUrl)
        assertEquals(
            listOf("action", "response_type", "entrypoint", "service", "client_id", "state", "code_challenge_method",
                "code_challenge", "access_type", "keys_jwk", "scope", "context"),
            q.map { it.first },
        )
        val m = q.toMap()
        assertEquals(flow.state, m["state"])
        assertEquals(22, flow.state.length)
        assertEquals("S256", m["code_challenge_method"])
        assertEquals(Pkce.challenge(flow.codeVerifier), m["code_challenge"])
        assertEquals(43, m["code_challenge"]!!.length)
        assertEquals("offline", m["access_type"])
        assertEquals("profile $OLDSYNC_SCOPE", m["scope"])
        assertEquals("oauth_webchannel_v1", m["context"])
        assertFalse(m.containsKey("redirect_uri"))
        assertTrue(flow.authorizeUrl.contains("&scope=profile+https%3A%2F%2Fidentity.mozilla.com%2Fapps%2Foldsync&"))
        assertEquals(168, m["keys_jwk"]!!.length)
        val jwk = SyncJson.parseToJsonElement(String(B64.urlDecode(m["keys_jwk"]!!))).jsonObject
        assertEquals(listOf("kty", "crv", "x", "y"), jwk.keys.toList())
        // The JWK is the public half of the flow's private key.
        val priv = P256.privateKeyFromPkcs8(B64.urlDecode(flow.ephemeralPrivateKeyPkcs8))
        val pub = P256.publicKeyFromXY(B64.urlDecode(jwk["x"]!!.jsonPrimitive.content), B64.urlDecode(jwk["y"]!!.jsonPrimitive.content))
        assertEquals("ok", Jwe.decrypt(Jwe.encrypt("ok", pub), priv))
        // Re-auth uses force_auth with the email after `service`.
        val re = auth.beginOAuthFlow(email = "a@b.c")
        assertTrue(re.authorizeUrl.startsWith(config.contentUrl + "/oauth/force_auth?action=email&response_type=code&entrypoint=strata&service=sync&email=a%40b.c&client_id="))
    }

    @Test fun pairingFlowUrl() {
        val scanned = config.contentUrl + "/pair#channel_id=abc123&channel_key=a2V5LWtleQ&v=2"
        val flow = auth.beginPairingFlow(scanned)
        assertTrue(flow.isPairing)
        assertTrue(flow.authorizeUrl.startsWith(config.contentUrl + "/pair/supp?entrypoint=webchannel-pairing&service=sync&client_id=a2270f727f45f648&state="))
        assertTrue(flow.authorizeUrl.endsWith("#channel_id=abc123&channel_key=a2V5LWtleQ&v=2"))
        assertEquals("profile $OLDSYNC_SCOPE $SESSION_SCOPE", query(flow.authorizeUrl).toMap()["scope"])
        try {
            auth.beginPairingFlow("https://evil.example/pair#channel_id=abc&channel_key=def")
            fail("foreign host must be rejected")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }

    @Test fun completeOAuthFlowExchangesCodeAndDecryptsKeys() = runBlocking {
        val flow = auth.beginOAuthFlow()
        val jwk = SyncJson.parseToJsonElement(String(B64.urlDecode(query(flow.authorizeUrl).toMap()["keys_jwk"]!!))).jsonObject
        val pub = P256.publicKeyFromXY(B64.urlDecode(jwk["x"]!!.jsonPrimitive.content), B64.urlDecode(jwk["y"]!!.jsonPrimitive.content))
        val scoped = buildJsonObject {
            put(OLDSYNC_SCOPE, buildJsonObject { put("kty", "oct"); put("scope", OLDSYNC_SCOPE); put("k", B64.urlEncode(kSync)); put("kid", kid) })
        }.toString()
        val session = "0f".repeat(32)
        handler = { req, body ->
            when (req.path) {
                "/auth/v1/oauth/token" -> {
                    val o = SyncJson.parseToJsonElement(body).jsonObject
                    assertEquals("authorization_code", o["grant_type"]!!.jsonPrimitive.content)
                    assertEquals("a2270f727f45f648", o["client_id"]!!.jsonPrimitive.content)
                    assertEquals("c0de", o["code"]!!.jsonPrimitive.content)
                    assertEquals(flow.codeVerifier, o["code_verifier"]!!.jsonPrimitive.content)
                    assertEquals(FxaKeys.sessionTokenBearer(session), req.getHeader("Authorization"))
                    json("""{"access_token":"at1","refresh_token":"rt1","scope":"profile $OLDSYNC_SCOPE","token_type":"bearer","expires_in":21600,"keys_jwe":"${Jwe.encrypt(scoped, pub, "kid1")}"}""")
                }
                "/profile/v1/profile" -> {
                    assertEquals("Bearer at1", req.getHeader("Authorization"))
                    json("""{"uid":"profileuid","email":"new@example.com","displayName":"N"}""")
                }
                "/oauth/v1/destroy" -> json("{}")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val acct = auth.completeOAuthFlow(flow, "c0de", flow.state, FxaLogin("old@example.com", "loginuid", session, true), listOf("passwords"))
        assertEquals("profileuid", acct.uid)
        assertEquals("new@example.com", acct.email)
        assertEquals("rt1", acct.refreshToken)
        assertEquals(session, acct.sessionToken)
        assertEquals(kid, acct.syncKey.kid)
        assertEquals(kSync.toList(), acct.syncKey.keyBytes.toList())
        assertEquals(listOf("passwords"), acct.declinedEngines)
        assertTrue(requests.any { it.first.path == "/oauth/v1/destroy" && it.second.contains("at1") })
        assertFalse(acct.toString().contains("rt1"))

        try {
            auth.completeOAuthFlow(flow, "c0de", "wrong-state")
            fail("state mismatch must fail")
        } catch (e: SyncException.SignInFailed) {
            // expected
        }
    }

    @Test fun aSignInThatFailsAfterTheExchangeLeavesNoConnectedClient() = runBlocking {
        val flow = auth.beginOAuthFlow()
        handler = { req, _ ->
            when (req.path) {
                // An account without a password: no Sync keys are released.
                "/auth/v1/oauth/token" -> json("""{"access_token":"at1","refresh_token":"rt-orphan","scope":"profile $OLDSYNC_SCOPE","token_type":"bearer","expires_in":21600}""")
                "/oauth/v1/destroy" -> json("{}")
                else -> MockResponse().setResponseCode(404)
            }
        }
        try {
            auth.completeOAuthFlow(flow, "c0de", flow.state, FxaLogin("a@b.c", "uid1", "0f".repeat(32), true))
            fail("no keys_jwe must fail")
        } catch (e: SyncException.SignInFailed) {
            // expected
        }
        assertTrue(requests.any { it.first.path == "/oauth/v1/destroy" && it.second.contains("rt-orphan") })
    }

    @Test fun aPairingSignInRetriesTheProfileForItsUid() = runBlocking {
        val flow = auth.beginPairingFlow(config.contentUrl + "/pair#channel_id=abc123&channel_key=a2V5LWtleQ&v=2")
        val jwk = SyncJson.parseToJsonElement(String(B64.urlDecode(query(flow.authorizeUrl).toMap()["keys_jwk"]!!))).jsonObject
        val pub = P256.publicKeyFromXY(B64.urlDecode(jwk["x"]!!.jsonPrimitive.content), B64.urlDecode(jwk["y"]!!.jsonPrimitive.content))
        val scoped = buildJsonObject {
            put(OLDSYNC_SCOPE, buildJsonObject { put("kty", "oct"); put("scope", OLDSYNC_SCOPE); put("k", B64.urlEncode(kSync)); put("kid", kid) })
        }.toString()
        var profileCalls = 0
        handler = { req, _ ->
            when (req.path) {
                "/auth/v1/oauth/token" -> json("""{"access_token":"at1","refresh_token":"rt1","scope":"profile $OLDSYNC_SCOPE","token_type":"bearer","expires_in":21600,"keys_jwe":"${Jwe.encrypt(scoped, pub, "kid1")}"}""")
                // The profile server hiccups once; pairing never sends fxaccounts:login, so this is the only uid.
                "/profile/v1/profile" -> if (++profileCalls == 1) json("{}", 500) else json("""{"uid":"pairuid","email":"p@example.com"}""")
                "/oauth/v1/destroy" -> json("{}")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val acct = auth.completeOAuthFlow(flow, "c0de", flow.state)
        assertEquals("pairuid", acct.uid)
        assertEquals(2, profileCalls)
        assertFalse(requests.any { it.first.path == "/oauth/v1/destroy" && it.second.contains("rt1") })
    }

    @Test fun accessTokensAreCachedAndRefreshed() = runBlocking {
        var n = 0
        handler = { req, body ->
            val o = SyncJson.parseToJsonElement(body).jsonObject
            assertEquals("refresh_token", o["grant_type"]!!.jsonPrimitive.content)
            assertEquals("rt-xyz", o["refresh_token"]!!.jsonPrimitive.content)
            assertEquals(OLDSYNC_SCOPE, o["scope"]!!.jsonPrimitive.content)
            json("""{"access_token":"at${++n}","scope":"$OLDSYNC_SCOPE","token_type":"bearer","expires_in":3600}""")
        }
        val (t1, a1) = auth.accessToken(account())
        val (t2, a2) = auth.accessToken(a1)
        assertEquals("at1", t1)
        assertEquals("at1", t2)
        assertEquals(1, requests.size)
        now += 3600_000 - 59_000 // within the 60 s margin
        val (t3, _) = auth.accessToken(a2)
        assertEquals("at2", t3)

        handler = { _, _ -> json("""{"code":400,"errno":110,"error":"Bad Request","message":"Invalid token"}""", 400) }
        try {
            auth.accessToken(account())
            fail("expected AuthRequired")
        } catch (e: SyncException.AuthRequired) {
            assertTrue(e.message!!.contains("Invalid token"))
        }
    }

    @Test fun deviceRegistrationSendTabRoundTripAndPolling() = runBlocking {
        var registered: JsonObject? = null
        var invoked: JsonObject? = null
        lateinit var device: FxaAccount
        handler = { req, body ->
            when (req.path!!.substringBefore('?')) {
                "/auth/v1/account/device" -> {
                    assertEquals("Bearer rt-xyz", req.getHeader("Authorization"))
                    registered = SyncJson.parseToJsonElement(body).jsonObject
                    json("""{"id":"mydevice00000000000000000000000","name":"Tab","type":"tablet","pushEndpointExpired":false}""")
                }
                "/auth/v1/account/devices" -> json(buildJsonArray {
                    add(buildJsonObject {
                        put("id", "mydevice00000000000000000000000"); put("name", "Strata"); put("type", "tablet")
                        put("isCurrentDevice", false)
                        put("availableCommands", buildJsonObject { put(SEND_TAB_COMMAND, registered!!["availableCommands"]!!.jsonObject[SEND_TAB_COMMAND]!!.jsonPrimitive.content) })
                    })
                    add(buildJsonObject { put("id", "zendevice"); put("name", "Zen on Mac"); put("type", "desktop"); put("isCurrentDevice", false) })
                }.toString())
                "/auth/v1/account/devices/invoke_command" -> {
                    invoked = SyncJson.parseToJsonElement(body).jsonObject
                    json("""{"enqueued":true,"notified":false}""")
                }
                "/auth/v1/account/device/commands" -> {
                    assertEquals("1", req.requestUrl!!.queryParameter("index"))
                    assertEquals("100", req.requestUrl!!.queryParameter("limit"))
                    val keys = device.commandKeys!!.sendTab
                    val payload = """{"entries":[{"title":"Back","url":"https://back.example/"},{"title":"Zen","url":"https://zen-browser.app/","private":false}],"flowID":"flowflowflow","streamID":"streamstream"}"""
                    val enc = B64.urlEncode(Ece.encrypt(payload.toByteArray(), B64.urlDecode(keys.publicKey), B64.urlDecode(keys.authSecret)))
                    json("""{"index":7,"last":true,"messages":[
                        {"index":6,"data":{"command":"$SEND_TAB_COMMAND","payload":{"encrypted":"AAAA"},"sender":"zendevice"}},
                        {"index":7,"data":{"command":"$SEND_TAB_COMMAND","payload":{"encrypted":"$enc"},"sender":"zendevice"}}]}""")
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
        device = auth.registerOrUpdateDevice(account(), "Strata on Tab", "tablet")
        assertEquals("mydevice00000000000000000000000", device.deviceId)
        assertEquals(listOf(SEND_TAB_COMMAND), device.registeredCommands)
        val reg = registered!!
        assertEquals("Strata on Tab", reg["name"]!!.jsonPrimitive.content)
        assertEquals("tablet", reg["type"]!!.jsonPrimitive.content)
        val bundle = SyncJson.parseToJsonElement(reg["availableCommands"]!!.jsonObject[SEND_TAB_COMMAND]!!.jsonPrimitive.content).jsonObject
        assertEquals(device.syncKey.kidHex, bundle["kid"]!!.jsonPrimitive.content)
        val inner = SyncJson.parseToJsonElement(device.syncKey.bundle.decrypt(EncryptedPayload.fromJsonObject(bundle))).jsonObject
        assertEquals(65, B64.urlDecode(inner["publicKey"]!!.jsonPrimitive.content).size)
        assertEquals(16, B64.urlDecode(inner["authSecret"]!!.jsonPrimitive.content).size)

        // Re-registering keeps the same keys and bundle (not a spurious change).
        val again = auth.registerOrUpdateDevice(device, "Strata on Tab", "tablet")
        assertEquals(device.commandKeys, again.commandKeys)

        // Sending a tab to "ourselves" round-trips through our own keys.
        auth.sendTab(device, "mydevice00000000000000000000000", "https://sent.example/", "Sent")
        val enc = invoked!!["payload"]!!.jsonObject["encrypted"]!!.jsonPrimitive.content
        val keys = device.commandKeys!!.sendTab
        val pt = Ece.decrypt(B64.urlDecode(enc), P256.privateKeyFromPkcs8(B64.urlDecode(keys.privateKeyPkcs8)),
            B64.urlDecode(keys.publicKey), B64.urlDecode(keys.authSecret))
        val sent = SyncJson.parseToJsonElement(String(pt)).jsonObject
        assertEquals("https://sent.example/", sent["entries"]!!.jsonArray[0].jsonObject["url"]!!.jsonPrimitive.content)
        assertEquals(12, sent["flowID"]!!.jsonPrimitive.content.length)

        // Polling: the undecryptable command is skipped, the good one decoded, the index advanced.
        val (tabs, polled) = auth.pollDeviceCommands(device)
        val tab = tabs.single()
        assertEquals("https://zen-browser.app/", tab.url)
        assertEquals("Zen", tab.title)
        assertEquals("zendevice", tab.senderDeviceId)
        assertEquals("Zen on Mac", tab.senderName)
        assertEquals(2, tab.entries.size)
        assertEquals(7L, polled.lastHandledCommandIndex)
    }

    @Test fun signOutDestroysDeviceAndRefreshToken() = runBlocking {
        handler = { _, _ -> json("{}") }
        auth.signOut(account().copy(deviceId = "dev1"))
        val paths = requests.map { it.first.path to it.second }
        assertEquals("/auth/v1/account/device/destroy", paths[0].first)
        assertTrue(paths[0].second.contains("dev1"))
        assertEquals("/oauth/v1/destroy", paths[1].first)
        assertTrue(paths[1].second.contains("\"refresh_token\":\"rt-xyz\""))
        // Never throws.
        handler = { _, _ -> MockResponse().setResponseCode(500) }
        auth.signOut(account())
    }

    @Test fun discoverReadsWellKnownDocuments() = runBlocking {
        handler = { req, _ ->
            when (req.path) {
                "/content/.well-known/fxa-client-configuration" -> json("""{"auth_server_base_url":"https://api.example","oauth_server_base_url":"https://oauth.example","profile_server_base_url":"https://profile.example","sync_tokenserver_base_url":"https://token.example/","pairing_server_base_uri":"wss://x"}""")
                "/content/.well-known/openid-configuration" -> json("""{"authorization_endpoint":"https://accounts.example/authorization","userinfo_endpoint":"https://profile.example/v1/profile"}""")
                else -> MockResponse().setResponseCode(404)
            }
        }
        val c = FxaConfig.discover(http, config.contentUrl)
        assertEquals("https://api.example", c.authUrl)
        assertEquals("https://oauth.example", c.oauthUrl)
        assertEquals("https://token.example/1.0/sync/1.5", c.tokenServerEndpoint)
        assertEquals("https://accounts.example/authorization", c.authorizationEndpoint)
        assertEquals("https://profile.example/v1/profile", c.userinfoEndpoint)
        assertEquals("https://token.services.mozilla.com/1.0/sync/1.5", FxaConfig.PRODUCTION.tokenServerEndpoint)
        assertNull(null)
    }
}
