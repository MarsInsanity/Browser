package app.strata.browser

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.strata.browser.data.DesktopMode
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.JsBridge
import app.strata.browser.engine.PagePrompt
import app.strata.browser.engine.TabEngine
import app.strata.browser.engine.PageError
import app.strata.browser.engine.TabSession
import app.strata.browser.engine.UserAgents
import app.strata.browser.engine.WindowHost
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.TabKind
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.HttpAuthField
import app.strata.browser.util.Urls
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Site compatibility: uploads, permissions, pop-ups, reloads and other things pages ask the browser for. */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class SiteCompatTest {
    private val app get() = ApplicationProvider.getApplicationContext<StrataApp>()

    private open inner class TestHost(override val windowId: String) : WindowHost {
        override val activityContext: android.content.Context get() = app
        override val isCompact = false
        override fun showContextMenu(session: TabSession, info: ContextInfo) {}
        override fun showFileChooser(callback: ValueCallback<Array<Uri>>, params: WebChromeClient.FileChooserParams) = false
        override fun onTabOpenedFromPage(tabId: String, background: Boolean) {}
        override fun peek(url: String, source: TabSession) {}
        override fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) = onResult(false)
        override fun onSwipeNavigate(session: TabSession, back: Boolean) {}
        override fun onElementPicked(session: TabSession, selector: String, host: String) {}
        override fun openLinkFromPage(session: TabSession, url: String, background: Boolean) {}
    }

    private fun params(accept: Array<String>, multiple: Boolean, capture: Boolean = false) = object : WebChromeClient.FileChooserParams() {
        override fun getMode() = if (multiple) MODE_OPEN_MULTIPLE else MODE_OPEN
        override fun getAcceptTypes() = accept
        override fun isCaptureEnabled() = capture
        override fun getTitle(): CharSequence? = null
        override fun getFilenameHint(): String? = null
        override fun createIntent() = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(accept.firstOrNull() ?: "*/*")
    }

    @Test
    fun severalPickedFilesAllReachThePage() {
        val a = Uri.parse("content://media/picker/0/1")
        val b = Uri.parse("content://media/picker/0/2")
        val clip = ClipData.newRawUri(null, a).apply { addItem(ClipData.Item(b)) }
        // Several files come back only as ClipData, with no data URI.
        val result = Intent().apply { clipData = clip }
        assertArrayEquals(arrayOf(a, b), BrowserActivity.pickedFiles(android.app.Activity.RESULT_OK, result, null, null))
        assertArrayEquals(arrayOf(a), BrowserActivity.pickedFiles(android.app.Activity.RESULT_OK, Intent().setData(a), null, null))
        assertNull(BrowserActivity.pickedFiles(android.app.Activity.RESULT_CANCELED, result, null, null))

        // The camera's file counts only once it was written.
        val dir = java.io.File(app.cacheDir, "captures").apply { mkdirs() }
        val file = java.io.File(dir, "capture-test.jpg").apply { delete() }
        val captured = Uri.parse("content://app.strata.browser.files/captures/capture-test.jpg")
        assertNull(BrowserActivity.pickedFiles(android.app.Activity.RESULT_OK, null, captured, file))
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertArrayEquals(arrayOf(captured), BrowserActivity.pickedFiles(android.app.Activity.RESULT_OK, null, captured, file))
        // Files picked next to an offered camera win over the (unused) capture file.
        assertArrayEquals(arrayOf(a, b), BrowserActivity.pickedFiles(android.app.Activity.RESULT_OK, result, captured, file))
        file.delete()

        // Through the window: a multi-select upload field gets both files.
        val controller = Robolectric.buildActivity(BrowserActivity::class.java).setup()
        val activity = controller.get()
        var received: Array<Uri>? = null
        activity.showFileChooser({ received = it }, params(arrayOf("application/pdf"), multiple = true))
        val started = shadowOf(activity).nextStartedActivityForResult
        shadowOf(activity).receiveResult(started.intent, android.app.Activity.RESULT_OK, result)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertArrayEquals(arrayOf(a, b), received)
        controller.pause().stop().destroy()
    }

    @Test
    fun reloadingAFormResultAsksBeforeSendingItAgain() {
        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO) }
        var compact = false
        val host = object : TestHost("resubmit-window") { override val isCompact get() = compact }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://shop.example/order", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val client = shadowOf(wv).webViewClient
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var resent = 0
        var dropped = 0
        fun ask() = client.onFormResubmission(wv, android.os.Message.obtain(main) { dropped++ }, android.os.Message.obtain(main) { resent++ })

        // The user reloads: they're asked, and only OK sends the form again.
        ask()
        val prompt = s.prompt as PagePrompt.JsDialog
        assertEquals(PagePrompt.JsDialog.Kind.CONFIRM, prompt.kind)
        prompt.onResult(false, null)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(0 to 1, resent to dropped)
        assertNull(s.prompt)
        ask()
        (s.prompt as PagePrompt.JsDialog).onResult(true, null)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(1 to 1, resent to dropped)

        // The window crosses 600dp and the page reloads in the other mode: never resent, never asked.
        wv.loadUrl("https://shop.example/order")
        s.url = "https://shop.example/order"
        s.loading = false
        compact = true
        app.engine.refreshDesktopModes(host)
        org.junit.Assert.assertFalse(s.desktop)
        ask()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertNull(s.prompt)
        assertEquals(1 to 2, resent to dropped)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun approximateLocationIsEnoughForSites() {
        val fine = android.Manifest.permission.ACCESS_FINE_LOCATION
        val coarse = android.Manifest.permission.ACCESS_COARSE_LOCATION
        val asked = mutableListOf<List<String>>()
        var grantOnAsk = false
        val host = object : TestHost("location-window") {
            override fun requestAndroidPermissions(permissions: Array<String>, onResult: (Boolean) -> Unit) {
                asked += permissions.toList()
                // The user picks "Approximate": only coarse location is granted.
                if (grantOnAsk) shadowOf(app).grantPermissions(coarse)
                onResult(false)
            }
        }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        app.history.setSiteSetting(space.storageId, "maps.example", "location", "allow")
        val tab = app.store.openTab(space.id, "https://maps.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val chrome = shadowOf(app.engine.session(tab.id).webView!!).webChromeClient
        var allowed: Boolean? = null
        val callback = android.webkit.GeolocationPermissions.Callback { _, allow, _ -> allowed = allow }

        shadowOf(app).denyPermissions(fine, coarse)
        grantOnAsk = true
        chrome.onGeolocationPermissionsShowPrompt("https://maps.example", callback)
        assertEquals(true, allowed)
        assertEquals(listOf(listOf(fine, coarse)), asked)
        // Later requests don't ask again (Android ignores a request for precise location alone).
        allowed = null
        chrome.onGeolocationPermissionsShowPrompt("https://maps.example", callback)
        assertEquals(true, allowed)
        assertEquals(1, asked.size)
        // Neither granted: the site is refused.
        shadowOf(app).denyPermissions(fine, coarse)
        grantOnAsk = false
        chrome.onGeolocationPermissionsShowPrompt("https://maps.example", callback)
        assertEquals(false, allowed)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aSignInPopUpThatClosesItselfShowsItsOpenerAgain() {
        val c = WindowController(app, "popup-window")
        val space = c.currentSpace()
        val site = app.store.openTab(space.id, "https://shop.example/", TabKind.TEMP)
        c.select(site.id)
        val popup = app.store.openTab(space.id, "https://accounts.example/signin", TabKind.TEMP, openerId = site.id)
        c.select(popup.id)
        c.onPageClosedItself(popup.id)
        assertNull(app.store.current.tab(popup.id))
        assertEquals("the window shows the site again, not the Start Page", site.id, c.selectedTabId(space.id))
        assertNull("no 'Tab archived' notice", c.notice)
        Thread.sleep(300) // the Archive is written on a background thread
        org.junit.Assert.assertFalse("the pop-up isn't archived", app.history.archived(null, limit = 500).any { it.id == popup.id })

        // The engine hands window.close() to the window showing the page.
        val closed = mutableListOf<String>()
        val host = object : TestHost("popup-host") {
            override fun onPageClosedItself(tabId: String): Boolean { closed += tabId; return true }
        }
        app.engine.registerHost(host)
        val other = app.store.openTab(space.id, "https://accounts.example/oauth", TabKind.TEMP, openerId = site.id)
        app.engine.attach(other.id, android.widget.FrameLayout(app), host)
        val wv = app.engine.session(other.id).webView!!
        shadowOf(wv).webChromeClient.onCloseWindow(wv)
        assertEquals(listOf(other.id), closed)
        app.engine.close(other.id)
        app.engine.unregisterHost(host)
    }

    private fun request(url: String, redirect: Boolean, gesture: Boolean) = object : android.webkit.WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = true
        override fun isRedirect() = redirect
        override fun hasGesture() = gesture
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    @Test
    fun appRedirectsOfBrowserStartedNavigationsOfferTheApp() {
        val host = TestHost("oauth-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://example.com/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val client = shadowOf(wv).webViewClient
        val callback = "com.example.app:/oauth2redirect?code=1"

        // An app opened the sign-in page; the provider redirects straight back to the app.
        app.engine.load(s, "https://idp.example/authorize?client_id=app")
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request(callback, redirect = true, gesture = false)))
        assertEquals(callback, (s.prompt as PagePrompt.ExternalApp).url)
        s.prompt = null

        // A page navigating by itself, without a tap, still can't open apps.
        client.shouldOverrideUrlLoading(wv, request("https://idp.example/next", redirect = false, gesture = false))
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request(callback, redirect = true, gesture = false)))
        assertNull(s.prompt)
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request("market://details?id=x", redirect = false, gesture = false)))
        assertNull(s.prompt)
        // A tapped link that redirects to an app asks.
        client.shouldOverrideUrlLoading(wv, request("https://idp.example/go", redirect = false, gesture = true))
        client.shouldOverrideUrlLoading(wv, request(callback, redirect = true, gesture = false))
        assertEquals(callback, (s.prompt as PagePrompt.ExternalApp).url)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun requestingTheDesktopSiteLeavesTheMobileHost() {
        val e = TabEngine
        assertEquals("youtube.com", e.desktopSiteKey("https://m.youtube.com/watch?v=1"))
        assertEquals("youtube.com", e.desktopSiteKey("https://www.youtube.com/"))
        assertEquals("en.wikipedia.org", e.desktopSiteKey("https://en.m.wikipedia.org/wiki/DHL"))

        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO) }
        val host = object : TestHost("toggle-window") { override val isCompact = true }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://en.m.wikipedia.org/wiki/DHL", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        wv.loadUrl("https://en.m.wikipedia.org/wiki/DHL")
        s.url = "https://en.m.wikipedia.org/wiki/DHL"
        org.junit.Assert.assertFalse(s.desktop)
        app.engine.toggleDesktop(tab.id)
        assertEquals(true, s.desktop)
        assertEquals("the desktop host, not a reload of the mobile one", "https://en.wikipedia.org/wiki/DHL", shadowOf(wv).lastLoadedUrl)
        assertEquals("on", app.history.siteSettings(space.storageId, "en.wikipedia.org")["desktop"])
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aSitesDesktopChoiceAppliesOnEveryNavigation() {
        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO) }
        val host = TestHost("per-site-window") // wide: desktop sites by default
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        app.history.setSiteSetting(space.storageId, "youtube.com", "desktop", "off")
        val tab = app.store.openTab(space.id, "https://www.google.com/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val client = shadowOf(wv).webViewClient
        assertEquals(true, s.desktop)

        // A result tapped on Google opens YouTube the way the user asked for it there.
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request("https://www.youtube.com/watch?v=1", redirect = false, gesture = true)))
        assertEquals(false, s.desktop)
        assertEquals("https://www.youtube.com/watch?v=1", shadowOf(wv).lastLoadedUrl)
        // The next site, without a choice of its own, gets the window's default again.
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request("https://example.org/", redirect = false, gesture = true)))
        assertEquals(true, s.desktop)
        // Same mode: the navigation just goes ahead.
        assertEquals(false, client.shouldOverrideUrlLoading(wv, request("https://example.org/a", redirect = false, gesture = true)))
        // A redirect chain switches once at most.
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request("https://m.youtube.com/", redirect = true, gesture = false)))
        assertEquals(false, s.desktop)
        assertEquals(false, client.shouldOverrideUrlLoading(wv, request("https://example.net/", redirect = true, gesture = false)))
        assertEquals(false, s.desktop)
        // Typed addresses too.
        app.engine.load(s, "https://example.org/")
        assertEquals(true, s.desktop)
        app.engine.load(s, "https://youtube.com/")
        assertEquals(false, s.desktop)
        app.history.setSiteSetting(space.storageId, "youtube.com", "desktop", null)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun siteSettingsApplyAtOnce() {
        // A reload right after a Site Controls switch must see it, though the write is in the background.
        val h = app.history
        repeat(20) { i ->
            h.setSiteSetting("s", "site$i.example", "blocking", "off")
            assertEquals("off", h.siteSettings("s", "site$i.example")["blocking"])
            h.setSiteSetting("s", "site$i.example", "desktop", "on")
            assertEquals(mapOf("blocking" to "off", "desktop" to "on"), h.siteSettings("s", "site$i.example"))
            h.setSiteSetting("s", "site$i.example", "blocking", null)
            assertEquals(mapOf("desktop" to "on"), h.siteSettings("s", "site$i.example"))
            h.clearSiteSettings("s", "site$i.example")
            assertEquals(emptyMap<String, String>(), h.siteSettings("s", "site$i.example"))
        }
    }

    @Test
    fun anAddressTypedInAnUnloadedTabLoadsForThatWindow() {
        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO) }
        val typing = object : TestHost("typing-window") { override val activityContext = android.content.ContextWrapper(app) }
        // A window opened later (e.g. a Custom Tab in another app's task), phone-sized.
        val later = object : TestHost("later-window") {
            override val activityContext = android.content.ContextWrapper(app)
            override val isCompact = true
        }
        app.engine.registerHost(typing)
        app.engine.registerHost(later)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "about:blank", TabKind.TEMP)
        app.engine.load(tab.id, "https://example.com/", typing)
        val s = app.engine.session(tab.id)
        assertEquals(typing.activityContext, (s.webView!!.context as android.content.MutableContextWrapper).baseContext)
        assertEquals("the typing window is wide", true, s.desktop)
        app.engine.close(tab.id)
        app.engine.unregisterHost(later)
        app.engine.unregisterHost(typing)
    }

    @Test
    fun appLinksTypedOrPickedFromMenusOpenTheirApp() {
        assertEquals(true, Urls.isExternalScheme("mailto:me@example.com"))
        assertEquals(true, Urls.isExternalScheme("whatsapp://send?text=hi"))
        assertEquals(false, Urls.isExternalScheme("https://example.com/mailto:x"))
        assertEquals(false, Urls.isExternalScheme("about:blank"))
        assertEquals(false, Urls.isExternalScheme("example.com"))

        val c = WindowController(app, "mailto-window")
        val space = c.currentSpace()
        val tab = app.store.openTab(space.id, "https://example.com/contact", TabKind.TEMP)
        c.select(tab.id)
        val tabs = app.store.current.tabs.size
        c.open("mailto:me@example.com")
        val started = shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, started?.action)
        assertEquals("mailto:me@example.com", started?.dataString)
        assertEquals("the tab keeps its page", "https://example.com/contact", app.store.current.tab(tab.id)?.url)
        org.junit.Assert.assertFalse(app.engine.isLoaded(tab.id))
        // From a link menu: no empty tab either.
        c.open("tel:+15550100", OpenIn.NEW_TAB)
        assertEquals("tel:+15550100", shadowOf(app).nextStartedActivity?.dataString)
        assertEquals(tabs, app.store.current.tabs.size)
    }

    @Test
    fun pagesCantOpenDataDocumentsInTheTab() {
        val host = TestHost("data-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://example.com/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val wv = app.engine.session(tab.id).webView!!
        val client = shadowOf(wv).webViewClient
        for (url in listOf("data:text/html,<h1>Sign in to your bank", "data:text/html;base64,PGgxPg==", "data:,hello", "data:image/svg+xml,<svg/>", "data:application/xhtml+xml,x")) {
            assertEquals(url, true, client.shouldOverrideUrlLoading(wv, request(url, redirect = false, gesture = true)))
        }
        for (url in listOf("data:image/png;base64,iVBORw0KGgo=", "data:application/pdf;base64,JVBERi0=", "data:text/plain,hi")) {
            assertEquals(url, false, client.shouldOverrideUrlLoading(wv, request(url, redirect = false, gesture = true)))
        }
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aSiteVisitedDespiteACertificateErrorIsNotShownAsSecure() {
        assertEquals(true, Urls.isSecure("https://expired.example/"))
        Urls.markUntrusted("https://expired.example/login")
        assertEquals(false, Urls.isSecure("https://expired.example/"))
        assertEquals(false, Urls.isSecure("https://expired.example/account"))
        assertEquals("other sites keep their lock", true, Urls.isSecure("https://example.com/"))
        assertEquals(false, Urls.isSecure("http://example.com/"))
    }

    /** A JsResult that reports how it was answered (its constructor and receiver are hidden APIs). */
    private fun jsResult(answers: MutableList<Boolean>): android.webkit.JsResult {
        val receiverClass = Class.forName("android.webkit.JsResult\$ResultReceiver")
        val receiver = java.lang.reflect.Proxy.newProxyInstance(receiverClass.classLoader, arrayOf(receiverClass)) { _, m, args ->
            if (m.name == "onJsResultComplete") answers += android.webkit.JsResult::class.java.getMethod("getResult").invoke(args[0]) as Boolean
            null
        }
        return org.robolectric.util.ReflectionHelpers.callConstructor(
            android.webkit.JsResult::class.java, org.robolectric.util.ReflectionHelpers.ClassParameter.from(receiverClass, receiver),
        )
    }

    @Test
    fun pagesCanBeStoppedFromLoopingDialogsAndPromptsAreAlwaysAnswered() {
        val host = TestHost("dialog-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://scam.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val chrome = shadowOf(wv).webChromeClient
        val answers = mutableListOf<Boolean>()

        assertEquals(true, chrome.onJsAlert(wv, "https://scam.example/", "Your computer is infected", jsResult(answers)))
        val first = s.prompt as PagePrompt.JsDialog
        assertNull("the first dialog doesn't offer to stop", first.suppress)
        first.onResult(true, null)
        chrome.onJsAlert(wv, "https://scam.example/", "Call this number", jsResult(answers))
        val second = s.prompt as PagePrompt.JsDialog
        org.junit.Assert.assertNotNull(second.suppress)
        second.suppress!!()
        second.onResult(true, null)
        // Stopped: further dialogs are answered at once and never shown; leaving the page still works.
        val again = jsResult(answers)
        val againConfirm = jsResult(answers)
        assertEquals(true, chrome.onJsAlert(wv, "https://scam.example/", "again", again))
        assertEquals(true, chrome.onJsConfirm(wv, "https://scam.example/", "again?", againConfirm))
        assertEquals(true, chrome.onJsBeforeUnload(wv, "https://scam.example/", "", jsResult(answers)))
        assertNull(s.prompt)
        assertEquals(true, shadowOf(again).wasCancelled())
        assertEquals(true, shadowOf(againConfirm).wasCancelled())
        assertEquals("the two shown alerts, then leaving the page", listOf(true, true, true), answers)
        // A new page may show dialogs again.
        s.resetForNavigation("https://example.com/")
        val delete = jsResult(answers)
        chrome.onJsConfirm(wv, "https://example.com/", "Delete?", delete)
        val confirm = s.prompt as PagePrompt.JsDialog

        // A second prompt never leaves the first one unanswered.
        var location: Pair<Boolean, Boolean>? = null
        s.prompt = PagePrompt.Permission("https://example.com", listOf("location")) { allow, remember -> s.prompt = null; location = allow to remember }
        assertEquals("the confirm was answered no", true, shadowOf(delete).wasCancelled())
        org.junit.Assert.assertNotSame(confirm, s.prompt)
        // A cancelled camera request doesn't clear the unrelated location prompt.
        val camera = object : android.webkit.PermissionRequest() {
            override fun getOrigin(): Uri = Uri.parse("https://example.com")
            override fun getResources() = arrayOf(RESOURCE_VIDEO_CAPTURE)
            override fun grant(resources: Array<out String>?) {}
            override fun deny() {}
        }
        chrome.onPermissionRequestCanceled(camera)
        assertEquals(listOf("location"), (s.prompt as PagePrompt.Permission).resources)
        s.prompt = PagePrompt.HttpAuth("example.com", "Router") { _, _ -> s.prompt = null }
        assertEquals("location was declined, not remembered", false to false, location)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land")
    fun theCompactLayoutOnATabletStillGetsTabletSites() {
        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO, compactLayout = true) }
        val controller = Robolectric.buildActivity(BrowserActivity::class.java).setup()
        val activity = controller.get()
        assertEquals("the phone layout", true, activity.isCompact)
        assertEquals("in a full-screen tablet window", false, activity.isPhoneSized)
        val tab = app.store.openTab(activity.controller.currentSpace().id, "https://example.com/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(activity), activity)
        val s = app.engine.session(tab.id)
        assertEquals("Automatic requests desktop sites in wide windows", true, s.desktop)
        org.junit.Assert.assertFalse(s.webView!!.settings.userAgentString.contains("Mobile"))
        app.engine.close(tab.id)
        controller.pause().stop().destroy()
        app.settings.update { it.copy(compactLayout = false) }
    }

    @Test
    fun mobileSitesFollowTheWindowBetweenPhoneAndTabletSizes() {
        app.settings.update { it.copy(desktopMode = DesktopMode.NEVER) }
        var phone = true
        val host = object : TestHost("never-desktop-window") { override val isCompact get() = phone }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://example.com/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        wv.loadUrl("https://example.com/")
        s.url = "https://example.com/"
        assertEquals(true, wv.settings.userAgentString.contains(" Mobile "))
        // The floating window is maximised: the tablet identity, never desktop.
        phone = false
        app.engine.refreshDesktopModes(host)
        assertEquals(false, s.desktop)
        assertEquals(false, wv.settings.userAgentString.contains(" Mobile "))
        phone = true
        app.engine.refreshDesktopModes(host)
        assertEquals(true, wv.settings.userAgentString.contains(" Mobile "))
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
        app.settings.update { it.copy(desktopMode = DesktopMode.AUTO) }
    }

    @Test
    fun uploadFieldsOfferEveryAcceptedTypeAndOnlyPhotoFieldsAskForTheCamera() {
        assertEquals(listOf("application/pdf", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            BrowserActivity.acceptedMimeTypes(arrayOf(".pdf,.DOCX")))
        assertEquals(listOf("image/png", "application/pdf"), BrowserActivity.acceptedMimeTypes(arrayOf("image/png, application/pdf")))
        assertEquals(emptyList<String>(), BrowserActivity.acceptedMimeTypes(arrayOf("")))
        assertEquals(emptyList<String>(), BrowserActivity.acceptedMimeTypes(arrayOf(".pdf", "*/*")))

        val controller = Robolectric.buildActivity(BrowserActivity::class.java).setup()
        val activity = controller.get()
        shadowOf(app).denyPermissions(android.Manifest.permission.CAMERA)
        // A job application's CV field: both document types, no camera, no permission dialog.
        activity.showFileChooser({}, params(arrayOf(".pdf,.docx"), multiple = false))
        val docs = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_GET_CONTENT, docs.action)
        assertEquals("*/*", docs.type)
        assertEquals(2, docs.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.size)
        // A field without accept: the files, without asking for the camera first.
        activity.showFileChooser({}, params(arrayOf(""), multiple = false))
        val any = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_GET_CONTENT, any.action)
        assertEquals("*/*", any.type)
        shadowOf(app).grantPermissions(android.Manifest.permission.CAMERA)
        // Without capture: the picker.
        activity.showFileChooser({}, params(arrayOf("image/*"), multiple = false))
        val chooser = shadowOf(activity).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        // <input accept="image/*" capture>: straight to the camera once it's allowed.
        assumeTrue("AndroidX FileProvider compares canonical roots with '/', which Windows paths cannot match", java.io.File.separatorChar == '/')
        activity.showFileChooser({}, params(arrayOf("image/*"), multiple = false, capture = true))
        assertEquals(android.provider.MediaStore.ACTION_IMAGE_CAPTURE, shadowOf(activity).nextStartedActivityForResult.intent.action)
        controller.pause().stop().destroy()
    }

    @Test
    fun newTabsOpenedForAppLinksOrDownloadsDontStayEmpty() {
        val host = TestHost("popup-handoff-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val page = app.store.openTab(space.id, "https://news.example/story", TabKind.TEMP)
        app.engine.attach(page.id, android.widget.FrameLayout(app), host)
        val opener = app.engine.session(page.id)
        opener.url = "https://news.example/story"
        val wv = opener.webView!!
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        fun popup(): Pair<String, android.webkit.WebView> {
            val msg = android.os.Message.obtain(main, 0, wv.WebViewTransport())
            assertEquals(true, shadowOf(wv).webChromeClient.onCreateWindow(wv, false, true, msg))
            val id = app.store.current.tabs.last { it.openerId == page.id && app.engine.isLoaded(it.id) && app.store.current.tab(it.id) != null }.id
            return id to app.engine.session(id).webView!!
        }

        // "Share on WhatsApp" with target=_blank: the new tab goes, the story asks to open the app.
        val (shareTab, shareView) = popup()
        assertEquals(true, shadowOf(shareView).webViewClient.shouldOverrideUrlLoading(shareView, request("whatsapp://send?text=story", redirect = false, gesture = false)))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertNull(app.store.current.tab(shareTab))
        assertEquals("whatsapp://send?text=story", (opener.prompt as PagePrompt.ExternalApp).url)
        opener.prompt = null

        // A target=_blank file link: downloaded from the story, no empty tab left behind.
        val (fileTab, fileView) = popup()
        shadowOf(fileView).downloadListener.onDownloadStart("https://news.example/report.pdf", "UA", "attachment; filename=report.pdf", "application/pdf", 10)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertNull(app.store.current.tab(fileTab))
        app.engine.close(page.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aPageStartingMoreDownloadsByItselfAsksFirst() {
        val host = TestHost("downloads-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://files.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        s.url = "https://files.example/"
        val wv = s.webView!!
        val dm = shadowOf(app.getSystemService(android.app.DownloadManager::class.java))
        fun download(n: Int) = shadowOf(wv).downloadListener.onDownloadStart("https://files.example/app$n.apk", "UA", null, "application/vnd.android.package-archive", 10)
        val before = dm.requestCount

        download(1)
        assertEquals("the first download goes through", before + 1, dm.requestCount)
        download(2)
        assertEquals("the next one waits", before + 1, dm.requestCount)
        val prompt = s.prompt as PagePrompt.Permission
        assertEquals(listOf("downloads"), prompt.resources)
        prompt.onResult(true, true)
        assertEquals(before + 2, dm.requestCount)
        assertEquals("allow", app.history.siteSettings(space.storageId, "files.example")["downloads"])
        download(3)
        assertEquals("allowed for the site", before + 3, dm.requestCount)
        app.history.setSiteSetting(space.storageId, "files.example", "downloads", "deny")
        download(4)
        assertEquals(before + 3, dm.requestCount)
        assertNull(s.prompt)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun theAndroidVersionHintLooksLikeChromes() {
        val ua = UserAgents
        assertEquals("17.0.0", ua.platformVersion("17"))
        assertEquals("14.1.0", ua.platformVersion("14.1"))
        assertEquals("12.1.2", ua.platformVersion("12.1.2.3"))
        assertEquals("0.0.0", ua.platformVersion(null))
    }

    @Test
    fun turningOffTheCurrentChromeVersionUpdatesOpenTabs() {
        val host = TestHost("version-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://example.com/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val wv = app.engine.session(tab.id).webView!!
        UserAgents.followStable = true
        app.settings.update { it.copy(followChromeStable = false) }
        wv.settings.userAgentString = "stale"
        app.refreshIdentity(force = true)
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        org.junit.Assert.assertNotEquals("open tabs get the WebView version at once", "stale", wv.settings.userAgentString)
        // Nothing changed: open tabs are left alone.
        wv.settings.userAgentString = "stale"
        app.refreshIdentity()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals("stale", wv.settings.userAgentString)
        app.settings.update { it.copy(followChromeStable = true) }
        UserAgents.followStable = true
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    private fun subresource(url: String) = object : android.webkit.WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = false
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    @Test
    fun aSiteWhoseSecurityCheckKeepsComingBackGetsWebViewsOwnIdentity() {
        val host = TestHost("challenge-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://shop.example.com/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val client = shadowOf(wv).webViewClient
        app.engine.load(s, "https://shop.example.com/item")
        val chromeUa = wv.settings.userAgentString
        org.junit.Assert.assertTrue(chromeUa.contains("Chrome/") && !chromeUa.contains("; wv)"))
        val challenge = "https://shop.example.com/cdn-cgi/challenge-platform/h/b/orchestrate/chl_page/v1?ray=8f1"
        // "Just a moment...": the first challenge is normal, and so is its page asking for the script twice.
        client.shouldInterceptRequest(wv, subresource(challenge))
        client.shouldInterceptRequest(wv, subresource(challenge))
        // A Turnstile widget on the page and Cloudflare's invisible detection script aren't challenge pages.
        client.shouldInterceptRequest(wv, subresource("https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/b/orchestrate/chl_api/v1?ray=8f2"))
        client.shouldInterceptRequest(wv, subresource("https://shop.example.com/cdn-cgi/challenge-platform/scripts/jsd/main.js"))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(false, s.nativeIdentity)
        // The same site challenges the tab again a minute after the solve: the Chrome identity didn't hold.
        s.challengeAt -= 60_000
        client.shouldInterceptRequest(wv, subresource(challenge))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(true, s.nativeIdentity)
        assertEquals("remembered for the whole site", TabEngine.IDENTITY_WEBVIEW, app.history.siteSettings(space.storageId, "example.com")[TabEngine.SITE_IDENTITY])
        org.junit.Assert.assertNotEquals(chromeUa, wv.settings.userAgentString)
        assertEquals("the page reloads in it", "https://shop.example.com/item", shadowOf(wv).lastLoadedUrl)
        // Other sites keep the Chrome identity; the site's other hosts get WebView's.
        app.engine.load(s, "https://other.example.org/")
        assertEquals(false, s.nativeIdentity)
        assertEquals(chromeUa, wv.settings.userAgentString)
        app.engine.load(s, "https://www.example.com/")
        assertEquals(true, s.nativeIdentity)
        // Site Controls switches the site back to Chrome's.
        app.engine.setNativeIdentity(tab.id, false)
        assertEquals(false, s.nativeIdentity)
        assertEquals(chromeUa, wv.settings.userAgentString)
        assertEquals(null, app.history.siteSettings(space.storageId, "example.com")[TabEngine.SITE_IDENTITY])
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun pageZoomBelongsToTheSiteInEachSpace() {
        val host = TestHost("zoom-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val default = app.settings.current.defaultZoom
        fun open(spaceId: String, url: String) = app.store.openTab(spaceId, url, TabKind.TEMP).also {
            app.engine.attach(it.id, android.widget.FrameLayout(app), host)
        }
        val a = open(space.id, "https://news.example/")
        val b = open(space.id, "https://news.example/other")
        val c = open(space.id, "https://shop.example/")
        val p = open(app.privateSpace().id, "https://news.example/")
        val (sa, sb, sc, sp) = listOf(a, b, c, p).map { app.engine.session(it.id) }
        app.engine.setZoom(a.id, 150)
        // The site's other open pages follow; other sites and other Spaces keep theirs.
        assertEquals(150 to 150, sa.zoom to sb.zoom)
        assertEquals(default, sc.zoom)
        assertEquals(default, sp.zoom)
        assertEquals("150", app.history.siteSettings(space.storageId, "news.example")[TabEngine.SITE_ZOOM])
        // A page of the site opens at it in any tab of the Space (the bridge answers at document start).
        val bridge = sc.webView!!.getTag(R.id.strata_bridge) as JsBridge
        sc.pageUrlForBlocking = "https://news.example/later" // as the page's own request sets it
        assertEquals(150, bridge.zoom("https://news.example/later"))
        sc.pageUrlForBlocking = "https://shop.example/"
        assertEquals(default, bridge.zoom("https://shop.example/"))
        assertEquals(default, (sp.webView!!.getTag(R.id.strata_bridge) as JsBridge).zoom("https://news.example/later"))
        // Following a link to another site: that site's zoom, shown in Site Controls.
        val wv = sa.webView!!
        shadowOf(wv).webViewClient.onPageStarted(wv, "https://shop.example/", null)
        assertEquals(default, sa.zoom)
        // Back to the default, the site forgets it.
        app.engine.setZoom(b.id, default)
        assertEquals(null, app.history.siteSettings(space.storageId, "news.example")[TabEngine.SITE_ZOOM])
        listOf(a, b, c, p).forEach { app.engine.close(it.id) }
        app.engine.unregisterHost(host)
    }

    @Test
    fun backOnALinkOpenedTabsFirstPageReturnsToTheTabThatOpenedIt() {
        val c = WindowController(app, "opener-window")
        val space = c.currentSpace()
        val opener = app.store.openTab(space.id, "https://news.example/", TabKind.TEMP, title = "News")
        val child = app.store.openTab(space.id, "https://news.example/story", TabKind.TEMP, title = "Story", openerId = opener.id)
        c.select(child.id)
        assertEquals(true, c.returnsToOpener(child.id))
        assertEquals("not the opener itself", false, c.returnsToOpener(opener.id))
        // A trackpad swipe back may start on the first page: the window would return to the opener.
        var returns = true
        val host = object : TestHost("opener-host") { override fun returnsToOpener(session: TabSession) = returns }
        app.engine.registerHost(host)
        app.engine.attach(child.id, android.widget.FrameLayout(app), host)
        val wv = app.engine.session(child.id).webView!!
        assertEquals(true, wv.input?.canSwipeNavigate(true))
        returns = false
        assertEquals("nothing to go back to", false, wv.input?.canSwipeNavigate(true))
        app.engine.unregisterHost(host)
        // The toolbar's Back (and the swipe, through the window): the link-opened tab closes, the opener shows.
        c.back(child.id)
        assertEquals(null, app.store.current.tab(child.id))
        assertEquals(opener.id, c.selectedTabId())
    }

    @Test
    fun clientHintsMatchChromeOnAndroid() {
        // "Request desktop site" in Chrome reports what its "X11; Linux x86_64" user agent says.
        assertEquals(UserAgents.PlatformHints("Linux", "", "", "x86", 64), UserAgents.platformHints(desktop = true))
        val android = UserAgents.platformHints(desktop = false)
        assertEquals("Android", android.platform)
        assertEquals("" to 0, android.architecture to android.bitness)
        // Chrome's form factor follows its mobile bit: tablets say Desktop, never Tablet.
        assertEquals(listOf("Mobile"), UserAgents.formFactors(desktop = false, compact = true))
        assertEquals(listOf("Desktop"), UserAgents.formFactors(desktop = false, compact = false))
        assertEquals(listOf("Desktop"), UserAgents.formFactors(desktop = true, compact = true))
    }

    @Test
    fun iconRequestsCarryTheBrowserIdentity() {
        val hints = UserAgents.lowEntropyHints()
        val major = UserAgents.major()
        assertEquals(true, hints["sec-ch-ua"]!!.contains("\"Google Chrome\";v=\"$major\""))
        assertEquals("?0", hints["sec-ch-ua-mobile"])
        assertEquals("\"Android\"", hints["sec-ch-ua-platform"])
        org.junit.Assert.assertFalse(UserAgents.tablet().contains("okhttp"))
    }

    @Test
    fun appLinksOpenInTheirOwnTaskAndMissingAppsGetTheirStorePage() {
        val host = object : TestHost("launch-window") { override val activityContext = android.content.ContextWrapper(app) }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://meet.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val client = shadowOf(wv).webViewClient

        client.shouldOverrideUrlLoading(wv, request("mailto:me@example.com", redirect = false, gesture = true))
        (s.prompt as PagePrompt.ExternalApp).onResult(true)
        val started = shadowOf(app).nextStartedActivity
        assertEquals("mailto:me@example.com", started.dataString)
        assertEquals("never stacked into the browser's window", Intent.FLAG_ACTIVITY_NEW_TASK, started.flags and Intent.FLAG_ACTIVITY_NEW_TASK)

        // An intent: link for an app that isn't installed (and no store app): its store page.
        shadowOf(app).checkActivities(true)
        client.shouldOverrideUrlLoading(wv, request("intent://join?id=1#Intent;scheme=zoommtg;package=us.zoom.videomeetings;end", redirect = false, gesture = true))
        (s.prompt as PagePrompt.ExternalApp).onResult(true)
        assertEquals("https://play.google.com/store/apps/details?id=us.zoom.videomeetings", shadowOf(wv).lastLoadedUrl)
        shadowOf(app).checkActivities(false)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aSiteSetToBlockExternalAppsNeverOpensOneAndAllowSkipsTheQuestion() {
        val host = object : TestHost("apps-window") { override val activityContext = android.content.ContextWrapper(app) }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://shop.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val client = shadowOf(wv).webViewClient
        val site = Urls.host(s.url)!!
        val withFallback = "intent://item/1#Intent;scheme=shopapp;package=com.example.shop;S.browser_fallback_url=https%3A%2F%2Fshop.example%2Fitem%2F1;end"

        // Block wins even over a tap: no question, no app; the page's own fallback still loads.
        app.history.setSiteSetting(space.storageId, site, TabEngine.SITE_APPS, "deny")
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request("mailto:me@example.com", redirect = false, gesture = true)))
        assertNull(s.prompt)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request(withFallback, redirect = false, gesture = true)))
        assertNull(s.prompt)
        assertNull(shadowOf(app).nextStartedActivity)
        assertEquals("https://shop.example/item/1", shadowOf(wv).lastLoadedUrl)

        // Allow opens the app at once, but still only for a tap.
        app.history.setSiteSetting(space.storageId, site, TabEngine.SITE_APPS, "allow")
        client.shouldOverrideUrlLoading(wv, request("mailto:me@example.com", redirect = false, gesture = true))
        assertNull(s.prompt)
        assertEquals("mailto:me@example.com", shadowOf(app).nextStartedActivity?.dataString)
        client.shouldOverrideUrlLoading(wv, request("https://shop.example/next", redirect = false, gesture = false))
        client.shouldOverrideUrlLoading(wv, request("mailto:me@example.com", redirect = false, gesture = false))
        assertNull(shadowOf(app).nextStartedActivity)

        // Back to Ask: the question again.
        app.history.setSiteSetting(space.storageId, site, TabEngine.SITE_APPS, null)
        client.shouldOverrideUrlLoading(wv, request("mailto:me@example.com", redirect = false, gesture = true))
        assertEquals("mailto:me@example.com", (s.prompt as PagePrompt.ExternalApp).url)
        assertNull(shadowOf(app).nextStartedActivity)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun httpsFirstUpgradesAndAsksBeforeOpeningAnHttpOnlySite() {
        assertEquals("HTTPS-First is on by default", true, app.settings.current.httpsUpgrade)
        val host = TestHost("upgrade-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://example.com/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val client = shadowOf(wv).webViewClient

        // A link to http is upgraded.
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request("http://old.example/page", redirect = false, gesture = true)))
        assertEquals("https://old.example/page", shadowOf(wv).lastLoadedUrl)
        // The site redirects https back to http: no loop, and no http page without asking.
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request("http://old.example/page", redirect = true, gesture = true)))
        assertEquals(PageError.Insecure("http://old.example/page"), s.error)
        // "Continue to http://": opened, and remembered for the site (later links aren't upgraded).
        app.engine.continueBlocked(tab.id)
        assertNull(s.error)
        assertEquals("http://old.example/page", shadowOf(wv).lastLoadedUrl)
        assertEquals(false, client.shouldOverrideUrlLoading(wv, request("http://old.example/other", redirect = false, gesture = true)))
        assertEquals("allow", app.history.siteSettings(space.storageId, "old.example")[TabEngine.SITE_HTTP])

        // An upgraded address whose certificate is bad: the question, not a certificate warning.
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request("http://intranet.example/", redirect = false, gesture = true)))
        val handler = sslHandler()
        @Suppress("DEPRECATION") val cert = android.net.http.SslCertificate("x", "x", "2020-01-01", "2021-01-01")
        @Suppress("DEPRECATION") client.onReceivedSslError(wv, handler, android.net.http.SslError(android.net.http.SslError.SSL_IDMISMATCH, cert, "https://intranet.example/"))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(true, shadowOf(handler).wasCancelCalled())
        assertNull(s.prompt)
        assertEquals(PageError.Insecure("http://intranet.example/"), s.error)
        assertEquals("nothing opened over http without asking", "https://intranet.example/", shadowOf(wv).lastLoadedUrl)

        // An upgrade that never loaded doesn't make a later typed https:// address ask about http.
        s.error = null
        assertEquals(true, client.shouldOverrideUrlLoading(wv, request("http://nas.example/", redirect = false, gesture = true)))
        app.engine.load(s, "https://nas.example/typed")
        val typed = sslHandler()
        @Suppress("DEPRECATION") client.onReceivedSslError(wv, typed, android.net.http.SslError(android.net.http.SslError.SSL_IDMISMATCH, cert, "https://nas.example/typed"))
        assertEquals(false, shadowOf(typed).wasCancelCalled())
        assertEquals("the certificate warning", true, s.prompt is PagePrompt.SslError)
        s.prompt = null

        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun addressesFromAppsHistoryAndRestoredTabsOpenOverHttpsFirst() {
        val host = TestHost("https-first-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        fun opened(url: String): String? {
            val tab = app.store.openTab(space.id, url, TabKind.TEMP)
            app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
            return shadowOf(app.engine.session(tab.id).webView!!).lastLoadedUrl.also { app.engine.close(tab.id) }
        }
        // A tab opened at an http:// address (a link from another app, a restored tab) loads over HTTPS.
        assertEquals("https://news.example/story?id=1", opened("http://news.example/story?id=1"))
        // Hosts starting with a digit are real sites (they were once taken for IP addresses).
        assertEquals("https://9gag.example/", opened("http://9gag.example/"))
        // The local network has no certificates to check: as it is.
        assertEquals("http://192.168.1.1/", opened("http://192.168.1.1/"))
        assertEquals("http://router/", opened("http://router/"))
        assertEquals("http://printer.local/", opened("http://printer.local/"))
        assertEquals("http://localhost:8080/", opened("http://localhost:8080/"))
        // A site chosen to open over HTTP stays so.
        app.history.setSiteSetting(space.storageId, "plain.example", TabEngine.SITE_HTTP, "allow")
        assertEquals("http://plain.example/", opened("http://plain.example/"))
        // HTTPS-First off: as it is.
        app.settings.update { it.copy(httpsUpgrade = false) }
        assertEquals("http://news.example/", opened("http://news.example/"))
        app.settings.update { it.copy(httpsUpgrade = true) }
        app.engine.unregisterHost(host)
    }

    @Test
    fun goingBackFromTheHttpQuestionWithNothingBehindOpensANewTab() {
        val host = TestHost("https-first-back")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "http://old.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))
        val s = app.engine.session(tab.id)
        assertEquals("https://old.example/", shadowOf(s.webView!!).lastLoadedUrl)
        val handler = sslHandler()
        @Suppress("DEPRECATION") val cert = android.net.http.SslCertificate("x", "x", "2020-01-01", "2021-01-01")
        @Suppress("DEPRECATION") shadowOf(s.webView!!).webViewClient.onReceivedSslError(s.webView!!, handler, android.net.http.SslError(android.net.http.SslError.SSL_IDMISMATCH, cert, "https://old.example/"))
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(PageError.Insecure("http://old.example/"), s.error)
        app.engine.leaveBlocked(tab.id)
        assertNull(s.error)
        assertEquals("the tab is a new tab now", Urls.NEW_TAB, app.store.current.tab(tab.id)!!.url)
        assertNull(app.history.siteSettings(space.storageId, "old.example")[TabEngine.SITE_HTTP])
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aPagesPrintButtonOpensThePrintDialog() {
        val printed = mutableListOf<String>()
        val host = object : TestHost("print-window") { override fun print(session: TabSession) { printed += session.tabId } }
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://airline.example/boarding-pass", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val wv = app.engine.session(tab.id).webView!!
        val bridge = wv.getTag(R.id.strata_bridge) as JsBridge
        // A page calling print() by itself gets nothing.
        bridge.print()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(emptyList<String>(), printed)
        // Its Print button, tapped: the dialog, once per tap.
        android.os.SystemClock.sleep(10)
        val now = android.os.SystemClock.uptimeMillis()
        wv.dispatchTouchEvent(android.view.MotionEvent.obtain(now, now, android.view.MotionEvent.ACTION_DOWN, 10f, 10f, 0))
        bridge.print()
        bridge.print()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(listOf(tab.id), printed)
        org.junit.Assert.assertTrue(app.assets.open("js/content.js").bufferedReader().readText().contains("B.print()"))
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun popUpsWithoutATapAreBlockedAndReportedUnlessTheSiteIsAllowed() {
        val host = TestHost("popups-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://bank.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        s.url = "https://bank.example/"
        val wv = s.webView!!
        assertEquals("pop-ups reach the browser, which decides", true, wv.settings.javaScriptCanOpenWindowsAutomatically)
        val chrome = shadowOf(wv).webChromeClient
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        fun open(gesture: Boolean) = chrome.onCreateWindow(wv, true, gesture, android.os.Message.obtain(main, 0, wv.WebViewTransport()))
        // A 3-D Secure pop-up opened after a slow request (no tap any more): blocked, and said so.
        assertEquals(false, open(gesture = false))
        assertEquals(true, s.popupBlocked)
        // Site Controls' Allow: pop-ups for the site, and the page retries.
        WindowController(app, "popups-controller").allowPopups(tab.id)
        assertEquals("allow", app.history.siteSettings(space.storageId, "bank.example")["popups"])
        assertEquals(true, open(gesture = false))
        s.resetForNavigation("https://bank.example/next")
        assertEquals(false, s.popupBlocked)
        app.store.current.tabs.filter { it.openerId == tab.id }.forEach { app.engine.close(it.id) }
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun sitesAskingForAClientCertificateGetAndroidsPicker() {
        val controller = Robolectric.buildActivity(BrowserActivity::class.java).setup()
        val activity = controller.get()
        val tab = app.store.openTab(activity.controller.currentSpace().id, "https://portal.corp.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(activity), activity)
        val wv = app.engine.session(tab.id).webView!!
        var cancelled = false
        val request = object : android.webkit.ClientCertRequest() {
            override fun getKeyTypes() = arrayOf("RSA")
            override fun getPrincipals(): Array<java.security.Principal>? = null
            override fun getHost() = "portal.corp.example"
            override fun getPort() = 443
            override fun proceed(privateKey: java.security.PrivateKey?, chain: Array<out java.security.cert.X509Certificate>?) {}
            override fun ignore() {}
            override fun cancel() { cancelled = true }
        }
        shadowOf(wv).webViewClient.onReceivedClientCertRequest(wv, request)
        assertEquals("the system certificate picker", "com.android.keychain.CHOOSER", shadowOf(activity).nextStartedActivity?.action)
        assertEquals("waiting for the user's choice", false, cancelled)
        app.engine.close(tab.id)
        controller.pause().stop().destroy()
    }

    private fun sslHandler(): android.webkit.SslErrorHandler = org.robolectric.util.ReflectionHelpers.callConstructor(android.webkit.SslErrorHandler::class.java)

    @Test
    fun certificateErrorsFromOtherHostsDontInterruptThePage() {
        val host = TestHost("ssl-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://news.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        val client = shadowOf(wv).webViewClient
        @Suppress("DEPRECATION") val cert = android.net.http.SslCertificate("bad", "bad", "2020-01-01", "2021-01-01")
        app.engine.load(s, "https://news.example/story")

        // A third-party image or script with an expired certificate: blocked quietly.
        val ad = sslHandler()
        @Suppress("DEPRECATION") client.onReceivedSslError(wv, ad, android.net.http.SslError(android.net.http.SslError.SSL_EXPIRED, cert, "https://cdn.expired.example/ad.js"))
        assertEquals(true, shadowOf(ad).wasCancelCalled())
        assertNull(s.prompt)

        // The page's own certificate: the warning; Visit Anyway proceeds and drops the lock.
        val page = sslHandler()
        @Suppress("DEPRECATION") client.onReceivedSslError(wv, page, android.net.http.SslError(android.net.http.SslError.SSL_EXPIRED, cert, "https://news.example/story"))
        (s.prompt as PagePrompt.SslError).onResult(true)
        assertEquals(true, shadowOf(page).wasProceedCalled())
        assertEquals(false, Urls.isSecure("https://news.example/story"))
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun blobDownloadsSurviveRevokedUrlsAndSeveralAtOnceAndSayWhenTheyFail() {
        val saved = mutableListOf<Pair<String, String>>()
        var failed: Boolean? = null
        val session = TabSession("blob-tab")
        val bridge = JsBridge(session, app.blocker, levelFor = { BlockingLevel.OFF }, zoomFor = { 100 }, events = object : JsBridge.Events {
            override fun onPageInfo(session: TabSession, themeColor: Int?, iconUrl: String?, iconSize: Int) {}
            override fun onElementPicked(session: TabSession, selector: String, host: String) {}
            override fun onBlobDownloaded(session: TabSession, base64: String, mime: String, fileName: String) { saved += fileName to base64 }
            override fun onBlobFailed(session: TabSession, tooLarge: Boolean) { failed = tooLarge }
        })
        // "Download all": two in flight at once, each nonce good for one file.
        bridge.blobNonces += listOf("n1", "n2", "n3")
        bridge.blob("n1", "QQ==", "text/csv", "report.csv")
        bridge.blob("n2", "Qg==", "text/csv", "../../evil/name.csv")
        bridge.blob("n1", "Qw==", "text/csv", "again.csv")
        bridge.blob("forged", "RA==", "text/csv", "forged.csv")
        bridge.blobFailed("n3", "large")
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertEquals(listOf("report.csv" to "QQ==", ".._.._evil_name.csv" to "Qg=="), saved)
        assertEquals(true, failed)

        // The script that reads the blob handles failures and keeps the page's file name.
        val host = TestHost("blob-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://sheets.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), host)
        val wv = app.engine.session(tab.id).webView!!
        shadowOf(wv).downloadListener.onDownloadStart("blob:https://sheets.example/3f2a", "UA", null, "text/csv", 10)
        val js = shadowOf(wv).lastEvaluatedJavascript
        org.junit.Assert.assertTrue(js, js.contains(".catch(") && js.contains("blobFailed") && js.contains("dlname"))
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun httpSignInFieldsAreTheSitesLoginForPasswordManagers() {
        val user = HttpAuthField(app, "router.local", password = false)
        val pass = HttpAuthField(app, "router.local", password = true)
        assertEquals(true, user.autofillHints?.contains(android.view.View.AUTOFILL_HINT_USERNAME))
        assertEquals(true, pass.autofillHints?.contains(android.view.View.AUTOFILL_HINT_PASSWORD))
        assertEquals(android.view.View.IMPORTANT_FOR_AUTOFILL_YES, pass.importantForAutofill)
        assertEquals(android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD, pass.inputType and android.text.InputType.TYPE_MASK_VARIATION)
        val structure = RecordingStructure()
        pass.onProvideAutofillStructure(structure, 0)
        assertEquals("matched to the site, not to Strata", "router.local", structure.recordedDomain)
    }

    @Test
    fun aPageFromAClosedWindowIsRebuiltWhereAutofillCanReachIt() {
        val first = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        val second = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        val customTab = object : TestHost("closing-custom-tab") { override val activityContext: android.content.Context = first.get() }
        val main = object : TestHost("main-window") { override val activityContext: android.content.Context = second.get() }
        app.engine.registerHost(customTab)
        app.engine.registerHost(main)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://login.example/", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(first.get()), customTab)
        val built = app.engine.session(tab.id).webView!!
        // The window is still open: moving the page there keeps it as it is.
        app.engine.attach(tab.id, android.widget.FrameLayout(second.get()), main)
        org.junit.Assert.assertSame(built, app.engine.session(tab.id).webView)
        app.engine.attach(tab.id, android.widget.FrameLayout(first.get()), customTab)
        // "Open in Strata": the Custom Tab finishes and the page moves to the main window.
        first.get().finish()
        app.engine.attach(tab.id, android.widget.FrameLayout(second.get()), main)
        val rebuilt = app.engine.session(tab.id).webView!!
        org.junit.Assert.assertNotSame(built, rebuilt)
        assertEquals(second.get(), (rebuilt.context as android.content.MutableContextWrapper).baseContext)
        app.engine.close(tab.id)
        app.engine.unregisterHost(customTab)
        app.engine.unregisterHost(main)
        first.pause().stop().destroy()
        second.pause().stop().destroy()
    }

    private fun idleForBlocker() = shadowOf(android.os.Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(5))

    @Test
    fun theAddressFieldFollowsThePageWhenItIsShownAgain() {
        val host = TestHost("address-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://one.example/", TabKind.TEMP)
        val frame = android.widget.FrameLayout(app)
        app.engine.attach(tab.id, frame, host)
        idleForBlocker()
        val s = app.engine.session(tab.id)
        val wv = s.webView!!
        // The page went on and the tab never heard: the address field still names the old page.
        shadowOf(wv).pushEntryToHistory("https://one.example/")
        shadowOf(wv).pushEntryToHistory("https://github.example/releases")
        assertEquals("https://one.example/", s.url)
        app.engine.detach(tab.id, frame)
        app.engine.attach(tab.id, frame, host)
        assertEquals("shown again: the address of the page on screen", "https://github.example/releases", s.url)
        org.junit.Assert.assertTrue("Back follows the page", s.canGoBack)
        assertEquals("https://github.example/releases", app.store.current.tab(tab.id)!!.url)
        // And when its window comes back to the front.
        shadowOf(wv).pushEntryToHistory("https://three.example/")
        app.engine.syncWindowPages("address-window")
        assertEquals("https://three.example/", s.url)
        // A page still loading or showing an error keeps the address it was given.
        s.loading = true
        shadowOf(wv).pushEntryToHistory("https://four.example/")
        app.engine.syncWindowPages("address-window")
        assertEquals("https://three.example/", s.url)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun aRestoredPageNeverSitsUnderANewerAddress() {
        val host = TestHost("restore-window")
        app.engine.registerHost(host)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://github.example/releases", TabKind.TEMP)
        val frame = android.widget.FrameLayout(app)
        app.engine.attach(tab.id, frame, host)
        idleForBlocker()
        val s = app.engine.session(tab.id)
        shadowOf(s.webView!!).pushEntryToHistory("https://github.example/")
        shadowOf(s.webView!!).pushEntryToHistory("https://github.example/releases")
        // Unloaded and shown again: the restored history is the page, no reload, Back as before.
        app.engine.detach(tab.id, frame)
        app.engine.unload(tab.id)
        app.engine.attach(tab.id, frame, host)
        idleForBlocker()
        // (Robolectric's restore also records the restored address as "loaded"; a real load sends headers.)
        assertNull("restored, not reloaded", shadowOf(s.webView!!).lastAdditionalHttpHeaders)
        assertEquals("https://github.example/releases", s.url)
        org.junit.Assert.assertTrue(s.canGoBack)
        // The page went on and the tab never heard: restored, the page on screen wins and the
        // address field follows it (no jump back to the address it had).
        shadowOf(s.webView!!).pushEntryToHistory("https://github.example/issues")
        app.engine.detach(tab.id, frame)
        app.engine.unload(tab.id)
        app.engine.attach(tab.id, frame, host)
        idleForBlocker()
        assertNull(shadowOf(s.webView!!).lastAdditionalHttpHeaders)
        assertEquals("https://github.example/issues", s.url)
        assertEquals("https://github.example/issues", app.store.current.tab(tab.id)!!.url)
        // Given another address while unloaded: shown again, it goes on to that address instead of
        // showing the restored page under it.
        app.engine.detach(tab.id, frame)
        app.engine.unload(tab.id)
        app.engine.load(s, "https://m.youtube.example/")
        app.engine.attach(tab.id, frame, host)
        idleForBlocker()
        assertEquals("https://m.youtube.example/", shadowOf(s.webView!!).lastLoadedUrl)
        assertEquals("https://m.youtube.example/", s.url)
        org.junit.Assert.assertTrue("the restored pages are behind it", s.canGoBack)
        app.engine.close(tab.id)
        app.engine.unregisterHost(host)
    }

    @Test
    fun closingATabNotLoadedSinceTheLastStartForgetsItsHistory() {
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://old.example/", TabKind.TEMP)
        val saved = java.io.File(java.io.File(app.filesDir, "tabstate").apply { mkdirs() }, "${tab.id}.bin")
        saved.writeBytes(byteArrayOf(1, 2, 3))
        app.engine.close(tab.id)
        org.junit.Assert.assertFalse("a reused id could never show this page", saved.exists())
    }

    @Test
    fun openInStrataNeverRoutesToTheClosingCustomTab() {
        val first = Robolectric.buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        val customTab = object : TestHost("handing-over") { override val activityContext: android.content.Context = first.get() }
        val other = TestHost("other-window")
        app.engine.registerHost(customTab)
        app.engine.registerHost(other)
        val space = app.store.current.orderedSpaces().first { !it.isPrivate }
        val tab = app.store.openTab(space.id, "https://github.example/releases", TabKind.TEMP)
        app.engine.attach(tab.id, android.widget.FrameLayout(first.get()), customTab)
        assertEquals("an open window showing the tab", "handing-over", app.engine.openWindowShowing(tab.id, except = "main"))
        assertNull("not the window asking", app.engine.openWindowShowing(tab.id, except = "handing-over"))
        first.get().finish()
        assertNull("a closing window shows nothing any more", app.engine.openWindowShowing(tab.id, except = "main"))
        val sheet = object : TestHost("a-custom-tab") { override val isCustomTab = true }
        app.engine.registerHost(sheet)
        app.engine.attach(tab.id, android.widget.FrameLayout(app), sheet)
        assertNull("nor does a Custom Tab", app.engine.openWindowShowing(tab.id, except = "main"))
        app.engine.attach(tab.id, android.widget.FrameLayout(app), other)
        assertEquals("other-window", app.engine.openWindowShowing(tab.id, except = "main"))
        app.engine.unregisterHost(sheet)
        app.engine.close(tab.id)
        app.engine.unregisterHost(customTab)
        app.engine.unregisterHost(other)
        first.pause().stop().destroy()
    }
}
