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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import app.strata.browser.engine.ContextInfo
import app.strata.browser.engine.TabSession
import app.strata.browser.ui.OpenIn
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.ChromeButton
import app.strata.browser.ui.components.Favicon
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.sidebar.MenuEntry
import app.strata.browser.ui.theme.LocalSpaceColors
import app.strata.browser.util.Urls

@Composable
fun PeekOverlay(c: WindowController) {
    val peek = c.peek ?: return
    val colors = LocalSpaceColors.current
    val state by c.store.state.collectAsState()
    val space = state.space(peek.spaceId) ?: c.currentSpace()
    val host = c.activity ?: return
    val entrance = remember(peek.session.tabId) { Animatable(0.85f) }
    LaunchedEffect(peek.session.tabId) { entrance.animateTo(1f, spring(dampingRatio = 0.8f, stiffness = Spring.StiffnessMediumLow)) }
    var menu by remember { mutableStateOf(false) }
    var spaceMenu by remember { mutableStateOf(false) }
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)).browserClickable({ c.closePeek() }),
        contentAlignment = Alignment.Center,
    ) {
        val w = if (c.compact) maxWidth - 28.dp else (maxWidth * 0.76f).coerceIn(minOf(600.dp, maxWidth - 56.dp), 1180.dp)
        val h = if (c.compact) maxHeight - 96.dp else (maxHeight * 0.78f).coerceIn(minOf(430.dp, maxHeight - 120.dp), 820.dp)
        Column(horizontalAlignment = Alignment.End, modifier = Modifier.graphicsLayer { scaleX = entrance.value; scaleY = entrance.value; alpha = ((entrance.value - 0.85f) / 0.15f).coerceIn(0f, 1f) }) {
            Surface(
                Modifier.size(w, h).browserClickable({}),
                shape = RoundedCornerShape(if (c.compact) 24.dp else 15.dp),
                shadowElevation = 24.dp,
                color = Color.White,
            ) {
                Box {
                    androidx.compose.runtime.key(peek.session.tabId) {
                        AndroidView(
                            factory = { ctx -> FrameLayout(ctx) },
                            update = { frame -> c.engine.attach(peek.session.tabId, frame, host) },
                            onRelease = { frame -> c.engine.detach(peek.session.tabId, frame) },
                            modifier = Modifier.fillMaxSize(),
                        )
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
                Surface(shape = RoundedCornerShape(22.dp), shadowElevation = 4.dp, color = colors.accent) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Row(
                            Modifier.height(40.dp).browserClickable({ c.promotePeek() }).padding(start = 14.dp, end = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Favicon(peek.session.url, peek.session.favicon, 16.dp, colors.onAccent)
                            Spacer(Modifier.width(8.dp))
                            Text("Open in ${space.name}", color = colors.onAccent, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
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
                        }
                    }
                }
            }
        }
    }
}

/** Link and image menu for pages (right click or long press). */
@Composable
fun PageContextMenu(c: WindowController) {
    val (session, info) = c.contextMenu ?: return
    val density = LocalDensity.current
    val state by c.store.state.collectAsState()
    val space = c.currentSpace(state)
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.offset(with(density) { info.x.toDp() } + pageOffsetX(c), with(density) { info.y.toDp() })) {
            DropdownMenu(expanded = true, onDismissRequest = { c.contextMenu = null }) {
                LinkMenuItems(c, session, info, space.id, state.orderedSpaces().filter { !it.isPrivate && it.id != space.id })
            }
        }
    }
}

private fun pageOffsetX(c: WindowController) = if (c.compact || !c.window().sidebarVisible) 0.dp else (c.app.settings.current.sidebarWidthDp).dp

