package app.strata.browser.ui.overlays

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.PageError
import app.strata.browser.engine.TabSession
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.ChromeButton
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.components.absorbTaps
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.components.hostOverflow
import app.strata.browser.ui.page.ErrorOverlay
import app.strata.browser.ui.sidebar.MenuEntry
import app.strata.browser.ui.theme.LocalAppSettings
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.ui.theme.isDark
import app.strata.browser.ui.theme.windowChromeInsets
import app.strata.browser.util.Urls

@Composable
fun PeekOverlay(c: WindowController) {
    val peek = c.peek ?: return
    val colors = LocalSpaceColors.current
    val state by c.store.state.collectAsState()
    val current = c.currentSpace(state)
    val origin = state.space(peek.spaceId)
    val hidden = c.peekHidden(state)
    // Store-side deletion and a re-lock do not call switchSpace; hide at once, then discard through the same guard.
    LaunchedEffect(current.id, origin?.id, hidden) { c.closePeekAtBoundary(state) }
    if (hidden) return
    val space = origin ?: current
    val host = c.activity ?: return
    val entrance = remember(peek.session.tabId) { Animatable(0.85f) }
    LaunchedEffect(peek.session.tabId) { entrance.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)) }
    var menu by remember { mutableStateOf(false) }
    var spaceMenu by remember { mutableStateOf(false) }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)).absorbTaps { c.closePeek() },
        contentAlignment = Alignment.Center,
    ) {
        val w = if (c.compact) maxWidth - 28.dp else (maxWidth * 0.76f).coerceIn(minOf(600.dp, maxWidth - 56.dp), 1180.dp)
        val h = if (c.compact) maxHeight - 96.dp else (maxHeight * 0.78f).coerceIn(minOf(430.dp, maxHeight - 120.dp), 820.dp)
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.graphicsLayer { scaleX = entrance.value; scaleY = entrance.value; alpha = ((entrance.value - 0.85f) / 0.15f).coerceIn(0f, 1f) }) {
            Surface(
                Modifier.size(w, h).absorbTaps().semantics { paneTitle = "Peek" },
                shape = RoundedCornerShape(if (c.compact) 24.dp else 15.dp),
                shadowElevation = 24.dp,
                color = Color.White,
            ) {
                Box {
                    androidx.compose.runtime.key(peek.session.tabId) {
                        AndroidView(
                            factory = { ctx -> FrameLayout(ctx) },
                            update = { frame ->
                                // Re-runs when the page crashes, is unloaded or reloads (both are read here), as
                                // PageSlot's does. Not once the Peek closed or became a tab: its page is gone, or
                                // the tab's slot has it.
                                val owner = peek.session.hostWindowId
                                val crashed = peek.session.error is PageError.Crashed
                                if (!crashed && c.peek?.session === peek.session && (owner == null || owner == c.windowId)) {
                                    c.engine.attach(peek.session.tabId, frame, host)
                                }
                            },
                            onRelease = { frame -> c.engine.detach(peek.session.tabId, frame) },
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                    // Blocked, only works over HTTP, unreachable or crashed: said here too, with the same choices.
                    peek.session.error?.let {
                        val id = peek.session.tabId
                        ErrorOverlay(it, onRetry = { c.engine.reload(id) }, onBack = { c.leavePeekNotice() }, onContinue = { c.engine.continueBlocked(id) })
                    }
                    if (peek.session.loading) {
                        Box(Modifier.align(Alignment.TopStart).fillMaxWidth(peek.session.progress / 100f).height(3.dp).background(colors.accent))
                    }
                    peek.session.prompt?.let { app.strata.browser.ui.components.PagePromptDialog(it) }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(shape = RoundedCornerShape(22.dp), shadowElevation = 4.dp, color = MaterialTheme.colorScheme.surface) {
                    ChromeButton(Icons.Rounded.Close, "Close", { c.closePeek() }, tint = MaterialTheme.colorScheme.onSurface)
                }
                // Measured after Close and More, and the Space name ellipsizes: in a narrow window at a
                // large font size it wrapped onto a second line the 40dp button cut off.
                Surface(Modifier.weight(1f, fill = false), shape = RoundedCornerShape(22.dp), shadowElevation = 4.dp, color = colors.accent) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.weight(1f, fill = false).heightIn(min = 40.dp).browserClickable({ c.promotePeek() }).padding(start = 14.dp, end = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Favicon(peek.session.url, peek.session.favicon, 16.dp, colors.onAccent)
                            Spacer(Modifier.width(8.dp))
                            Text("Open in ${space.name}", Modifier.weight(1f, fill = false), color = colors.onAccent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Box {
                            ChromeButton(Icons.Rounded.ExpandMore, "Choose Space", { spaceMenu = true }, tint = colors.onAccent, size = 36.dp)
                            DropdownMenu(spaceMenu, { spaceMenu = false }) {
                                state.orderedSpaces().filter { !it.isPrivate }.forEach { sp ->
                                    MenuEntry("Open in ${sp.name}", Icons.Rounded.SwapHoriz) { spaceMenu = false; c.promotePeek(sp.id) }
                                }
                            }
                        }
                    }
                }
                Surface(shape = RoundedCornerShape(22.dp), shadowElevation = 4.dp, color = MaterialTheme.colorScheme.surface) {
                    Box {
                        ChromeButton(Icons.Rounded.MoreHoriz, "More", { menu = true }, tint = MaterialTheme.colorScheme.onSurface)
                        DropdownMenu(menu, { menu = false }) {
                            val url = peek.session.url
                            MenuEntry("Open in New Tab", Icons.Rounded.Tab) { menu = false; c.closePeek(); c.open(url, OpenIn.NEW_TAB) }
                            MenuEntry("Open in Split View", Icons.Rounded.VerticalSplit) { menu = false; c.closePeek(); c.open(url, OpenIn.SPLIT) }
                            MenuEntry("Copy Link", Icons.Rounded.Link) { menu = false; c.copy(url, "Link copied") }
                            MenuEntry("Share…", Icons.Rounded.Share) { menu = false; c.share(url, peek.session.title) }
                            // With the Peek's Space profile (its sign-ins), from the page the link was on.
                            MenuEntry("Download Linked File", Icons.Rounded.Download) {
                                menu = false
                                c.downloadPicked(
                                    url, space, peek.session.webView?.settings?.userAgentString,
                                    peek.sourceTabId?.let { c.engine.peekSession(it)?.url }, peek.sourceTabId,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Desktop-style context menu for pages (right click, two-finger click or long press). */
@Composable
fun PageContextMenu(c: WindowController) {
    val (session, info) = c.contextMenu ?: return
    val density = LocalDensity.current
    val state by c.store.state.collectAsState()
    val space = state.space(state.tab(session.tabId)?.spaceId) ?: c.currentSpace(state)
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.offset(with(density) { info.x.toDp() }, with(density) { info.y.toDp() })) {
            DropdownMenu(expanded = true, onDismissRequest = { c.contextMenu = null }, modifier = Modifier.widthIn(min = 240.dp)) {
                ContextMenuItems(c, session, info, space, state.orderedSpaces().filter { !it.isPrivate && it.id != space.id })
            }
        }
    }
}

@Composable
private fun ContextMenuItems(c: WindowController, session: TabSession, info: ContextInfo, space: app.strata.browser.model.Space, otherSpaces: List<app.strata.browser.model.Space>) {
    fun done(block: () -> Unit) = { c.contextMenu = null; block() }
    val link = info.linkUrl
    val image = info.imageUrl
    val selection = info.selection?.takeIf { it.isNotBlank() }
    val tabId = session.tabId
    val engineName = c.app.settings.searchEngineFor(space).name

    // Navigation row, like desktop browsers.
    Row(Modifier.padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        val tint = MaterialTheme.colorScheme.onSurface
        ChromeButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", done { c.engine.goBack(tabId) }, enabled = session.canGoBack, tint = tint)
        ChromeButton(Icons.AutoMirrored.Rounded.ArrowForward, "Forward", done { c.engine.goForward(tabId) }, enabled = session.canGoForward, tint = tint)
        ChromeButton(Icons.Rounded.Refresh, "Reload", done { c.engine.reload(tabId) }, tint = tint)
        Spacer(Modifier.weight(1f))
        ChromeButton(Icons.Rounded.Share, "Share Page", done { c.share(session.url, session.title) }, tint = tint)
    }
    HorizontalDivider()

    if (link != null && Urls.isExternalScheme(link)) {
        // mailto:, tel:, intent:… links belong to an app; they can't open in a tab.
        Text(link.take(200), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp).widthIn(max = 280.dp))
        MenuEntry("Open in App", Icons.Rounded.OpenInNew, onClick = done { c.openInApp(link) })
        val address = link.substringBefore(':').lowercase().let { scheme ->
            if (scheme in setOf("mailto", "tel", "sms")) Uri.decode(link.substringAfter(':').substringBefore('?')) else link
        }
        MenuEntry("Copy Address", Icons.Rounded.Link, onClick = done { c.copy(address, "Address copied") })
    } else if (link != null) {
        Text(Urls.displayUrl(link), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = hostOverflow(link),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp).widthIn(max = 280.dp))
        MenuEntry("Open in New Tab", Icons.Rounded.Tab, onClick = done { c.openNew(link, space, select = true, opener = tabId) })
        MenuEntry("Open in Background", Icons.Rounded.Layers, onClick = done { c.openNew(link, space, select = false, opener = tabId) })
        MenuEntry("Peek", Icons.Rounded.Visibility, onClick = done { c.peekUrl(link, session) })
        MenuEntry("Open in Split View", Icons.Rounded.VerticalSplit, onClick = done { c.open(link, OpenIn.SPLIT) })
        MenuEntry("Open in New Window", Icons.Rounded.OpenInNew, onClick = done { c.open(link, OpenIn.NEW_WINDOW) })
        for (sp in otherSpaces.take(6)) {
            MenuEntry("Open in ${sp.name}", Icons.Rounded.SwapHoriz, onClick = done { c.switchSpace(sp.id); c.openNew(link, sp) })
        }
        MenuEntry("Open in Private Browsing", Icons.Rounded.VisibilityOff, onClick = done {
            val p = c.app.privateSpace()
            if (!c.isPrivate()) c.togglePrivate(openStartPage = false)
            c.openNew(link, p)
        })
        HorizontalDivider()
        MenuEntry("Copy Link", Icons.Rounded.Link, onClick = done { c.copy(link, "Link copied") })
        MenuEntry("Copy Link as Markdown", Icons.Rounded.Code, onClick = done { c.copy(Urls.markdownLink(info.linkTitle ?: "", link), "Copied as Markdown") })
        MenuEntry("Share Link…", Icons.Rounded.Share, onClick = done { c.share(link, info.linkTitle) })
        MenuEntry("Download Linked File", Icons.Rounded.Download, onClick = done {
            c.downloadPicked(link, space, session.webView?.settings?.userAgentString, session.url, session.tabId)
        })
    }
    if (image != null) {
        if (link != null) HorizontalDivider()
        MenuEntry("Open Image in New Tab", Icons.Rounded.Image, onClick = done { c.openNew(image, space, select = true, opener = tabId) })
        MenuEntry("Save Image", Icons.Rounded.SaveAlt, onClick = done {
            c.downloadPicked(image, space, session.webView?.settings?.userAgentString, session.url, session.tabId, image = true)
        })
        if (image.startsWith("http")) {
            MenuEntry("Copy Image Address", Icons.Rounded.Link, onClick = done { c.copy(image, "Image address copied") })
            MenuEntry("Search Image with Google Lens", Icons.Rounded.ImageSearch, onClick = done {
                c.openNew("https://lens.google.com/uploadbyurl?url=" + Uri.encode(image), space, select = true, opener = tabId)
            })
        }
    }
    if (selection != null) {
        if (link != null || image != null) HorizontalDivider()
        val short = if (selection.length > 28) selection.take(28).trimEnd() + "…" else selection
        MenuEntry("Copy", Icons.Rounded.ContentCopy, onClick = done { c.copy(selection, "Copied") })
        MenuEntry("Search $engineName for “$short”", Icons.Rounded.Search, onClick = done {
            c.openNew(Urls.searchUrl(selection, c.searchTemplate(space)), space, select = true, opener = tabId)
        })
        val asUrl = selection.trim().takeIf { !it.contains(' ') && (it.startsWith("http") || Regex("^[\\w-]+(\\.[\\w-]+)+(/\\S*)?$").matches(it)) && Urls.isAddress(it) }
        if (asUrl != null) MenuEntry("Go to $short", Icons.Rounded.Public, onClick = done { c.openNew(Urls.fixup(asUrl, c.searchTemplate(space)), space, select = true, opener = tabId) })
        MenuEntry("Translate “$short”", Icons.Rounded.Translate, onClick = done {
            c.openNew("https://translate.google.com/?sl=auto&op=translate&text=" + Uri.encode(selection), space, select = true, opener = tabId)
        })
        MenuEntry("Share Text…", Icons.Rounded.Share, onClick = done { c.share(selection, null) })
    }
    if (info.editable) {
        if (link != null || image != null || selection != null) HorizontalDivider()
        if (selection != null) MenuEntry("Cut", Icons.Rounded.ContentCut, onClick = done { c.pressInPage(tabId, android.view.KeyEvent.KEYCODE_X) })
        MenuEntry("Paste", Icons.Rounded.ContentPaste, onClick = done { c.pressInPage(tabId, android.view.KeyEvent.KEYCODE_V) })
        MenuEntry("Select All", Icons.Rounded.SelectAll, onClick = done { c.pressInPage(tabId, android.view.KeyEvent.KEYCODE_A) })
    }
    if (link == null && image == null && selection == null && !info.editable) {
        MenuEntry("Copy Page Link", Icons.Rounded.Link, onClick = done { c.copyLink(tabId = tabId) })
        MenuEntry("Copy Link as Markdown", Icons.Rounded.Code, onClick = done { c.copyLink(markdown = true, tabId = tabId) })
        MenuEntry("Print or Save as PDF…", Icons.Rounded.Print, onClick = done { c.print() })
        MenuEntry("Save Web Archive", Icons.Rounded.SaveAlt, onClick = done { c.saveWebArchive() })
        HorizontalDivider()
        MenuEntry("Translate Page", Icons.Rounded.Translate, onClick = done { c.translatePage() })
        MenuEntry("Show Reader", Icons.Rounded.ChromeReaderMode, onClick = done { c.toggleReader() })
        MenuEntry(if (session.desktop) "Request Mobile Site" else "Request Desktop Site", Icons.Rounded.DesktopWindows, onClick = done { c.toggleDesktop() })
        MenuEntry("Find in Page", Icons.Rounded.Search, onClick = done { c.openFind() })
        MenuEntry("Block Element…", Icons.Rounded.HideSource, onClick = done { c.blockElement() })
        MenuEntry("Page Actions…", Icons.Rounded.MoreHoriz, onClick = done { c.siteControls = true })
    }
    // As in desktop browsers: on everything, the developer tools with the clicked element selected.
    HorizontalDivider()
    MenuEntry("Inspect", Icons.Rounded.DeveloperMode, onClick = done { c.inspectElement(session.tabId) })
}

/** Reader's page, and what is loaded in it. */
private class ReaderView(context: android.content.Context) : WebView(context) {
    /** The text zoom it was created with (Android's font size), which Reader's own text size adds to. */
    var baseZoom = 100
    var article: app.strata.browser.ui.ReaderContent? = null
    var html: String? = null
    /** How far down the article to go once it has loaded again, 0..1. */
    var place = 0f
}

private const val READER_FONT_SIZE = 19

/** Reader: the article from Readability, rendered in a script-free WebView. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ReaderOverlay(c: WindowController) {
    // It belongs to its article's tab: gone when the window shows another (closed, a Space switch).
    val shown = c.focusedTabId(c.store.state.collectAsState().value)
    LaunchedEffect(shown, c.reader) { if (c.reader?.tabId != shown) c.reader = null }
    val content = app.strata.browser.ui.components.rememberLast(c.reader) ?: return
    val settings = LocalAppSettings.current
    val dark = isDark(settings)
    val html = remember(content, dark) { readerHtml(content.title, content.byline, content.site, content.html, dark) }
    // The address the article came from: the page underneath may go on to another one.
    val address = remember(content) { c.engine.session(content.tabId).url }
    fun resize(by: Int) = c.app.settings.update { it.copy(readerFontSize = (it.readerFontSize + by).coerceIn(13, 30)) }
    // Its background fills the window; the toolbar and the article stay clear of the system bars, cutout and window handle.
    val insets = windowChromeInsets(c.floatingWindow)
    app.strata.browser.ui.components.OverlayTransition(c.reader != null, c.compact, fromBottom = true) { _, sheet ->
    Box(
        sheet.fillMaxSize().background(MaterialTheme.colorScheme.surface).semantics { paneTitle = "Reader" }
            .padding(top = insets.top, bottom = insets.bottom).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
    ) {
        AndroidView(
            factory = { ctx ->
                ReaderView(ctx).apply {
                    // The tab's own profile, before anything loads: a private article's images and
                    // cookies stay in the private profile (wiped with it), never in the default one.
                    val space = c.store.current.let { st -> st.space(st.tab(content.tabId)?.spaceId) } ?: c.currentSpace()
                    app.strata.browser.engine.Profiles.apply(this, space)
                    if (space.isPrivate) this.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
                    this.settings.javaScriptEnabled = false
                    this.settings.allowFileAccess = false
                    this.settings.blockNetworkLoads = false
                    baseZoom = this.settings.textZoom
                    webViewClient = object : android.webkit.WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                            c.reader = null
                            c.open(request.url.toString())
                            return true
                        }

                        override fun onPageFinished(view: WebView, url: String?) {
                            val at = place
                            if (at <= 0f) return
                            place = 0f
                            // Once the article is laid out: until then it has no height to scroll through.
                            view.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                                override fun onComplete(requestId: Long) = view.scrollTo(0, (at * view.contentHeight * view.resources.displayMetrics.density).toInt())
                            })
                        }

                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                            c.reader = null
                            return true
                        }
                    }
                }
            },
            update = { wv ->
                // Size and font change in the loaded article, which keeps the place: loading it again starts at the top.
                wv.settings.textZoom = wv.baseZoom * settings.readerFontSize / READER_FONT_SIZE
                wv.settings.standardFontFamily = if (settings.readerSerif) "serif" else "sans-serif"
                if (wv.html != html) {
                    // The same article in other colors (Android went light or dark): back to where it was.
                    val height = wv.contentHeight * wv.resources.displayMetrics.density
                    wv.place = if (wv.article == content && height > 0f) wv.scrollY / height else 0f
                    wv.article = content
                    wv.html = html
                    wv.loadDataWithBaseURL(address, html, "text/html", "utf-8", null)
                }
            },
            onRelease = { wv -> wv.destroy() },
            modifier = Modifier.fillMaxSize().padding(top = 52.dp),
        )
        Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            ChromeButton(Icons.Rounded.Close, "Close Reader", { c.reader = null }, tint = MaterialTheme.colorScheme.onSurface)
            Text(content.site ?: Urls.displayHost(address), Modifier.weight(1f).padding(start = 8.dp), fontWeight = FontWeight.SemiBold, maxLines = 1)
            ChromeButton(Icons.Rounded.TextDecrease, "Smaller text", { resize(-1) }, tint = MaterialTheme.colorScheme.onSurface)
            ChromeButton(Icons.Rounded.TextIncrease, "Larger text", { resize(1) }, tint = MaterialTheme.colorScheme.onSurface)
            ChromeButton(Icons.Rounded.FontDownload, "Toggle font", { c.app.settings.update { it.copy(readerSerif = !it.readerSerif) } }, tint = MaterialTheme.colorScheme.onSurface)
        }
    }
    }
}

/** Its text is in the WebView's standard font at [READER_FONT_SIZE]: ReaderOverlay sets the font, and the size as a zoom. */
private fun readerHtml(title: String, byline: String?, site: String?, body: String, dark: Boolean): String {
    val bg = if (dark) "#181612" else "#FFFDF7"
    val fg = if (dark) "#EDE6D6" else "#28251F"
    val link = if (dark) "#7AAAEB" else "#225CAC"
    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="script-src 'none'">
<style>
body{background:$bg;color:$fg;font-size:${READER_FONT_SIZE}px;line-height:1.65;margin:0;padding:24px 22px 80px;}
main{max-width:720px;margin:0 auto}
h1{font:700 1.7em/1.2 system-ui,Roboto,sans-serif;margin:.3em 0 .2em}
.meta{font:14px system-ui,Roboto,sans-serif;opacity:.65;margin-bottom:2em}
img,video,figure{max-width:100%;height:auto;border-radius:8px}
a{color:$link}
pre,code{font-size:.85em;white-space:pre-wrap;word-break:break-word}
blockquote{border-left:3px solid $link;margin:1em 0;padding:.2em 1em;opacity:.9}
</style></head><body><main>
<h1>${esc(title)}</h1><div class="meta">${listOfNotNull(site, byline).joinToString(" · ") { esc(it) }}</div>
$body
</main></body></html>"""
}

@Suppress("unused")
private fun openExternal(c: WindowController, url: String) {
    c.activity?.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}

@Suppress("unused")
private val unusedScale = Modifier.scale(1f).clip(RoundedCornerShape(1.dp))
