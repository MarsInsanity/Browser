package app.strata.browser.ui.studio

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.AlertDialog
import app.strata.browser.ui.components.CheckChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.strata.browser.data.SearchEngines
import app.strata.browser.model.BlockingLevel
import app.strata.browser.model.Space
import app.strata.browser.model.SpaceTheme
import app.strata.browser.ui.WindowController
import app.strata.browser.ui.components.ConfirmDialog
import app.strata.browser.ui.components.SpaceIcon
import app.strata.browser.ui.components.Symbols
import app.strata.browser.ui.components.absorbTaps
import app.strata.browser.ui.components.browserClickable
import app.strata.browser.ui.theme.LocalAppSettings
import app.strata.browser.ui.theme.Palettes
import app.strata.browser.ui.theme.isDark
import app.strata.browser.ui.theme.SpaceThemes
import app.strata.browser.ui.theme.backgroundBrush
import app.strata.browser.ui.theme.windowChromeInsets
import kotlin.math.roundToInt

private val EMOJI = listOf("🏠", "💼", "🎓", "🎨", "🧪", "🎮", "🎵", "📚", "✈️", "🛒", "💰", "📰", "🌿", "🔥", "⭐", "🌙", "☀️", "🚀", "❤️", "🐾", "☕", "🏋️", "🧘", "🍳", "🔒", "🧠", "💡", "📷", "🎬", "⚽", "🌊", "🏔️")

@Composable
fun StudioOverlay(c: WindowController) {
    val id = app.strata.browser.ui.components.rememberLast(c.studioSpaceId) ?: return
    val state by c.store.state.collectAsState()
    val space = state.space(id) ?: run { c.studioSpaceId = null; return }
    // Off the system bars, cutout and window handle, and above the keyboard (counted here only), as the sign-in sheet.
    val (top, bottom, keyboard) = windowChromeInsets(c.floatingWindow)
    app.strata.browser.ui.components.OverlayTransition(c.studioSpaceId != null, c.compact) { scrim, sheet ->
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.3f * scrim)).absorbTaps { c.studioSpaceId = null }
            .padding(top = top, bottom = bottom + keyboard).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal)),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            sheet.padding(if (c.compact) 0.dp else 24.dp).widthIn(max = 720.dp).fillMaxWidth().heightIn(max = if (c.compact) maxHeight else 860.dp).absorbTaps().semantics { paneTitle = "Edit Space" },
            shape = RoundedCornerShape(if (c.compact) 0.dp else 24.dp),
            shadowElevation = 18.dp,
        ) {
            StudioContent(c.app, space, onDone = { c.studioSpaceId = null }, notify = { c.notice = app.strata.browser.ui.Notice(it) })
        }
    }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
/**
 * The Space editor: look, browsing, privacy and Delete Space. Shown over the browser window
 * ([StudioOverlay]) and from Settings > Spaces.
 */