@Composable
private fun LinkMenuItems(c: WindowController, session: TabSession, info: ContextInfo, spaceId: String, otherSpaces: List<app.strata.browser.model.Space>) {
    fun done(block: () -> Unit) = { c.contextMenu = null; block() }
    val link = info.linkUrl
    val image = info.imageUrl
    if (link != null) {
        Text(Urls.displayUrl(link), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp).widthIn(max = 260.dp))
        MenuEntry("Open in New Tab", Icons.Rounded.Tab, onClick = done { c.open(link, OpenIn.NEW_TAB) })
        MenuEntry("Open in Background", Icons.Rounded.Layers, onClick = done { c.open(link, OpenIn.BACKGROUND) })
        MenuEntry("Peek", Icons.Rounded.Visibility, onClick = done { c.peekUrl(link, session) })
        MenuEntry("Open in Split View", Icons.Rounded.VerticalSplit, onClick = done { c.open(link, OpenIn.SPLIT) })
        MenuEntry("Open in New Window", Icons.Rounded.OpenInNew, onClick = done { c.open(link, OpenIn.NEW_WINDOW) })
        for (sp in otherSpaces.take(6)) {
            MenuEntry("Open in ${sp.name}", Icons.Rounded.SwapHoriz, onClick = done { c.open(link, OpenIn.NEW_TAB, sp).also { c.switchSpace(sp.id) } })
        }
        MenuEntry("Open in Private Browsing", Icons.Rounded.VisibilityOff, onClick = done {
            val p = c.app.privateSpace()
            if (!c.isPrivate()) c.togglePrivate(openStartPage = false)
            c.openNew(link, p)
        })
        HorizontalDivider()
        MenuEntry("Copy Link", Icons.Rounded.Link, onClick = done { c.copy(link, "Link copied") })
        info.linkTitle?.takeIf { it.isNotBlank() }?.let { t -> MenuEntry("Copy as Markdown", Icons.Rounded.Code, onClick = done { c.copy(Urls.markdownLink(t, link), "Copied as Markdown") }) }
        MenuEntry("Share Link…", Icons.Rounded.Share, onClick = done { c.share(link, info.linkTitle) })
        MenuEntry("Download Linked File", Icons.Rounded.Download, onClick = done {
            val sp = c.store.current.space(spaceId)
            if (sp != null) c.app.downloads.start(link, session.webView?.settings?.userAgentString, null, null, app.strata.browser.engine.Profiles.cookieManager(sp), session.url, sp.storageId)
        })
    }
    if (image != null) {
        if (link != null) HorizontalDivider()
        MenuEntry("Open Image in New Tab", Icons.Rounded.Image, onClick = done { c.open(image, OpenIn.NEW_TAB) })
        MenuEntry("Save Image", Icons.Rounded.SaveAlt, onClick = done {
            val sp = c.store.current.space(spaceId)
            if (sp != null) c.app.downloads.start(image, session.webView?.settings?.userAgentString, null, null, app.strata.browser.engine.Profiles.cookieManager(sp), session.url, sp.storageId)
        })
        MenuEntry("Copy Image Address", Icons.Rounded.Link, onClick = done { c.copy(image, "Image address copied") })
        MenuEntry("Share Image…", Icons.Rounded.Share, onClick = done { c.share(image, null) })
        MenuEntry("Search with Google Lens", Icons.Rounded.ImageSearch, onClick = done { c.open("https://lens.google.com/uploadbyurl?url=" + Uri.encode(image), OpenIn.NEW_TAB) })
    }
}

/** Reader: the article from Readability, rendered in a script-free WebView. */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ReaderOverlay(c: WindowController) {
    val content = c.reader ?: return
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    var size by remember { mutableStateOf(19) }
    var serif by remember { mutableStateOf(true) }
    val html = remember(content, size, serif, dark) { readerHtml(content.title, content.byline, content.site, content.html, size, serif, dark) }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = false
                    settings.allowFileAccess = false
                    settings.blockNetworkLoads = false
                    webViewClient = object : android.webkit.WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                            c.reader = null
                            c.open(request.url.toString())
                            return true
                        }

                        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                            c.reader = null
                            return true
                        }
                    }
                }
            },
            update = { wv -> wv.loadDataWithBaseURL(c.engine.session(content.tabId).url, html, "text/html", "utf-8", null) },
            onRelease = { wv -> wv.destroy() },
            modifier = Modifier.fillMaxSize().padding(top = 52.dp),
        )
        Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            ChromeButton(Icons.Rounded.Close, "Close Reader", { c.reader = null }, tint = MaterialTheme.colorScheme.onSurface)
            Text(content.site ?: Urls.displayHost(c.engine.session(content.tabId).url), Modifier.weight(1f).padding(start = 8.dp), fontWeight = FontWeight.SemiBold, maxLines = 1)
            ChromeButton(Icons.Rounded.TextDecrease, "Smaller text", { size = (size - 1).coerceAtLeast(13) }, tint = MaterialTheme.colorScheme.onSurface)
            ChromeButton(Icons.Rounded.TextIncrease, "Larger text", { size = (size + 1).coerceAtMost(30) }, tint = MaterialTheme.colorScheme.onSurface)
            ChromeButton(Icons.Rounded.FontDownload, "Toggle font", { serif = !serif }, tint = MaterialTheme.colorScheme.onSurface)
        }
    }
}

private fun readerHtml(title: String, byline: String?, site: String?, body: String, size: Int, serif: Boolean, dark: Boolean): String {
    val bg = if (dark) "#181612" else "#FFFDF7"
    val fg = if (dark) "#EDE6D6" else "#28251F"
    val link = if (dark) "#7AAAEB" else "#225CAC"
    val font = if (serif) "Georgia, 'Noto Serif', serif" else "system-ui, Roboto, sans-serif"
    fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="script-src 'none'">
<style>
body{background:$bg;color:$fg;font:${size}px/1.65 $font;margin:0;padding:24px 22px 80px;}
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
