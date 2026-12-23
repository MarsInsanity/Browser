package app.strata.sync

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/** Passes that end early: what they had downloaded only reaches the app with a finished pass, so it must come again. */
class InterruptedSyncTest {
    private lateinit var fake: FakeSyncServer
    private val http = OkHttpClient()
    private var now = 1764288000000L
    private lateinit var auth: FxaAuth
    private lateinit var client: SyncClient

    @Before fun setUp() {
        fake = FakeSyncServer().start()
        auth = FxaAuth(http, fake.fxaConfig()) { now }
        client = SyncClient(http, auth) { now }
        fake.setupMetaAndKeys()
        zenVisits("hist1aaaaaaa", "https://zen-browser.app/")
        zenBookmarks("bmk1aaaaaaaa")
        zenSpace("Work")
    }

    @After fun tearDown() = fake.stop()

    private fun zenVisits(guid: String, url: String, modifiedMs: Long = fake.tick()) =
        fake.putRecord("history", """{"id":"$guid","histUri":"$url","title":"Page","visits":[{"date":1764287000000000,"type":1}]}""", modifiedMs)

    private fun zenSpace(name: String) =
        fake.putRecord("spaces", """{"id":"{aaaa}","kind":"space","data":{"uuid":"{aaaa}","name":"$name","icon":null,"theme":null,"containerGuid":null,"children":[]}}""")

    private fun zenBookmarks(vararg guids: String) {
        fake.putRecord("bookmarks", """{"id":"menu","type":"folder","parentid":"places","title":"menu","children":[${guids.joinToString(",") { "\"$it\"" }}]}""")
        guids.forEach { fake.putRecord("bookmarks", """{"id":"$it","type":"bookmark","parentid":"menu","title":"$it","bmkUri":"https://$it.example/"}""") }
    }

    private fun local(history: List<LocalVisit> = emptyList(), since: Long? = null) =
        LocalData("Strata", emptyList(), history, since, setOf("clients", "tabs", "history", "bookmarks", "spaces"))

    /** A pass whose connection goes at [at]: the account the app keeps from it. */
    private suspend fun droppedPass(account: FxaAccount, at: String, data: LocalData = local()): FxaAccount {
        fake.dropConnection = { it.contains(at) }
        try {
            client.sync(account, data)
        } catch (e: SyncException.Network) {
            return e.account!!
        } finally {
            fake.dropConnection = null
            now += 60_000
        }
        error("the pass should have failed")
    }

    @Test fun whatADroppedPassDownloadedComesWithTheNextOne() = runBlocking {
        // The first sync after signing in.
        var account = droppedPass(fake.account(), "/storage/spaces")
        val first = client.sync(account, local())
        assertEquals(listOf("https://zen-browser.app/"), first.remoteHistory.map { it.url })
        assertNotNull(first.bookmarks?.find("bmk1aaaaaaaa"))
        assertEquals(listOf("Work"), first.zenSpaces?.spaces?.map { it.name })

        // Later: a visit, a deletion, a bookmark and a renamed space in Zen, and a pass that uploads our visits, then drops.
        zenVisits("hist2aaaaaaa", "https://new.example/")
        fake.putRecord("history", """{"id":"hist1aaaaaaa","deleted":true}""")
        zenBookmarks("bmk1aaaaaaaa", "bmk2aaaaaaaa")
        zenSpace("Office")
        now += 60_000
        val ours = local(history = listOf(LocalVisit(7, "https://ours.example/", "Ours", listOf(now to 1))))
        var uploads = 0
        fake.beforeWrite = { if (it == "history") uploads++ }
        account = droppedPass(first.account, "/storage/spaces", ours)
        assertEquals("the visits went up before the drop", 1, uploads)
        val next = client.sync(account, ours)
        assertEquals(listOf("https://new.example/"), next.remoteHistory.map { it.url }.filter { it != "https://ours.example/" })
        assertEquals(listOf("hist1aaaaaaa"), next.deletedHistoryIds)
        assertNotNull(next.bookmarks?.find("bmk2aaaaaaaa"))
        assertEquals(listOf("Office"), next.zenSpaces?.spaces?.map { it.name })
        assertEquals("uploading them again changes nothing", listOf(7L), next.uploadedHistoryIds)

        // Nothing is downloaded over and over once a pass went through.
        now += 60_000
        val last = client.sync(next.account, local())
        assertEquals(emptyList<RemoteVisit>(), last.remoteHistory)
        assertNull(last.bookmarks)
        assertEquals(EngineStatus.UNCHANGED, last.engineStatus["spaces"])
    }

    @Test fun aResetAskedForByAnotherDeviceSurvivesADroppedPass() = runBlocking {
        val first = client.sync(fake.account(), local())
        fake.putRecord("clients", """{"id":"${fake.deviceId}","name":"Strata","type":"mobile","formfactor":"tablet","fxaDeviceId":"${fake.deviceId}","commands":[{"command":"resetEngine","args":["bookmarks"]}]}""")
        now += 60_000
        // The command is handled (and taken off the server) in the pass that then drops.
        val account = droppedPass(first.account, "/storage/history", local(since = null, history = listOf(LocalVisit(1, "https://a.example/", "A", listOf(now to 1)))))
        val next = client.sync(account, local())
        assertNotNull("downloaded again, as asked", next.bookmarks)
        assertEquals("only what was asked for", EngineStatus.UNCHANGED, next.engineStatus["spaces"])
    }

    @Test fun theHistoryLimitIsForAFirstDownloadOnly() = runBlocking {
        val day = 24 * 3600 * 1000L
        val limit = { now - 30 * day }
        val first = client.sync(fake.account(), local(since = limit()))
        // Off for 40 days. Zen changed and deleted pages meanwhile, some of it more than 30 days ago.
        val left = fake.clockMs
        zenVisits("hist3aaaaaaa", "https://soon-after.example/", left + 5 * day)
        fake.putRecord("history", """{"id":"hist1aaaaaaa","deleted":true}""", left + 5 * day)
        zenVisits("hist4aaaaaaa", "https://yesterday.example/", left + 39 * day)
        now += 40 * day
        fake.clockMs = left + 40 * day
        val back = client.sync(first.account, local(since = limit()))
        assertEquals(setOf("https://soon-after.example/", "https://yesterday.example/"), back.remoteHistory.map { it.url }.toSet())
        assertEquals(listOf("hist1aaaaaaa"), back.deletedHistoryIds)

        // Mozilla moved the account to another server: a first download again, so only the last 30 days.
        now += 60_000
        val moved = back.account.copy(tokenServerToken = null, sync = back.account.sync.copy(apiEndpoint = "https://old-node.example/1.5/42"))
        assertEquals(listOf("https://yesterday.example/"), client.sync(moved, local(since = limit())).remoteHistory.map { it.url })
    }
}