fun StudioContent(strata: app.strata.browser.StrataApp, space: Space, onDone: () -> Unit, notify: (String) -> Unit) {
    var tab by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<String?>(null) } // "bg0".."bg2", "accent"
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val dark = isDark(LocalAppSettings.current)
    val resolved = SpaceThemes.resolve(space.theme, dark = dark)
    // A Material You theme shows (and edits from) the colors it has right now, without the fade drawn over them.
    val raw = if (space.theme.readabilityFade > 0f) SpaceThemes.resolve(space.theme.copy(readabilityFade = 0f), dark = dark) else resolved
    val theme = if (space.theme.paletteId != Palettes.MATERIAL_ID) space.theme else space.theme.copy(
        background = raw.background.map { it.toArgb().toLong() and 0xFFFFFFFFL },
        accent = listOf(resolved.accent.toArgb().toLong() and 0xFFFFFFFFL),
    )
    // Undo steps back through edits; a slider drag (changes less than 600 ms apart) counts as one.
    val undo = remember(space.id) { androidx.compose.runtime.mutableStateListOf<SpaceTheme>() }
    var lastSlideAt by remember(space.id) { androidx.compose.runtime.mutableLongStateOf(0L) }
    fun setTheme(t: SpaceTheme, sliding: Boolean = false) {
        val now = android.os.SystemClock.uptimeMillis()
        if (!sliding || now - lastSlideAt > 600) strata.store.current.space(space.id)?.theme?.let { undo += it; if (undo.size > 20) undo.removeAt(0) }
        lastSlideAt = if (sliding) now else 0L
        strata.store.updateSpace(space.id) { it.copy(theme = t) }
    }

    Column(Modifier.verticalScroll(rememberScrollState())) {
        // Stage
        Box(Modifier.fillMaxWidth().height(170.dp).background(resolved.backgroundBrush()), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(72.dp).clip(RoundedCornerShape(22.dp)).background(resolved.content.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) {
                    SpaceIcon(space.icon, space.name, 48.dp, resolved.content)
                }
                Spacer(Modifier.height(10.dp))
                Box(Modifier.clip(RoundedCornerShape(14.dp)).background(resolved.accent).padding(horizontal = 14.dp, vertical = 4.dp)) {
                    Text(space.name, color = resolved.onAccent, fontWeight = FontWeight.Bold)
                }
            }
            Row(Modifier.align(Alignment.TopEnd).padding(8.dp)) {
                TextButton(onClick = {
                    val t = undo.removeAt(undo.lastIndex)
                    lastSlideAt = 0
                    strata.store.updateSpace(space.id) { it.copy(theme = t) }
                }, enabled = undo.isNotEmpty()) { Text("Undo", color = resolved.content.copy(alpha = if (undo.isNotEmpty()) 1f else 0.4f)) }
                TextButton(onClick = {
                    // Always a different color set.
                    val p = Palettes.all.filter { it.id != theme.paletteId }.random()
                    setTheme(Palettes.themeFor(p).copy(pattern = theme.pattern))
                }) { Text("Shuffle", color = resolved.content) }
                TextButton(onClick = { onDone() }) { Text("Done", color = resolved.content, fontWeight = FontWeight.Bold) }
            }
        }
        Column(Modifier.padding(20.dp)) {
            OutlinedTextField(space.name, { v -> strata.store.updateSpace(space.id) { it.copy(name = v.take(40)) } }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(14.dp))
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf("Appearance", "Browsing", "Privacy").forEachIndexed { i, label ->
                    SegmentedButton(selected = tab == i, onClick = { tab = i }, shape = SegmentedButtonDefaults.itemShape(i, 3)) { Text(label) }
                }
            }
            Spacer(Modifier.height(16.dp))
            when (tab) {
                0 -> {
                    Label("Colors")
                    // Wraps rather than squeezing the last wells: in a narrow window at a large font
                    // size the Accent well shrank and then disappeared.
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                        theme.background.forEachIndexed { i, color ->
                            Well("Background ${if (theme.background.size > 1) i + 1 else ""}".trim(), Color(color), editing == "bg$i") { editing = if (editing == "bg$i") null else "bg$i" }
                        }
                        if (theme.background.size < 3) {
                            Box(Modifier.size(40.dp).clip(CircleShape).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape).browserClickable({
                                setTheme(theme.copy(background = theme.background + theme.background.last(), paletteId = null))
                            }), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Add, "Add gradient stop") }
                        }
                        if (theme.background.size > 1) {
                            Box(Modifier.size(40.dp).clip(CircleShape).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape).browserClickable({
                                setTheme(theme.copy(background = theme.background.dropLast(1), paletteId = null)); editing = null
                            }), contentAlignment = Alignment.Center) { Icon(Icons.Rounded.Remove, "Remove gradient stop") }
                        }
                        Spacer(Modifier.width(8.dp))
                        Well("Accent", Color(theme.accent.first()), editing == "accent") { editing = if (editing == "accent") null else "accent" }
                    }
                    editing?.let { which ->
                        val current = if (which == "accent") theme.accent.first() else theme.background[which.removePrefix("bg").toInt().coerceAtMost(theme.background.lastIndex)]
                        ColorPicker(Color(current)) { picked ->
                            val v = picked.toArgb().toLong() and 0xFFFFFFFFL
                            if (which == "accent") setTheme(theme.copy(accent = listOf(v), paletteId = null), sliding = true)
                            else {
                                val idx = which.removePrefix("bg").toInt()
                                setTheme(theme.copy(background = theme.background.toMutableList().also { if (idx < it.size) it[idx] = v }, paletteId = null), sliding = true)
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Label("Presets")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (p in Palettes.all) {
                            val t = Palettes.themeFor(p)
                            val r = SpaceThemes.resolve(t, dark = dark)
                            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(72.dp).browserClickable({ setTheme(t.copy(pattern = theme.pattern)) }, selected = theme.paletteId == p.id)) {
                                Box(
                                    Modifier.size(64.dp, 40.dp).clip(RoundedCornerShape(10.dp)).background(r.backgroundBrush())
                                        .then(if (theme.paletteId == p.id) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(10.dp)) else Modifier),
                                ) {
                                    Box(Modifier.align(Alignment.BottomEnd).padding(7.dp).size(10.dp).clip(CircleShape).background(r.accent))
                                }
                                Text(p.name, fontSize = 11.sp, modifier = Modifier.padding(top = 4.dp))
                            }
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Label("Icon")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (e in EMOJI) IconCell(space.icon == e, { strata.store.updateSpace(space.id) { it.copy(icon = e) } }) { Text(e, fontSize = 22.sp) }
                        for ((name, vec) in Symbols.all) IconCell(space.icon == "sym:$name", { strata.store.updateSpace(space.id) { it.copy(icon = "sym:$name") } }) {
                            Icon(vec, name, Modifier.size(22.dp))
                        }
                    }
                    Spacer(Modifier.height(16.dp))
                    Label("More Customization")
                    SliderRow("Texture", theme.texture) { setTheme(theme.copy(texture = it), sliding = true) }
                    SliderRow("Readability fade", theme.readabilityFade) { setTheme(theme.copy(readabilityFade = it), sliding = true) }
                    SliderRow("Gradient angle", theme.angle / 180f, "${theme.angle.roundToInt()}°") { setTheme(theme.copy(angle = it * 180f), sliding = true) }
                    Text("Text", fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        val opts = listOf<Pair<String, Boolean?>>("Automatic" to null, "Light" to true, "Dark" to false)
                        opts.forEachIndexed { i, (label, v) ->
                            SegmentedButton(selected = theme.lightText == v, onClick = { setTheme(theme.copy(lightText = v)) }, shape = SegmentedButtonDefaults.itemShape(i, opts.size)) { Text(label) }
                        }
                    }
                }
                1 -> {
                    Label("Search engine")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CheckChip(space.settings.searchEngine == null, { strata.store.updateSpaceSettings(space.id) { it.copy(searchEngine = null) } }, label = { Text("Default") })
                        for (e in SearchEngines.builtIn) {
                            CheckChip(space.settings.searchEngine == e.id, { strata.store.updateSpaceSettings(space.id) { it.copy(searchEngine = e.id) } }, label = { Text(e.name) })
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Label("Ads and trackers")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CheckChip(space.settings.blocking == null, { strata.store.setSpaceBlocking(space.id, null); strata.engine.refreshBlockingLevels() }, label = { Text("Default") })
                        for (level in BlockingLevel.entries) {
                            CheckChip(space.settings.blocking == level, {
                                strata.store.setSpaceBlocking(space.id, level); strata.blocker.prepare(level); strata.engine.refreshBlockingLevels()
                            }, label = { Text(level.name.lowercase().replaceFirstChar { it.uppercase() }) })
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Label("Desktop site")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf<Pair<String, Boolean?>>("Default" to null, "Always" to true, "Never" to false).forEach { (label, v) ->
                            CheckChip(space.settings.desktopMode == v, { strata.store.updateSpaceSettings(space.id) { it.copy(desktopMode = v) } }, label = { Text(label) })
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Label("Clean up open tabs")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(12 to "After 12 Hours", 24 to "After 24 Hours", 168 to "After 7 Days", 720 to "After 30 Days", 0 to "Never").forEach { (h, label) ->
                            CheckChip(space.settings.cleanupHours == h, { strata.store.updateSpaceSettings(space.id) { it.copy(cleanupHours = h) } }, label = { Text(label) })
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Label("Keep history")
                    var shorter by remember { mutableStateOf<Int?>(null) }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        app.strata.browser.ui.components.RETENTION_CHOICES.forEach { (d, label) ->
                            // Shared by a Sub-Space group, as its history is.
                            val kept = strata.store.groupPrimary(space).settings.retentionDays
                            CheckChip(kept == d, {
                                if (app.strata.browser.ui.components.shortensRetention(d, kept)) shorter = d
                                else strata.store.updateGroupSettings(space.id) { it.copy(retentionDays = d) }
                            }, label = { Text(label) })
                        }
                    }
                    shorter?.let { d ->
                        app.strata.browser.ui.components.ShorterRetentionDialog("history", d, onConfirm = { strata.store.updateGroupSettings(space.id) { it.copy(retentionDays = d) } }, onDismiss = { shorter = null })
                    }
                }
                else -> {
                    // Not the Space's own Sub-Spaces or fellow members (only the primary it shares with).
                    val others = strata.store.current.orderedSpaces().filter {
                        !it.isPrivate && it.id != space.id && (it.storageId != space.storageId || it.id == it.storageId)
                    }
                    val leads = strata.store.leadsSubSpaces(space.id)
                    Label("Sub-Space")
                    Text("Sub-Spaces share sign-ins, cookies, history and site permissions with another Space while keeping their own tabs and look.",
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CheckChip(space.storageId == space.id, { strata.store.setSharedStorage(space.id, null); strata.engine.let { e -> strata.store.current.tabsIn(space.id).forEach { e.unload(it.id) } } },
                            label = { Text("Own website data") })
                        for (o in others) {
                            CheckChip(space.storageId == o.storageId && space.storageId != space.id, enabled = !leads, onClick = {
                                strata.store.setSharedStorage(space.id, o.id)
                                strata.store.current.tabsIn(space.id).forEach { strata.engine.unload(it.id) }
                            }, label = { Text("Share with ${o.name}") })
                        }
                    }
                    if (leads && others.isNotEmpty()) {
                        Text("Other Spaces share this Space's website data. Give them their own first to share another Space's.",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                    }
                    if (!app.strata.browser.engine.Profiles.supported) {
                        Text("Your Android System WebView doesn't support separate profiles yet; update it from the Play Store to isolate Spaces.",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(
                        Modifier.toggleable(strata.lockRequired(space), role = Role.Switch) { v -> strata.store.updateGroupSettings(space.id) { it.copy(lockWithBiometrics = v) } },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Require fingerprint or screen lock", fontSize = 14.sp)
                            Text("Locks again when Strata goes to the background. Sync doesn't list its open tabs on your other devices.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        // The whole Sub-Space group locks together (one profile, one history).
                        Switch(strata.lockRequired(space), onCheckedChange = null, modifier = Modifier.minimumInteractiveComponentSize())
                    }
                    val group = strata.store.current.orderedSpaces().filter { it.id != space.id && it.storageId == space.storageId }
                    if (group.isNotEmpty()) {
                        Text("Also locks ${group.joinToString(", ") { it.name }}, which share${if (group.size == 1) "s" else ""} its sign-ins and history.",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    TextButton(onClick = { confirmClear = true }) { Text("Clear Website Data and History…") }
                }
            }
            // On every tab, so it's easy to find.
            Spacer(Modifier.height(20.dp))
            HorizontalDivider()
            Spacer(Modifier.height(8.dp))
            if (strata.canDeleteSpace(space.id)) {
                TextButton(onClick = { confirmDelete = true }) {
                    Icon(Icons.Rounded.Delete, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
                    Spacer(Modifier.width(8.dp))
                    Text("Delete Space…", color = MaterialTheme.colorScheme.error)
                }
            } else {
                Text("This is your only Space, so it can't be deleted.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (confirmClear) {
        ConfirmDialog(
            "Clear website data and history in ${space.name}?",
            "You'll be signed out of every site in this Space, and its history is deleted." + app.strata.browser.ui.components.sharedClearNote(strata.store.current, space),
            confirm = "Clear", danger = true,
            onConfirm = {
                app.strata.browser.engine.Profiles.clearData(space)
                strata.history.clearHistory(space.storageId)
                notify("Website data cleared for ${space.name}")
            },
            onDismiss = { confirmClear = false },
        )
    }
    if (confirmDelete) {
        app.strata.browser.ui.components.DeleteSpaceDialog(
            strata, space,
            onDeleted = {
                onDone()
                notify("Deleted “${space.name}”")
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
private fun Label(text: String) {
    Text(text.uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(bottom = 8.dp))
}

@Composable
private fun Well(label: String, color: Color, active: Boolean, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(40.dp).clip(CircleShape).background(color)
                .border(if (active) 3.dp else 1.dp, if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline, CircleShape)
                .browserClickable(onClick, label = label, selected = active),
        )
        Text(label, fontSize = 10.sp, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
private fun IconCell(selected: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(12.dp))
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.18f) else MaterialTheme.colorScheme.surfaceContainerHigh)
            .browserClickable(onClick, selected = selected),
        contentAlignment = Alignment.Center,
    ) { content() }
}

@Composable
private fun SliderRow(label: String, value: Float, state: String = "${(value.coerceIn(0f, 1f) * 100).roundToInt()}%", onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 14.sp, modifier = Modifier.width(140.dp))
        Slider(value.coerceIn(0f, 1f), onChange, Modifier.weight(1f).semantics { contentDescription = label; stateDescription = state })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColorPicker(initial: Color, onPick: (Color) -> Unit) {
    val hsv = remember(initial) { FloatArray(3).also { android.graphics.Color.colorToHSV(initial.toArgb(), it) } }
    var h by remember(initial) { mutableStateOf(hsv[0]) }
    var s by remember(initial) { mutableStateOf(hsv[1]) }
    var v by remember(initial) { mutableStateOf(hsv[2]) }
    fun emit() = onPick(Color(android.graphics.Color.HSVToColor(floatArrayOf(h, s, v))))
    Column(Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(12.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (t in Palettes.tinctures) {
                Box(Modifier.size(30.dp).clip(CircleShape).background(Color(t)).browserClickable({ onPick(Color(t)) }, label = Palettes.tinctureName(t)))
            }
        }
        Spacer(Modifier.height(10.dp))
        Box(Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(Brush.horizontalGradient((0..6).map { Color(android.graphics.Color.HSVToColor(floatArrayOf(it * 60f, 1f, 1f))) })))
        Slider(h / 360f, { h = it * 360f; emit() }, Modifier.semantics { contentDescription = "Hue"; stateDescription = "${h.roundToInt()}°" })
        Text("Saturation", fontSize = 12.sp)
        Slider(s, { s = it; emit() }, Modifier.semantics { contentDescription = "Saturation"; stateDescription = "${(s * 100).roundToInt()}%" })
        Text("Brightness", fontSize = 12.sp)
        Slider(v, { v = it; emit() }, Modifier.semantics { contentDescription = "Brightness"; stateDescription = "${(v * 100).roundToInt()}%" })
    }
}

/** "Space N" for an unnamed new Space: the next number after the Spaces there are, not taken by another. */
internal fun defaultSpaceName(s: app.strata.browser.model.SessionState): String =
    generateSequence(s.spaces.count { !it.isPrivate } + 1) { it + 1 }.map { "Space $it" }.first { n -> s.spaces.none { it.name == n } }

/** First step for a new Space: name, icon and color set. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun NewSpaceDialog(c: WindowController) {
    if (!c.newSpaceDialog) return
    var name by remember { mutableStateOf("") }
    var icon by remember { mutableStateOf(EMOJI.random()) }
    var palette by remember { mutableStateOf(Palettes.material) }
    var shareWith by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = { c.newSpaceDialog = false },
        title = { Text("New Space") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(name, { name = it.take(40) }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (e in EMOJI.take(16)) IconCell(icon == e, { icon = e }) { Text(e, fontSize = 20.sp) }
                }
                Spacer(Modifier.height(12.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (p in Palettes.all) {
                        val r = SpaceThemes.resolve(Palettes.themeFor(p), dark = isDark(LocalAppSettings.current))
                        Box(
                            Modifier.size(44.dp, 30.dp).clip(RoundedCornerShape(8.dp)).background(r.backgroundBrush())
                                .then(if (palette == p) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)) else Modifier)
                                .browserClickable({ palette = p }, label = p.name, selected = palette == p),
                        ) { Box(Modifier.align(Alignment.BottomEnd).padding(5.dp).size(8.dp).clip(CircleShape).background(r.accent)) }
                    }
                }
                Spacer(Modifier.height(12.dp))
                Text("Website data", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CheckChip(shareWith == null, { shareWith = null }, label = { Text("Separate") })
                    for (o in c.store.current.orderedSpaces().filter { !it.isPrivate }) {
                        CheckChip(shareWith == o.id, { shareWith = o.id }, label = { Text("Sub-Space of ${o.name}") })
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val sp = c.store.createSpace(name.ifBlank { defaultSpaceName(c.store.current) }, icon, Palettes.themeFor(palette), shareStorageWith = shareWith)
                c.newSpaceDialog = false
                c.switchSpace(sp.id)
            }) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = { c.newSpaceDialog = false }) { Text("Cancel") } },
    )
}
