package app.strata.browser.ui.sync

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.TabletAndroid
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import app.strata.browser.ui.components.CheckChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.strata.browser.BrowserActivity
import app.strata.browser.StrataApp
import app.strata.browser.engine.Profiles
import app.strata.browser.sync.SyncStatus
import app.strata.browser.ui.Notice
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.components.absorbTaps
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.ui.theme.windowChromeInsets
import app.strata.browser.util.Urls
import app.strata.sync.RemoteClient
import app.strata.sync.WebChannelBridge

private const val SIGNIN_PROFILE = "fxa-signin"

/** Deletes the sign-in sheet's profile (Mozilla's cookies and stored session) once no WebView uses it. */
internal fun deleteSignInProfile(attempt: Int = 0) {
    // Not WebView.postDelayed: a released WebView is detached for good, so its own queue never runs.
    Handler(Looper.getMainLooper()).postDelayed({
        if (!Profiles.supported) return@postDelayed
        val inUse = runCatching { ProfileStore.getInstance().deleteProfile(SIGNIN_PROFILE) }.exceptionOrNull() is IllegalStateException
        if (inUse && attempt < 4) deleteSignInProfile(attempt + 1)
    }, 1000)
}

/** Mozilla account sign-in, hosted in a throwaway WebView that talks to accounts.firefox.com. */
@Composable
fun SyncDialog(c: WindowController) {
    if (!c.syncDialog) return
    // A pairing link that arrives while the sheet is open (Zen's code scanned after tapping Sign In) starts the sheet
    // over with it: the page, its message listener and the busy/error state all belong to one sign-in flow.
    key(c.syncPairingUrl) { SignInSheet(c) }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun SignInSheet(c: WindowController) {
    val sync = c.app.sync
    val pairing = c.syncPairingUrl
    val account by sync.account.collectAsState() // a link can open this before the saved account was read
    val flow = remember(pairing) { runCatching { sync.beginSignIn(pairing) }.getOrNull() }
    val bridge = remember(flow) { flow?.let { sync.bridgeFor(it) } }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // A pairing link can come from any app or page, and signs Strata in to the account of whoever
    // made it: never over the current account, and only once the user says it's their own code.
    var pairingConfirmed by remember(pairing) { mutableStateOf(pairing == null) }
    val supported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
    fun close() { c.syncDialog = false; c.syncPairingUrl = null }
    // Back steps through the sign-in page's own history (e.g. back from "Forgot password"), then closes the sheet.
    var page by remember { mutableStateOf<WebView?>(null) }
    var pageCanGoBack by remember { mutableStateOf(false) }
    BackHandler(enabled = pageCanGoBack) { page?.goBack() }
    // Edge to edge, nothing resizes the window: keep the sheet off the system bars, cutout and window handle, and above
    // the keyboard (counted here only), so the sign-in page shrinks and keeps the focused field in view.
    val (top, bottom, keyboard) = windowChromeInsets(c.floatingWindow)

    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.35f)).absorbTaps { close() }
            .padding(top = top, bottom = bottom + keyboard).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            Modifier.padding(if (c.compact) 0.dp else 24.dp).widthIn(max = 560.dp).fillMaxWidth().heightIn(max = if (c.compact) maxHeight else 760.dp).absorbTaps().semantics { paneTitle = "Sync" },
            shape = RoundedCornerShape(if (c.compact) 0.dp else 24.dp), shadowElevation = 18.dp,
        ) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Sync, null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Sync with Zen Browser", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                        Text("Sign in with the Mozilla account you use in Zen", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { close() }) { Icon(Icons.Rounded.Close, "Close") }
                }
                HorizontalDivider()
                Box(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 420.dp)) {
                    when {
                        pairing != null && account != null && !busy -> // (busy: this sheet is the one signing in)
                            Message("Strata already syncs with a Mozilla account. To connect a different one, sign out in Settings > Sync first.")
                        !pairingConfirmed -> Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Message(
                                "A link wants to sign Strata in to a Mozilla account. Continue only if you just scanned the code " +
                                    "from Connect Another Device in your own Zen or Firefox: Strata will sync with the account that made it.",
                            )
                            Button(onClick = { pairingConfirmed = true }) { Text("Continue") }
                        }
                        !supported -> Message("Update Android System WebView to sign in. This version can't host the Mozilla account page safely.")
                        flow == null || bridge == null -> Message("This pairing link isn't from accounts.firefox.com.")
                        error != null -> Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Message(error!!)
                            if (flow.isPairing) {
                                // A pairing code works once: loading it again only shows a dead page.
                                Message("To try again, open Connect another device in Zen and scan its new code.")
                                OutlinedButton(onClick = { c.syncPairingUrl = null }) { Text("Sign In with Email Instead") }
                            } else {
                                Button(onClick = { error = null; busy = false }) { Text("Try Again") }
                            }
                        }
                        busy -> Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                            CircularProgressIndicator()
                            Spacer(Modifier.height(16.dp))
                            Text("Connecting to Zen…")
                        }
                        else -> AndroidView(
                            factory = { ctx ->
                                WebView(ctx).apply {
                                    if (Profiles.supported) runCatching {
                                        ProfileStore.getInstance().getOrCreateProfile(SIGNIN_PROFILE)
                                        WebViewCompat.setProfile(this, SIGNIN_PROFILE)
                                    }
                                    settings.javaScriptEnabled = true
                                    settings.domStorageEnabled = true
                                    webViewClient = object : WebViewClient() {
                                        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                                            pageCanGoBack = view.canGoBack()
                                        }

                                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                                            error = "The sign-in page stopped. Try again."
                                            return true
                                        }
                                    }
                                    val origin = Urls.originOf(flow.authorizeUrl) ?: "https://accounts.firefox.com"
                                    WebViewCompat.addDocumentStartJavaScript(this, WebChannelBridge.INJECTED_SCRIPT, setOf(origin))
                                    WebViewCompat.addWebMessageListener(this, WebChannelBridge.JS_OBJECT_NAME, setOf(origin)) { _, message, _, isMainFrame, reply ->
                                        if (!isMainFrame || message.type != androidx.webkit.WebMessageCompat.TYPE_STRING) return@addWebMessageListener
                                        val data = message.data ?: return@addWebMessageListener
                                        val result = bridge.onMessage(data)
                                        result.responseJson?.let { reply.postMessage(it) }
                                        when (val outcome = result.outcome) {
                                            is WebChannelBridge.Outcome.OAuthCode -> {
                                                busy = true
                                                // Not in this sheet's scope: closing it mustn't cancel the exchange (the code is single-use).
                                                sync.finishSignIn(flow, outcome) { signIn ->
                                                    signIn.onSuccess { close(); c.notice = Notice("Syncing with Zen Browser") }
                                                        .onFailure {
                                                            val text = sync.signInFailureText(it)
                                                            error = text
                                                            if (!c.syncDialog) c.notice = Notice(text) // the sheet was closed meanwhile
                                                        }
                                                }
                                            }
                                            WebChannelBridge.Outcome.Cancelled -> close()
                                            is WebChannelBridge.Outcome.Error -> error = outcome.message
                                            else -> {}
                                        }
                                    }
                                    loadUrl(flow.authorizeUrl)
                                    page = this
                                }
                            },
                            onRelease = { wv ->
                                if (page === wv) { page = null; pageCanGoBack = false }
                                wv.destroy()
                                deleteSignInProfile()
                            },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Message(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(24.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Settings → Sync. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SyncSettings(app: StrataApp) {
    val context = LocalContext.current
    val account by app.sync.account.collectAsState()
    val status by app.sync.status.collectAsState()
    val prefs by app.sync.prefs.collectAsState()
    val zen by app.sync.zenSpaces.collectAsState()
    val bookmarks by app.sync.bookmarks.collectAsState()
    val clients by app.sync.remoteClients.collectAsState()
    val session by app.store.state.collectAsState()
    var message by remember { mutableStateOf<String?>(null) }
    val card = Modifier.fillMaxWidth().padding(top = 14.dp).clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(16.dp)

    if (account == null) {
        Column(card) {
            Text("Sync with Zen Browser", fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                "Sign in with your Mozilla account to see Zen's open tabs here, send tabs between devices, share history, " +
                    "and bring over Zen's spaces, pinned tabs, essentials and bookmarks.",
                fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = {
                context.startActivity(Intent(context, BrowserActivity::class.java).setAction(BrowserActivity.ACTION_SYNC_SIGNIN).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }) { Text("Sign In") }
            Spacer(Modifier.height(10.dp))
            Text(
                "Or in Zen, open Settings → Sync → Connect another device and scan the QR code with your camera: with Strata as your default browser, " +
                    "the link opens here and connects automatically. You can also paste the link into the address bar.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    val acct = account!!
    Column(card) {
        Text(acct.email ?: "Mozilla account", fontWeight = FontWeight.Bold, fontSize = 17.sp)
        Text(
            when {
                status.running -> "Syncing…"
                status.error != null -> status.error!!
                status.lastSyncMs > 0 -> "Last synced ${DateUtils.getRelativeTimeSpanString(status.lastSyncMs)}"
                else -> "Not synced yet"
            },
            fontSize = 13.sp, color = if (status.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        status.warning?.takeIf { !status.running && status.error == null }?.let {
            Text(it, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { app.sync.syncNow(manual = true) }, enabled = !status.running) { Text("Sync Now") }
            if (status.needsSignIn) OutlinedButton(onClick = {
                context.startActivity(Intent(context, BrowserActivity::class.java).setAction(BrowserActivity.ACTION_SYNC_SIGNIN).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            }) { Text("Sign In Again") }
        }
    }
    Column(card) {
        Text("Sync", fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((engine, label) in listOf("tabs" to "Open tabs", "history" to "History", "bookmarks" to "Bookmarks", "spaces" to "Zen spaces")) {
                CheckChip(engine in prefs.engines, {
                    app.sync.updatePrefs { p -> p.copy(engines = if (engine in p.engines) p.engines - engine else p.engines + engine) }
                    if (engine == "tabs") app.sync.syncNow() // stop (or start) sharing open tabs now, not at the next sync
                }, label = { Text(label) })
            }
        }
        Spacer(Modifier.height(8.dp))
        val historyGone = prefs.historySpaceId != null && session.space(prefs.historySpaceId) == null
        Text(if (historyGone) "Pick a Space for history (its Space was deleted)" else "History comes from and goes to", fontSize = 13.sp)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            val spaces = session.orderedSpaces().filter { !it.isPrivate }
            for (sp in spaces) {
                CheckChip((prefs.historySpaceId ?: spaces.firstOrNull()?.id) == sp.id, { app.sync.updatePrefs { it.copy(historySpaceId = sp.id) } }, label = { Text(sp.name) })
            }
        }
        Spacer(Modifier.height(8.dp))
        var name by remember { mutableStateOf(app.sync.deviceName) }
        OutlinedTextField(name, { name = it; app.sync.updatePrefs { p -> p.copy(deviceName = it.ifBlank { null }) } }, label = { Text("This device's name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
    }
    Column(card) {
        Text("Bring over from Zen", fontWeight = FontWeight.SemiBold)
        val z = zen
        Text(
            if (z == null) "Zen spaces appear after a sync once “Sync Spaces” is on in Zen's Sync settings."
            else "${z.spaces.size} spaces, ${z.tabs.count { it.essential }} essentials, ${z.tabs.count { it.pinned && !it.essential }} pinned tabs, ${z.folders.size} folders",
            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            OutlinedButton(onClick = { message = "Imported ${app.sync.importZenSpaces()} tabs from Zen" }, enabled = z != null) { Text("Import Zen Spaces") }
            OutlinedButton(onClick = {
                val target = session.orderedSpaces().firstOrNull { !it.isPrivate }?.id ?: return@OutlinedButton
                message = "Imported ${app.sync.importBookmarks(target)} bookmarks"
            }, enabled = bookmarks != null) { Text("Import Bookmarks") }
        }
        message?.let { Text(it, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 6.dp)) }
    }
    if (clients.isNotEmpty()) {
        Column(card) {
            Text("Your devices", fontWeight = FontWeight.SemiBold)
            for (cl in clients) Text("${cl.name} · ${cl.tabs.size} tabs", fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp))
        }
    }
    TextButton(onClick = { app.sync.signOut() }, modifier = Modifier.padding(top = 8.dp)) { Text("Sign Out", color = MaterialTheme.colorScheme.error) }
    Text(
        "Strata signs in as a Firefox for Android client, because Mozilla only releases Sync keys to its own apps. Your account password and keys never leave this device unencrypted.",
        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(6.dp),
    )
}

/** Tabs open on your other devices (Zen, Firefox), shown in the sidebar's utility panel. [query]: only matching ones. */
@Composable
fun DevicesList(c: WindowController, query: String = "") {
    val clients by c.app.sync.remoteClients.collectAsState()
    val account by c.app.sync.account.collectAsState()
    val status by c.app.sync.status.collectAsState()
    val colors = LocalSpaceColors.current
    if (account == null) {
        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Sync with Zen Browser", fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            Text("See tabs from your other devices here.", fontSize = 13.sp, color = colors.contentSecondary, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Button(onClick = { c.syncDialog = true }) { Text("Sign In") }
        }
        return
    }
    if (clients.isEmpty()) {
        when {
            status.needsSignIn || (status.error != null && !status.running) -> SyncProblem(c, status)
            status.running -> Text("Syncing…", Modifier.fillMaxWidth().padding(24.dp), fontSize = 13.sp, color = colors.contentSecondary, textAlign = TextAlign.Center)
            else -> Text("No other devices yet. Open Zen with Sync turned on.", Modifier.padding(24.dp), fontSize = 13.sp, color = colors.contentSecondary, textAlign = TextAlign.Center)
        }
        return
    }
    val listed = remember(clients, query) {
        clients.map { cl ->
            // One row per page: a device with two tabs on one URL would otherwise reuse a key and crash the list.
            cl to cl.tabs.sortedByDescending { it.lastUsed }.distinctBy { it.url }
                .filter { query.isBlank() || it.title.contains(query, true) || it.url.contains(query, true) }.take(50)
        }.filter { (_, tabs) -> query.isBlank() || tabs.isNotEmpty() }
    }
    if (listed.isEmpty()) {
        app.strata.browser.ui.panels.EmptyState("No matches", "No tab on your other devices matches “$query”.")
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        // The tabs below are from the last sync that worked.
        if (status.needsSignIn) item(key = "sign-in") { SyncProblem(c, status) }
        for ((cl, tabs) in listed) {
            item(key = "c:${cl.id}") { DeviceHeader(cl) }
            for (tab in tabs) {
                item(key = "t:${cl.id}:${tab.url}") {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 46.dp).clip(RoundedCornerShape(12.dp))
                            .browserClickable({ c.open(tab.url, OpenIn.NEW_TAB) }).padding(start = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Favicon(tab.url, null, 16.dp, colors.accent)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(tab.title.ifBlank { tab.url }, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = LocalContentColor.current)
                            Text(Urls.displayHost(tab.url), fontSize = 11.sp, color = colors.contentSecondary, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

/** Why the device list may be empty or old: the error, and Sign In Again (sign-in revoked) or Try Again. */
@Composable
private fun SyncProblem(c: WindowController, status: SyncStatus) {
    val colors = LocalSpaceColors.current
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(status.error ?: "Sign in again to keep syncing.", fontSize = 13.sp, color = colors.contentSecondary, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        if (status.needsSignIn) Button(onClick = { c.syncDialog = true }) { Text("Sign In Again") }
        else OutlinedButton(onClick = { c.app.sync.syncNow(manual = true) }) { Text("Try Again") }
    }
}

@Composable
private fun DeviceHeader(cl: RemoteClient) {
    val colors = LocalSpaceColors.current
    Row(Modifier.padding(start = 18.dp, top = 14.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            when (cl.deviceKind) { "phone", "mobile" -> Icons.Rounded.PhoneAndroid; "tablet" -> Icons.Rounded.TabletAndroid; else -> Icons.Rounded.Computer },
            null, Modifier.size(14.dp), tint = colors.contentSecondary,
        )
        Spacer(Modifier.width(6.dp))
        Text(cl.name.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = colors.contentSecondary, maxLines = 1)
    }
}
