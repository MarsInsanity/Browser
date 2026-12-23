package app.strata.browser.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import androidx.core.widget.doAfterTextChanged
import app.strata.browser.engine.PagePrompt

@Composable
fun PickerDialog(title: String, options: List<Pair<String, String>>, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                items(options, key = { it.first }) { (id, label) ->
                    DialogRow(label) { onPick(id); onDismiss() }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirm: String = "OK",
    secondary: String? = null,
    danger: Boolean = false,
    onConfirm: () -> Unit,
    onSecondary: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = { onConfirm(); onDismiss() }) {
                Text(confirm, color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        },
        dismissButton = {
            Row {
                if (secondary != null) TextButton(onClick = { onSecondary?.invoke(); onDismiss() }) { Text(secondary, color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

/** How long history or archived tabs are kept (days, 0 = forever), as the Settings and Studio choices name it. */
val RETENTION_CHOICES = listOf(1 to "1 Day", 7 to "1 Week", 30 to "30 Days", 90 to "90 Days", 365 to "1 Year", 0 to "Forever")

/** Keeping things for less time deletes what is older at the next cleanup, so it's confirmed first. */
fun shortensRetention(new: Int, old: Int): Boolean = new != 0 && (old == 0 || new < old)

/** Asks before [what] ("history", "archived tabs") is kept for less time. */
@Composable
fun ShorterRetentionDialog(what: String, days: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val label = RETENTION_CHOICES.firstOrNull { it.first == days }?.second ?: "$days days"
    ConfirmDialog(
        "Keep $what for ${label.lowercase()}?", "${what.replaceFirstChar { it.uppercase() }} older than that will be deleted. This can't be undone.",
        confirm = "Keep for ${label.lowercase()}", danger = true, onConfirm = onConfirm, onDismiss = onDismiss,
    )
}

/** For a clear that reaches a whole Sub-Space group: the other Spaces it also clears, as a sentence (or ""). */
fun sharedClearNote(state: app.strata.browser.model.SessionState, space: app.strata.browser.model.Space): String {
    val names = state.orderedSpaces().filter { it.id != space.id && it.storageId == space.storageId }.map { it.name.ifBlank { "Space" } }
    if (names.isEmpty()) return ""
    val list = if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " and " + names.last()
    return " This also clears it for $list, which share${if (names.size == 1) "s" else ""} sign-ins and history with it."
}

/** Asks before deleting a Space (from its menu, the Studio or Settings), then deletes it. */
@Composable
fun DeleteSpaceDialog(app: app.strata.browser.StrataApp, space: app.strata.browser.model.Space, onDeleted: () -> Unit = {}, onDismiss: () -> Unit) {
    val tabs = app.store.current.tabs.count { it.spaceId == space.id && !it.hidden }
    val shared = app.store.current.spaces.any { it.id != space.id && it.storageId == space.storageId }
    val name = space.name.ifBlank { "this Space" }
    ConfirmDialog(
        "Delete “$name”?",
        buildString {
            append(when (tabs) { 0 -> "Everything in it"; 1 -> "Its tab, pins and folders"; else -> "Its $tabs tabs, pins and folders" })
            append(" will be removed")
            append(if (shared) ", along with its Archive. Its history and website data stay, because a Sub-Space shares them." else ", along with its history, Archive, cookies and website data.")
            append(" This can't be undone.")
        },
        confirm = "Delete Space", danger = true,
        onConfirm = { if (app.deleteSpace(space.id)) onDeleted() },
        onDismiss = onDismiss,
    )
}

@Composable
fun TextInputDialog(
    title: String,
    initial: String,
    label: String = "Name",
    confirm: String = "Save",
    onDismiss: () -> Unit,
    /** Shown under the field; replaced by the error while there is one. */
    supporting: String? = null,
    keyboardType: KeyboardType = KeyboardType.Text,
    /** An error message for input that can't be saved, or null. */
    validate: (String) -> String? = { null },
    onSave: (String) -> Unit,
) {
    var value by remember { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    fun save() {
        error = validate(value.text)
        if (error == null) { onSave(value.text); onDismiss() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value, { value = it; error = null }, label = { Text(label) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
                isError = error != null,
                supportingText = (error ?: supporting)?.let { t -> { Text(t) } },
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Done, autoCorrectEnabled = keyboardType == KeyboardType.Text),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { save() }),
            )
        },
        confirmButton = { TextButton(onClick = { save() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Renders whatever the page is waiting on. */
@Composable
fun PagePromptDialog(prompt: PagePrompt) {
    when (prompt) {
        is PagePrompt.Permission -> {
            var remember by remember(prompt) { mutableStateOf(true) }
            val what = prompt.resources.joinToString(" and ") {
                when (it) {
                    "camera" -> "your camera"; "microphone" -> "your microphone"; "location" -> "your location"; "midi" -> "MIDI devices"; else -> it
                }
            }
            val downloads = prompt.resources == listOf("downloads")
            AlertDialog(
                onDismissRequest = { prompt.onResult(false, false) },
                title = { Text(if (downloads) "Download multiple files?" else "Use $what?") },
                text = {
                    Column {
                        val site = app.strata.browser.util.Urls.displayHost(prompt.origin)
                        Text(if (downloads) "$site wants to download several files." else "$site wants to use $what.")
                        Row(Modifier.toggleable(remember, role = Role.Checkbox) { remember = it }, verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(remember, onCheckedChange = null, modifier = Modifier.minimumInteractiveComponentSize())
                            Text("Remember for this site")
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { prompt.onResult(true, remember) }) { Text("Allow") } },
                dismissButton = { TextButton(onClick = { prompt.onResult(false, remember) }) { Text("Don't Allow") } },
            )
        }
        is PagePrompt.SslError -> AlertDialog(
            onDismissRequest = { prompt.onResult(false) },
            icon = { Icon(Icons.Rounded.Warning, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("This connection isn't private") },
            text = {
                Text(
                    "${app.strata.browser.util.Urls.displayHost(prompt.url)} presented a certificate that can't be trusted (" +
                        when (prompt.primaryError) {
                            android.net.http.SslError.SSL_EXPIRED -> "expired"
                            android.net.http.SslError.SSL_IDMISMATCH -> "issued for a different site"
                            android.net.http.SslError.SSL_UNTRUSTED -> "untrusted authority"
                            android.net.http.SslError.SSL_NOTYETVALID -> "not yet valid"
                            android.net.http.SslError.SSL_DATE_INVALID -> "invalid date"
                            else -> "invalid"
                        } + "). Someone may be trying to steal your information.",
                )
            },
            confirmButton = { TextButton(onClick = { prompt.onResult(false) }) { Text("Go Back") } },
            dismissButton = { TextButton(onClick = { prompt.onResult(true) }) { Text("Visit Anyway", color = MaterialTheme.colorScheme.error) } },
        )
        // Keyed: a sign-in asked again (a wrong password) gets new fields; the previous request's
        // views would keep writing to, and answering, the request that is gone.
        is PagePrompt.HttpAuth -> key(prompt) {
            var user by remember(prompt) { mutableStateOf("") }
            var pass by remember(prompt) { mutableStateOf("") }
            val context = androidx.compose.ui.platform.LocalContext.current
            val submit = {
                // Ends the autofill session, so the password manager can offer to save the login.
                runCatching { context.getSystemService(android.view.autofill.AutofillManager::class.java)?.commit() }
                prompt.onResult(user, pass)
            }
            val textColor = MaterialTheme.colorScheme.onSurface.toArgb()
            val hintColor = MaterialTheme.colorScheme.onSurfaceVariant.toArgb()
            AlertDialog(
                onDismissRequest = { prompt.onResult(null, null) },
                title = { Text("Sign in to ${prompt.host}") },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (prompt.realm.isNotBlank()) Text(prompt.realm, style = MaterialTheme.typography.bodySmall)
                        // Android views, not Compose fields (Compose autofill is off): password managers
                        // fill these and save them as the site's login.
                        androidx.compose.ui.viewinterop.AndroidView({
                            HttpAuthField(it, prompt.host, password = false).apply {
                                hint = "Username"; setTextColor(textColor); setHintTextColor(hintColor)
                                doAfterTextChanged { e -> user = e?.toString().orEmpty() }
                            }
                        }, Modifier.fillMaxWidth())
                        androidx.compose.ui.viewinterop.AndroidView({
                            HttpAuthField(it, prompt.host, password = true).apply {
                                hint = "Password"; setTextColor(textColor); setHintTextColor(hintColor)
                                doAfterTextChanged { e -> pass = e?.toString().orEmpty() }
                                // Enter / Done signs in, once: a hardware Enter reports its key down and its key up.
                                setOnEditorActionListener { _, _, e -> if (e == null || e.action == android.view.KeyEvent.ACTION_DOWN) submit(); true }
                            }
                        }, Modifier.fillMaxWidth())
                    }
                },
                confirmButton = { TextButton(onClick = submit) { Text("Sign In") } },
                dismissButton = { TextButton(onClick = { prompt.onResult(null, null) }) { Text("Cancel") } },
            )
        }
        is PagePrompt.ExternalApp -> AlertDialog(
            onDismissRequest = { prompt.onResult(false) },
            title = { Text("Open in ${prompt.label}?") },
            text = {
                // Say what the link does: a premium-rate number or a stranger's address should be visible.
                val target = android.net.Uri.decode(prompt.url.substringAfter(':').removePrefix("//").substringBefore('?')).take(80)
                Text(
                    when (prompt.url.substringBefore(':').lowercase()) {
                        "tel" -> "This page wants to call $target."
                        "sms", "smsto" -> "This page wants to send a text to $target."
                        "mailto" -> "This page wants to write an email to $target."
                        else -> "This page wants to open another app."
                    },
                )
            },
            confirmButton = { TextButton(onClick = { prompt.onResult(true) }) { Text("Open") } },
            dismissButton = { TextButton(onClick = { prompt.onResult(false) }) { Text("Cancel") } },
        )
        is PagePrompt.JsDialog -> {
            var text by remember(prompt) { mutableStateOf(prompt.default ?: "") }
            var stop by remember(prompt) { mutableStateOf(false) }
            val answer = { ok: Boolean, value: String? ->
                if (stop) prompt.suppress?.invoke()
                prompt.onResult(ok, value)
            }
            AlertDialog(
                onDismissRequest = { answer(false, null) },
                title = { Text(if (prompt.kind == PagePrompt.JsDialog.Kind.BEFORE_UNLOAD) "Leave this page?" else prompt.origin) },
                text = {
                    Column {
                        Text(if (prompt.kind == PagePrompt.JsDialog.Kind.BEFORE_UNLOAD) "Changes you made may not be saved." else prompt.message)
                        if (prompt.kind == PagePrompt.JsDialog.Kind.PROMPT) {
                            Spacer(Modifier.size(8.dp))
                            OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        }
                        if (prompt.suppress != null) {
                            Spacer(Modifier.size(8.dp))
                            Row(Modifier.toggleable(stop, role = Role.Checkbox) { stop = it }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(stop, onCheckedChange = null, modifier = Modifier.minimumInteractiveComponentSize())
                                Text("Don't allow more dialogs from this page")
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { answer(true, text) }) { Text(if (prompt.kind == PagePrompt.JsDialog.Kind.BEFORE_UNLOAD) "Leave" else "OK") }
                },
                dismissButton = if (prompt.kind == PagePrompt.JsDialog.Kind.ALERT) null else {
                    { TextButton(onClick = { answer(false, null) }) { Text(if (prompt.kind == PagePrompt.JsDialog.Kind.BEFORE_UNLOAD) "Stay" else "Cancel") } }
                },
            )
        }
    }
}

/**
 * A sign-in field of an HTTP authentication prompt that Android autofill services (Bitwarden) see
 * as [host]'s login: hints, and the site as the web domain, so they match the site, not Strata.
 */
class HttpAuthField(context: android.content.Context, private val host: String, password: Boolean) : android.widget.EditText(context) {
    init {
        importantForAutofill = IMPORTANT_FOR_AUTOFILL_YES
        setAutofillHints(if (password) AUTOFILL_HINT_PASSWORD else AUTOFILL_HINT_USERNAME)
        inputType = android.text.InputType.TYPE_CLASS_TEXT or
            if (password) android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD else android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        if (password) typeface = android.graphics.Typeface.DEFAULT
        imeOptions = if (password) android.view.inputmethod.EditorInfo.IME_ACTION_DONE else android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
    }

    override fun onProvideAutofillStructure(structure: android.view.ViewStructure, flags: Int) {
        super.onProvideAutofillStructure(structure, flags)
        structure.setWebDomain(host)
    }
}

@Composable
fun DialogRow(label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(vertical = 2.dp)
            .then(Modifier.browserClickable(onClick, keyboard = true)).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Suppress("unused")
private val shape = RoundedCornerShape(12.dp)
