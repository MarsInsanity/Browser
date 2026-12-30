package app.strata.sync

import app.strata.sync.crypto.B64
import app.strata.sync.crypto.Crypto
import app.strata.sync.crypto.HmacMismatchException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class SyncClientTest {
    private lateinit var fake: FakeSyncServer
    private val http = OkHttpClient()
    private var now = 1764288000000L
    private lateinit var auth: FxaAuth
    private lateinit var client: SyncClient

    @Before fun setUp() {
        fake = FakeSyncServer().start()
        auth = FxaAuth(http, fake.fxaConfig()) { now }
        client = SyncClient(http, auth) { now }
    }

    @After fun tearDown() = fake.stop()

    private val allEngines = setOf("clients", "tabs", "history", "bookmarks", "spaces", "passwords")

    private fun localData(
        tabs: List<LocalTab> = listOf(
            LocalTab("Strata home", listOf("https://strata.app/"), null, 1764287500000),
            LocalTab("Config", listOf("about:config"), null, 1764287600000),
            LocalTab("Older", listOf("https://a.example/", "https://b.example/"), "https://a.example/i.png", 1764280000000, inactive = true),
        ),
        history: List<LocalVisit> = emptyList(),
        engines: Set<String> = allEngines,
        onWipeEngine: suspend (String) -> Boolean = { false },
    ) = LocalData(
        "Strata on Pixel Tablet", tabs, history, null, engines,
        clientInfo = ClientInfo(appPackage = "app.strata", device = "Pixel Tablet"),
        onWipeEngine = onWipeEngine,
    )

    private fun populateZenAccount() {
        fake.setupMetaAndKeys()
        fake.putRecord("clients", """{"id":"zenClient001","name":"Zen on MacBook","type":"desktop","fxaDeviceId":"zenfxadevice","protocols":["1.5"],"os":"Darwin","application":"Zen","commands":[]}""")
        fake.putRecord("clients", """{"id":"oldPhone0001","name":"Old phone","type":"mobile","fxaDeviceId":"oldfxa","commands":[]}""",
            modifiedMs = fake.clockMs - 30L * 24 * 3600 * 1000)
        fake.putRecord("tabs", """{"id":"zenClient001","clientName":"Zen on MacBook","tabs":[
            {"title":"Older","urlHistory":["https://older.example/"],"icon":null,"lastUsed":1764280000},
            {"title":"Newest","urlHistory":["https://new.example/","https://prev.example/"],"icon":"https://new.example/fav.ico","lastUsed":1764287000,"tabGroupId":"g1"}],
            "tabGroups":{"g1":{"id":"g1","name":"Work","color":"blue","collapsed":false}}}""")
        fake.putRecord("tabs", """{"id":"orphan000001","clientName":"Ghost","tabs":[{"title":"x","urlHistory":["https://ghost/"],"icon":null,"lastUsed":1}]}""")

        listOf(
            """{"id":"menu","type":"folder","parentid":"places","title":"menu","children":["bmk1aaaaaaaa","fold1aaaaaaa"]}""",
            """{"id":"toolbar","type":"folder","parentid":"places","title":"toolbar","children":["bmk2aaaaaaaa"]}""",
            """{"id":"unfiled","type":"folder","parentid":"places","title":"unfiled","children":[]}""",
            """{"id":"bmk1aaaaaaaa","type":"bookmark","parentid":"menu","parentName":"menu","title":"Mozilla","bmkUri":"https://mozilla.org/","tags":["moz"],"dateAdded":"1381542355843"}""",
            """{"id":"fold1aaaaaaa","type":"folder","parentid":"menu","title":"Folder","children":["bmk3aaaaaaaa","sep1aaaaaaaa"],"dateAdded":1381542355000}""",
            """{"id":"bmk3aaaaaaaa","type":"bookmark","parentid":"fold1aaaaaaa","title":"Inner","bmkUri":"https://inner.example/"}""",
            """{"id":"sep1aaaaaaaa","type":"separator","parentid":"fold1aaaaaaa","pos":1}""",
            """{"id":"bmk2aaaaaaaa","type":"bookmark","parentid":"toolbar","title":"Zen","bmkUri":"https://zen-browser.app/"}""",
            """{"id":"bmk4aaaaaaaa","type":"bookmark","parentid":"missingparnt","title":"Orphan","bmkUri":"https://orphan.example/"}""",
            """{"id":"bmk5aaaaaaaa","type":"bookmark","parentid":"menu","title":"Unlisted","bmkUri":"https://unlisted.example/"}""",
            """{"id":"qry1aaaaaaaa","type":"query","parentid":"toolbar","title":"Recent","bmkUri":"place:sort=8&maxResults=10"}""",
            """{"id":"del1aaaaaaaa","deleted":true}""",
        ).forEach { fake.putRecord("bookmarks", it) }

        fake.putRecord("history", """{"id":"hist1aaaaaaa","histUri":"https://zen-browser.app/","title":"Zen","visits":[{"date":1764287000000000,"type":2},{"date":1764286000000000,"type":1}]}""")
        fake.putRecord("history", """{"id":"hist2aaaaaaa","deleted":true}""")

        fake.putRecord("passwords", """{"id":"{login-1}","hostname":"https://example.com","formSubmitURL":"https://example.com","httpRealm":null,"username":"u","password":"p","usernameField":"user","passwordField":"pass","timeCreated":1,"timePasswordChanged":2,"timeLastUsed":3,"timesUsed":4}""")

        listOf(
            """{"id":"builtin-1","kind":"container","data":{"guid":"builtin-1","name":"Personal","icon":"fingerprint","color":"blue"}}""",
            """{"id":"{aaaa}","kind":"space","data":{"uuid":"{aaaa}","name":"Work","icon":"💼","theme":{"type":"gradient","opacity":0.5,"texture":0,"gradientColors":[]},"containerGuid":"builtin-1","children":["F1","T2"]}}""",
            """{"id":"{bbbb}","kind":"space","data":{"uuid":"{bbbb}","name":"Home","icon":null,"theme":null,"containerGuid":null,"children":["S1"]}}""",
            """{"id":"T1","kind":"tab","data":{"tabId":"T1","url":"https://docs.example/","title":"Docs","icon":"","containerGuid":"builtin-1","essential":false,"pinned":true,"workspaceUuid":"{aaaa}","folderId":"F1","staticLabel":null,"hasStaticIcon":false,"defaultContainer":true}}""",
            """{"id":"T2","kind":"tab","data":{"tabId":"T2","url":"https://mail.example/","title":"Inbox (3)","icon":"","containerGuid":null,"essential":false,"pinned":true,"workspaceUuid":"{aaaa}","folderId":null,"staticLabel":"Mail","hasStaticIcon":false,"defaultContainer":false}}""",
            """{"id":"T3","kind":"tab","data":{"tabId":"T3","url":"https://left.example/","title":"Left","icon":"","containerGuid":null,"essential":false,"pinned":true,"workspaceUuid":"{bbbb}","folderId":null,"staticLabel":null,"hasStaticIcon":false,"defaultContainer":false}}""",
            """{"id":"T4","kind":"tab","data":{"tabId":"T4","url":"https://right.example/","title":"Right","icon":"","containerGuid":null,"essential":false,"pinned":true,"workspaceUuid":"{bbbb}","folderId":null,"staticLabel":null,"hasStaticIcon":false,"defaultContainer":false}}""",
            """{"id":"E1","kind":"tab","data":{"tabId":"E1","url":"https://e1.example/","title":"E1","icon":"","containerGuid":null,"essential":true,"pinned":true,"workspaceUuid":null,"folderId":null,"staticLabel":null,"hasStaticIcon":false,"defaultContainer":false}}""",
            """{"id":"E2","kind":"tab","data":{"tabId":"E2","url":"https://e2.example/","title":"E2","icon":"","containerGuid":null,"essential":true,"pinned":true,"workspaceUuid":null,"folderId":null,"staticLabel":null,"hasStaticIcon":false,"defaultContainer":false}}""",
            """{"id":"F1","kind":"folder","data":{"folderId":"F1","name":"Projects","icon":null,"workspaceUuid":"{aaaa}","parentFolderId":null,"live":null,"children":["T1"]}}""",
            """{"id":"S1","kind":"split","data":{"splitId":"S1","gridType":"vsep","pinned":true,"tabs":["T3","T4"],"workspaceUuid":"{bbbb}","folderId":null}}""",
            """{"id":"layout","kind":"layout","data":{"spaces":["{bbbb}","{aaaa}"],"essentials":{"default":["E2","E1"]}}}""",
            """{"id":"X1","kind":"future-kind","data":{"something":1}}""",
        ).forEach { fake.putRecord("spaces", it) }
    }

    @Test fun fullSyncDecodesEverythingAndUploadsOwnRecords() = runBlocking {
        populateZenAccount()
        val history = listOf(
            LocalVisit(7, "https://zen-browser.app/", "Zen Browser", listOf(1764287900000L to 1)),
            LocalVisit(8, "https://strata.app/page", "Page", listOf(1764287800000L to 2)),
            LocalVisit(9, "about:blank", "", listOf(1764287800000L to 1)),
        )
        val result = client.sync(fake.account(), localData(history = history))
        assertEquals(emptyList<String>(), result.errors)
        assertEquals(0, fake.hawkFailures)

        // Remote clients: Zen (with its tabs) and the stale phone; our own record and the orphan tabs are excluded.
        assertEquals(listOf("zenClient001", "oldPhone0001"), result.remoteClients.map { it.id })
        val zen = result.remoteClients[0]
        assertEquals("Zen on MacBook", zen.name)
        assertEquals("desktop", zen.deviceKind)
        assertEquals("zenfxadevice", zen.fxaDeviceId)
        assertFalse(zen.isStale)
        assertTrue(result.remoteClients[1].isStale)
        assertEquals(listOf("https://new.example/", "https://older.example/"), zen.tabs.map { it.url })
        assertEquals(1764287000000L, zen.tabs[0].lastUsed)
        assertEquals("https://new.example/fav.ico", zen.tabs[0].icon)
        assertEquals("Work", zen.tabGroups["g1"]?.name)
        assertEquals("g1", zen.tabs[0].tabGroupId)

        // Bookmarks tree.
        val root = result.bookmarks!!
        assertEquals(listOf("menu", "toolbar", "unfiled", "mobile"), root.children.map { it.guid })
        val menu = root.find("menu")!!
        assertEquals(listOf("bmk1aaaaaaaa", "fold1aaaaaaa", "bmk5aaaaaaaa"), menu.children.map { it.guid })
        assertEquals(1381542355843L, menu.children[0].dateAdded)
        assertEquals(listOf("moz"), menu.children[0].tags)
        val folder = root.find("fold1aaaaaaa")!!
        assertEquals(listOf(BookmarkType.BOOKMARK, BookmarkType.SEPARATOR), folder.children.map { it.type })
        assertEquals(listOf("bmk2aaaaaaaa", "qry1aaaaaaaa"), root.find("toolbar")!!.children.map { it.guid })
        assertEquals(BookmarkType.QUERY, root.find("qry1aaaaaaaa")!!.type)
        assertEquals(listOf("bmk4aaaaaaaa"), root.find("unfiled")!!.children.map { it.guid })
        assertNull(root.find("del1aaaaaaaa"))
        assertEquals("menu________", BookmarkNode.placesGuid("menu"))

        // History.
        assertEquals(listOf("https://zen-browser.app/"), result.remoteHistory.map { it.url })
        assertEquals(1764287000000L, result.remoteHistory[0].lastVisitMs)
        assertEquals(listOf("hist2aaaaaaa"), result.deletedHistoryIds)
        assertEquals(setOf(7L, 8L, 9L), result.uploadedHistoryIds.toSet())
        // Visit 7 merged into Zen's record for the same URL (union of visits, server visits kept).
        val merged = fake.decrypt("history", "hist1aaaaaaa")
        assertEquals("Zen Browser", merged["title"]!!.jsonPrimitive.content)
        assertEquals(listOf(1764287900000000L, 1764287000000000L, 1764286000000000L),
            merged["visits"]!!.jsonArray.map { it.jsonObject["date"]!!.jsonPrimitive.long })
        assertEquals(5184000, fake.record("history", "hist1aaaaaaa")!!.ttl)
        assertNotNull(fake.record("history", Records.guidForUrl("https://strata.app/page")))

        // Passwords.
        assertEquals("p", result.passwords!!.single().password)

        // Zen spaces.
        val zs = result.zenSpaces!!
        assertEquals(listOf("{bbbb}", "{aaaa}"), zs.spaces.map { it.uuid })
        assertEquals(listOf("E2", "E1"), zs.essentials().map { it.tabId })
        val work = zs.pinnedItems("{aaaa}")
        assertEquals(listOf("F1", "T2"), work.map { it.id })
        assertEquals("Mail", (work[1] as ZenItem.Tab).tab.label)
        assertEquals(listOf("T1"), zs.folderItems("F1").map { it.id })
        assertEquals(listOf("S1"), zs.pinnedItems("{bbbb}").map { it.id })
        assertEquals("vsep", zs.split("S1")!!.gridType)
        assertEquals("Personal", zs.container(zs.spaces[1].containerGuid)!!.name)
        assertEquals("gradient", zs.spaces[1].theme!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(1, zs.unknownRecords.size)

        // Our clients record: id = FxA device id, encrypted with the default key, ttl 180 days.
        val acct = result.account
        assertEquals(fake.deviceId, acct.deviceId)
        assertEquals(fake.deviceId, acct.clientId)
        val own = fake.decrypt("clients", fake.deviceId)
        assertEquals(fake.deviceId, own["fxaDeviceId"]!!.jsonPrimitive.content)
        assertEquals("mobile", own["type"]!!.jsonPrimitive.content)
        assertEquals("tablet", own["formfactor"]!!.jsonPrimitive.content)
        assertEquals("Strata on Pixel Tablet", own["name"]!!.jsonPrimitive.content)
        assertEquals("app.strata", own["appPackage"]!!.jsonPrimitive.content)
        assertEquals(15552000, fake.record("clients", fake.deviceId)!!.ttl)

        // Our tabs record: same id, encrypted with the per-collection tabs key (not the default key).
        val tabsRec = fake.decrypt("tabs", fake.deviceId, fake.tabsKey)
        try {
            fake.decrypt("tabs", fake.deviceId, fake.defaultKey)
            fail("tabs must use the per-collection key")
        } catch (e: HmacMismatchException) {
            // expected
        }
        assertEquals("Strata on Pixel Tablet", tabsRec["clientName"]!!.jsonPrimitive.content)
        val tabs = tabsRec["tabs"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("https://strata.app/", "https://a.example/"), tabs.map { it["urlHistory"]!!.jsonArray[0].jsonPrimitive.content })
        assertEquals(1764287500L, tabs[0]["lastUsed"]!!.jsonPrimitive.long)
        assertEquals("true", tabs[1]["inactive"]!!.jsonPrimitive.content)
        assertNull(tabs[0]["inactive"])
        assertEquals(15552000, fake.record("tabs", fake.deviceId)!!.ttl)

        // Device registration with send-tab keys.
        val reg = fake.deviceRegistrations.single()
        assertEquals("tablet", reg["type"]!!.jsonPrimitive.content)
        assertTrue(reg["availableCommands"]!!.jsonObject.containsKey(SEND_TAB_COMMAND))

        // Writes: only POSTs (never PUT/DELETE), each with XIUS and a Hawk payload hash.
        val writes = fake.storageWrites()
        assertTrue(writes.isNotEmpty())
        assertTrue(writes.all { it.method == "POST" })
        assertTrue(writes.all { it.headers["X-If-Unmodified-Since"] != null })
        assertTrue(writes.all { it.headers["Authorization"]!!.contains("hash=\"") })
        assertEquals(setOf("clients", "tabs", "history"), writes.map { it.path.substringAfter("/storage/").substringAfter("storage/").substringBefore('?') }.toSet())
        assertNull(fake.record("meta", "global")!!.ttl) // untouched

        // State persisted per engine.
        assertEquals("globalSync01", acct.sync.globalSyncId)
        assertNotNull(acct.sync.engines["bookmarks"]?.lastSync)
        assertEquals("bookmarksSyn", acct.sync.engines["bookmarks"]?.syncId)
        assertEquals(EngineStatus.SYNCED, result.engineStatus["spaces"])
        // Account survives JSON persistence.
        assertEquals(acct, FxaAccount.fromJson(acct.toJson()))
    }

    @Test fun secondSyncIsIncrementalAndDoesNotReupload() = runBlocking {
        populateZenAccount()
        val first = client.sync(fake.account(), localData())
        val writesAfterFirst = fake.storageWrites().size
        now += 60_000
        val second = client.sync(first.account, localData())
        assertEquals(emptyList<String>(), second.errors)
        assertEquals(writesAfterFirst, fake.storageWrites().size) // nothing changed: no uploads
        assertEquals(1, fake.deviceRegistrations.size)
        assertNull(second.bookmarks)
        assertEquals(EngineStatus.UNCHANGED, second.engineStatus["bookmarks"])
        assertNull(second.zenSpaces)
        assertEquals(EngineStatus.UNCHANGED, second.engineStatus["spaces"])
        assertEquals(1, second.remoteClients.first().let { if (it.id == "zenClient001") 1 else 0 })
        assertEquals(2, second.remoteClients.first().tabs.size) // clients/tabs are always complete

        // A changed tab list is uploaded; after 24 h the clients record is refreshed.
        now += 25L * 3600 * 1000
        client.sync(second.account, localData(tabs = listOf(LocalTab("New", listOf("https://new.strata/"), null, now))))
        val newWrites = fake.storageWrites().drop(writesAfterFirst).map { it.path.substringBefore('?').substringAfterLast('/') }
        assertEquals(listOf("clients", "tabs"), newWrites)
        val tabs = fake.decrypt("tabs", fake.deviceId)["tabs"]!!.jsonArray
        assertEquals("https://new.strata/", tabs[0].jsonObject["urlHistory"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test fun forceDownloadFetchesUnchangedCollectionsAgain() = runBlocking {
        populateZenAccount()
        val first = client.sync(fake.account(), localData())
        now += 60_000
        // The app lost its copies (process restart): the server data has not changed, but it is needed again.
        val again = client.sync(first.account, localData().copy(forceDownload = setOf("bookmarks", "spaces")))
        assertEquals(EngineStatus.SYNCED, again.engineStatus["bookmarks"])
        assertNotNull(first.bookmarks)
        assertEquals(first.bookmarks, again.bookmarks)
        assertEquals(EngineStatus.SYNCED, again.engineStatus["spaces"])
        assertEquals(first.zenSpaces, again.zenSpaces)
        // Only what was asked for: history is not downloaded again.
        assertEquals(emptyList<RemoteVisit>(), again.remoteHistory)

        // History goes to another Space now: its recent history comes down again.
        now += 60_000
        val moved = client.sync(again.account, localData().copy(forceDownload = setOf("history"), historySince = now - 30L * 86_400_000))
        assertEquals(listOf("https://zen-browser.app/"), moved.remoteHistory.map { it.url })
    }

    @Test fun aNetworkDropMidPassEndsItAsANetworkError() = runBlocking {
        populateZenAccount()
        fake.dropConnection = { it.contains("/storage/history") }
        try {
            client.sync(fake.account(), localData())
            fail("a pass that lost its connection must not report itself as synced")
        } catch (e: SyncException.Network) {
            // What the engines before it got is kept.
            assertNotNull(e.account?.sync?.engines?.get("clients")?.lastSync)
        }
        assertTrue("no engine after it waits for its own timeout", fake.requests.none { it.path.contains("/storage/passwords") || it.path.contains("/storage/spaces") })
    }

    @Test fun missingCryptoKeysRefusesWithoutWriting() = runBlocking {
        fake.setupMetaAndKeys(withKeys = false)
        fake.putRecord("clients", """{"id":"zenClient001","name":"Zen","type":"desktop","fxaDeviceId":"z","commands":[]}""")
        try {
            client.sync(fake.account(), localData())
            fail("expected SetupRequired")
        } catch (e: SyncException.SetupRequired) {
            assertNotNull(e.account)
        }
        assertEquals(emptyList<FakeSyncServer.Req>(), fake.storageWrites())
        assertTrue(fake.deviceRegistrations.isEmpty())
        assertNull(fake.record("crypto", "keys"))
        assertNull(fake.record("meta", "global")?.ttl)
    }

    @Test fun missingMetaGlobalRefusesWithoutWriting() = runBlocking {
        fake.putRaw("crypto", "keys", "{}")
        try {
            client.sync(fake.account(), localData())
            fail("expected SetupRequired")
        } catch (e: SyncException.SetupRequired) {
            assertTrue(e.message!!.contains("meta/global"))
        }
        assertEquals(emptyList<FakeSyncServer.Req>(), fake.storageWrites())
        assertTrue(fake.deviceRegistrations.isEmpty())
    }

    @Test fun emptyAccountRefuses() = runBlocking {
        try {
            client.sync(fake.account(), localData())
            fail("expected SetupRequired")
        } catch (e: SyncException.SetupRequired) {
            // expected
        }
        assertEquals(emptyList<FakeSyncServer.Req>(), fake.storageWrites())
    }

    @Test fun wrongSyncKeyRequiresReauthWithoutWriting() = runBlocking {
        fake.setupMetaAndKeys(keysWith = Crypto.randomBytes(64))
        try {
            client.sync(fake.account(), localData())
            fail("expected AuthRequired")
        } catch (e: SyncException.AuthRequired) {
            assertTrue(e.message!!.contains("crypto/keys"))
        }
        assertEquals(emptyList<FakeSyncServer.Req>(), fake.storageWrites())
    }

    @Test fun conflictOnUploadIsRetried() = runBlocking {
        populateZenAccount()
        var injected = false
        fake.beforeWrite = { coll ->
            if (coll == "tabs" && !injected) {
                injected = true
                // Another device writes between our download and upload.
                fake.putRecord("tabs", """{"id":"zenClient001","clientName":"Zen on MacBook","tabs":[{"title":"Fresh","urlHistory":["https://fresh.example/"],"icon":null,"lastUsed":1764287999}]}""")
            }
        }
        val result = client.sync(fake.account(), localData())
        assertEquals(emptyList<String>(), result.errors)
        assertTrue(injected)
        val tabPosts = fake.requests.filter { it.method == "POST" && it.path.contains("/storage/tabs") }
        assertEquals(2, tabPosts.size)
        assertNotNull(fake.record("tabs", fake.deviceId))
        // The retry re-downloaded, so we see the concurrent change.
        assertEquals("https://fresh.example/", result.remoteClients.first { it.id == "zenClient001" }.tabs.single().url)
    }

    @Test fun storage401RefetchesToken() = runBlocking {
        populateZenAccount()
        fake.reject401Once = true
        val result = client.sync(fake.account(), localData(engines = setOf("clients", "tabs")))
        assertEquals(emptyList<String>(), result.errors)
        assertEquals(2, fake.tokenServerHits)
        assertEquals("token-id-2", result.account.tokenServerToken!!.id)
    }

    @Test fun tokenAndAccessTokenAreCached() = runBlocking {
        populateZenAccount()
        val first = client.sync(fake.account(), localData(engines = setOf("clients")))
        val tokenCalls = fake.requests.count { it.path == "/auth/v1/oauth/token" }
        now += 1000
        client.sync(first.account, localData(engines = setOf("clients")))
        assertEquals(1, fake.tokenServerHits)
        assertEquals(tokenCalls, fake.requests.count { it.path == "/auth/v1/oauth/token" })
    }

    @Test fun largeHistoryUploadUsesBatches() = runBlocking {
        populateZenAccount()
        fake.configuration = SyncJson.parseToJsonElement("""{"max_post_records":2,"max_record_payload_bytes":262144}""").jsonObject
        val visits = (1..5).map { i -> LocalVisit(i.toLong(), "https://site$i.example/", "Site $i", listOf(1764287000000L + i to 1)) }
        val result = client.sync(fake.account(), localData(history = visits, engines = setOf("history")))
        assertEquals(emptyList<String>(), result.errors)
        assertEquals((1L..5L).toSet(), result.uploadedHistoryIds.toSet())
        val posts = fake.requests.filter { it.method == "POST" && it.path.contains("/storage/history") }.map { it.path.substringAfter('?') }
        assertEquals(listOf("batch=true", "batch=batch1", "batch=batch1&commit=true"), posts)
        val xius = fake.storageWrites().map { it.headers["X-If-Unmodified-Since"] }.toSet()
        assertEquals(1, xius.size)
        for (i in 1..5) {
            val rec = fake.decrypt("history", Records.guidForUrl("https://site$i.example/"))
            assertEquals((1764287000000L + i) * 1000, rec["visits"]!!.jsonArray[0].jsonObject["date"]!!.jsonPrimitive.long)
        }
    }

    @Test fun visitsGoIntoTheRecordAnotherDeviceHasForTheUrl() = runBlocking {
        fake.setupMetaAndKeys()
        val url = "https://twice.example/"
        // One record an older Strata wrote under the GUID derived from the URL, then Zen's own record for the page.
        fake.putRecord("history", """{"id":"${Records.guidForUrl(url)}","histUri":"$url","title":"Twice","visits":[{"date":1764285000000000,"type":1}]}""")
        fake.putRecord("history", """{"id":"zenTwice0001","histUri":"$url","title":"Twice","visits":[{"date":1764286000000000,"type":1}]}""")
        val visit = LocalVisit(1, url, "Twice", listOf(1764287900000L to 1))
        val result = client.sync(fake.account(), localData(history = listOf(visit), engines = setOf("history")))
        assertEquals(listOf(1L), result.uploadedHistoryIds)
        val dates = fake.decrypt("history", "zenTwice0001")["visits"]!!.jsonArray.map { it.jsonObject["date"]!!.jsonPrimitive.long }
        assertEquals(listOf(1764287900000000L, 1764286000000000L), dates)

        // Later passes don't download Zen's record again: the GUID the app kept (LocalVisit.guid) still finds it.
        now += 60_000
        val later = LocalVisit(2, url, "Twice", listOf(1764288500000L to 1), guid = "zenTwice0001")
        client.sync(result.account, localData(history = listOf(later), engines = setOf("history")))
        assertEquals(3, fake.decrypt("history", "zenTwice0001")["visits"]!!.jsonArray.size)
    }

    @Test fun pagesDeletedOnAnotherDeviceStayDeleted() = runBlocking {
        fake.setupMetaAndKeys()
        val gone = "https://gone.example/"
        val back = "https://back.example/"
        // Strata uploaded both pages once; then they were deleted in Zen.
        fake.putRecord("history", """{"id":"${Records.guidForUrl(gone)}","deleted":true}""")
        fake.putRecord("history", """{"id":"${Records.guidForUrl(back)}","deleted":true}""")
        val deletedAt = fake.clockMs
        val first = client.sync(fake.account(), localData(history = emptyList(), engines = setOf("history")))
        assertEquals(setOf(Records.guidForUrl(gone), Records.guidForUrl(back)), first.deletedHistoryAtMs.keys)

        // The next pass doesn't download those tombstones again. Visited here before the deletion (not uploaded yet),
        // and one page again since.
        now += 60_000
        val history = listOf(
            LocalVisit(1, gone, "Gone", listOf(deletedAt - 3_600_000 to 1)),
            LocalVisit(2, back, "Back", listOf(deletedAt + 60_000 to 1, deletedAt - 3_600_000 to 1)),
        )
        val second = client.sync(first.account, localData(history = history, engines = setOf("history")))
        assertEquals(emptyList<String>(), second.errors)
        assertEquals(setOf(1L, 2L), second.uploadedHistoryIds.toSet())
        assertEquals("true", fake.decrypt("history", Records.guidForUrl(gone))["deleted"].toString())
        val dates = fake.decrypt("history", Records.guidForUrl(back))["visits"]!!.jsonArray.map { it.jsonObject["date"]!!.jsonPrimitive.long }
        assertEquals("only the visit since the deletion comes back", listOf((deletedAt + 60_000) * 1000), dates)
        // So the app drops the older visits too.
        assertEquals(setOf(Records.guidForUrl(gone), Records.guidForUrl(back)), second.deletedHistoryAtMs.keys)
    }

    @Test fun declinedAndMissingEnginesAreSkipped() = runBlocking {
        populateZenAccount()
        fake.putRaw("meta", "global", fake.metaGlobal(declined = listOf("passwords"),
            engines = fake.defaultEngines().filterKeys { it != "spaces" }))
        val result = client.sync(fake.account(), localData())
        assertEquals(EngineStatus.DECLINED, result.engineStatus["passwords"])
        assertEquals(EngineStatus.NOT_ON_SERVER, result.engineStatus["spaces"])
        assertNull(result.passwords)
        assertNull(result.zenSpaces)
        assertFalse(fake.requests.any { it.path.contains("/storage/passwords") || it.path.contains("/storage/spaces") })
    }

    @Test fun engineSyncIdChangeForcesRedownload() = runBlocking {
        populateZenAccount()
        val first = client.sync(fake.account(), localData())
        val engines = fake.defaultEngines().toMutableMap()
        engines["bookmarks"] = 2 to "newBmkSyncId"
        fake.putRaw("meta", "global", fake.metaGlobal(engines = engines))
        now += 1000
        val second = client.sync(first.account, localData())
        assertNotNull(second.bookmarks)
        assertEquals("newBmkSyncId", second.account.sync.engines["bookmarks"]!!.syncId)
        assertEquals(EngineStatus.UNCHANGED, second.engineStatus["spaces"])
    }

    @Test fun clientCommandsAreProcessedAndUnknownOnesKept() = runBlocking {
        populateZenAccount()
        val acct = fake.account().copy(deviceId = fake.deviceId, deviceName = "Strata on Pixel Tablet", deviceType = "tablet")
        // Register first so the device id is ours, then plant commands in our record.
        val registered = auth.registerOrUpdateDevice(acct, "Strata on Pixel Tablet", "tablet")
        fake.putRecord("clients", """{"id":"${fake.deviceId}","name":"Strata on Pixel Tablet","type":"mobile","formfactor":"tablet","fxaDeviceId":"${fake.deviceId}","commands":[
            {"command":"wipeEngine","args":["history"]},{"command":"resetEngine","args":["bookmarks"]},
            {"command":"someFutureCommand","args":["x"]},{"command":"wipeEngine","args":["future"]}]}""")
        val wiped = mutableListOf<String>()
        val historyRequests = fake.requests.count { "/storage/history" in it.path }
        val result = client.sync(registered, localData(
            history = listOf(LocalVisit(42, "https://pre-wipe.example/", "Before", listOf(1764287900000L to 1))),
            onWipeEngine = { name -> wiped += name; true },
        ))
        assertEquals(listOf("history"), wiped)
        assertEquals(setOf("history"), result.wipedEngines)
        assertEquals(listOf(ClientCommand("wipeEngine", listOf("history"))), result.clientCommands)
        assertEquals("the wiped engine is not read or uploaded again in this pass", historyRequests, fake.requests.count { "/storage/history" in it.path })
        assertNull(result.engineStatus["history"])
        val cmds = fake.decrypt("clients", fake.deviceId)["commands"] as JsonArray
        assertEquals(listOf("someFutureCommand", "wipeEngine"), cmds.map { it.jsonObject["command"]!!.jsonPrimitive.content })
        assertEquals(emptyList<String>(), result.errors)
    }

    @Test fun aDeclinedLocalWipeKeepsTheCommandAndStopsThePass() = runBlocking {
        populateZenAccount()
        val acct = fake.account().copy(deviceId = fake.deviceId, deviceName = "Strata on Pixel Tablet", deviceType = "tablet")
        val registered = auth.registerOrUpdateDevice(acct, "Strata on Pixel Tablet", "tablet")
        fake.putRecord("clients", """{"id":"${fake.deviceId}","name":"Strata on Pixel Tablet","type":"mobile","formfactor":"tablet","fxaDeviceId":"${fake.deviceId}","commands":[
            {"command":"wipeEngine","args":["history"]}]}""")
        val historyRequests = fake.requests.count { "/storage/history" in it.path }
        try {
            client.sync(registered, localData(
                history = listOf(LocalVisit(42, "https://pre-wipe.example/", "Before", listOf(1764287900000L to 1))),
            ))
            fail("a declined local wipe must fail the pass")
        } catch (e: SyncException.WipeFailed) {
            assertNotNull(e.account)
        }
        assertEquals(historyRequests, fake.requests.count { "/storage/history" in it.path })
        val cmds = fake.decrypt("clients", fake.deviceId)["commands"] as JsonArray
        assertEquals(listOf("wipeEngine"), cmds.map { it.jsonObject["command"]!!.jsonPrimitive.content })

        val retried = client.sync(registered, localData(onWipeEngine = { true }))
        assertEquals(setOf("history"), retried.wipedEngines)
        assertEquals(historyRequests, fake.requests.count { "/storage/history" in it.path })
        assertEquals(0, (fake.decrypt("clients", fake.deviceId)["commands"] as JsonArray).size)
    }

    @Test fun aWipeSurvivesNodeReassignmentWithoutUploadingOldData() = runBlocking {
        populateZenAccount()
        val acct = fake.account().copy(deviceId = fake.deviceId, deviceName = "Strata on Pixel Tablet", deviceType = "tablet")
        val registered = auth.registerOrUpdateDevice(acct, "Strata on Pixel Tablet", "tablet")
        fake.putRecord("clients", """{"id":"${fake.deviceId}","name":"Strata on Pixel Tablet","type":"mobile","formfactor":"tablet","fxaDeviceId":"${fake.deviceId}","commands":[
            {"command":"wipeEngine","args":["history"]}]}""")
        fake.reassignNodeOn = "/storage/tabs" // the clients ack is written first; the next engine moves nodes
        val historyRequests = fake.requests.count { "/storage/history" in it.path }
        val tokenHits = fake.tokenServerHits
        val wiped = mutableListOf<String>()

        val result = client.sync(registered, localData(
            history = listOf(LocalVisit(42, "https://pre-wipe.example/", "Before", listOf(1764287900000L to 1))),
            onWipeEngine = { name -> wiped += name; true },
        ))

        assertEquals(listOf("history"), wiped)
        assertEquals(setOf("history"), result.wipedEngines)
        assertEquals("/storage/1.5/43", fake.apiPath)
        assertEquals("the 401 forced a token refresh before the retry", tokenHits + 2, fake.tokenServerHits)
        assertEquals(fake.url(fake.apiPath), result.account.sync.apiEndpoint)
        assertEquals("the retry still skips the wiped engine", historyRequests, fake.requests.count { "/storage/history" in it.path })
        assertNull(result.engineStatus["history"])
        assertEquals(0, (fake.decrypt("clients", fake.deviceId)["commands"] as JsonArray).size)
    }

    @Test fun backoffIsHonoured() = runBlocking {
        populateZenAccount()
        val acct = fake.account().copy(sync = SyncState(backoffUntilMs = now + 60_000))
        try {
            client.sync(acct, localData())
            fail("expected Backoff")
        } catch (e: SyncException.Backoff) {
            assertEquals(now + 60_000, e.untilMs)
        }
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun nodeReassignmentResetsState() = runBlocking {
        populateZenAccount()
        val first = client.sync(fake.account(), localData())
        // Pretend the previous sync used another node; the token server now returns this one.
        val moved = first.account.copy(
            tokenServerToken = null,
            sync = first.account.sync.copy(apiEndpoint = "https://old-node.example/1.5/42"),
        )
        val writesBefore = fake.storageWrites().size
        now += 1000
        val second = client.sync(moved, localData())
        assertNotNull(second.bookmarks) // full re-download
        assertEquals(fake.url(fake.apiPath), second.account.sync.apiEndpoint)
        assertTrue(fake.storageWrites().size > writesBefore) // own records re-uploaded
    }

    @Test fun turningOffOpenTabsTakesOurTabsRecordDown() = runBlocking {
        populateZenAccount()
        val first = client.sync(fake.account(), localData())
        assertNotNull(fake.record("tabs", fake.deviceId))

        now += 60_000
        val off = client.sync(first.account, localData(engines = allEngines - "tabs"))
        assertEquals(emptyList<String>(), off.errors)
        assertNull("Zen no longer lists the tabs open when sharing was turned off", fake.record("tabs", fake.deviceId))
        assertNotNull("still a device that can receive tabs", fake.record("clients", fake.deviceId))
        assertNotNull(fake.record("tabs", "zenClient001"))

        now += 60_000
        val deletes = fake.requests.count { it.method == "DELETE" }
        val stillOff = client.sync(off.account, localData(engines = allEngines - "tabs"))
        assertEquals("only once", deletes, fake.requests.count { it.method == "DELETE" })

        now += 60_000
        client.sync(stillOff.account, localData())
        assertNotNull("turned on again: uploaded again", fake.record("tabs", fake.deviceId))
    }

    @Test fun deleteOwnRecordsOnlyTouchesOurIds() = runBlocking {
        populateZenAccount()
        val first = client.sync(fake.account(), localData(engines = setOf("clients", "tabs")))
        client.deleteOwnRecords(first.account)
        assertNull(fake.record("clients", fake.deviceId))
        assertNull(fake.record("tabs", fake.deviceId))
        assertNotNull(fake.record("clients", "zenClient001"))
        val deletes = fake.requests.filter { it.method == "DELETE" }.map { it.path.substringAfter(fake.apiPath) }
        assertEquals(listOf("/storage/tabs/${fake.deviceId}", "/storage/clients/${fake.deviceId}"), deletes)
    }

    @Test fun zenSpacesUploadRecordsRoundTrip() {
        val cleartexts = listOf(
            """{"id":"{aaaa}","kind":"space","data":{"uuid":"{aaaa}","name":"Work","icon":null,"theme":null,"containerGuid":null,"children":["T1"]}}""",
            """{"id":"T1","kind":"tab","data":{"tabId":"T1","url":"https://x/","title":"X","icon":"","containerGuid":null,"essential":false,"pinned":true,"workspaceUuid":"{aaaa}","folderId":null,"staticLabel":null,"hasStaticIcon":false,"defaultContainer":false}}""",
            """{"id":"layout","kind":"layout","data":{"spaces":["{aaaa}"],"essentials":{}}}""",
        ).map { SyncJson.parseToJsonElement(it).jsonObject }
        val decoded = ZenSpaces.fromRecords(cleartexts)
        val rebuilt = decoded.buildUploadRecords()
        assertEquals(cleartexts.toSet(), rebuilt.toSet())
        // Explicit nulls are kept (Zen's own records carry them).
        val tab = rebuilt.first { it["kind"]!!.jsonPrimitive.content == "tab" }["data"] as JsonObject
        assertTrue(tab.containsKey("folderId"))
    }
}
